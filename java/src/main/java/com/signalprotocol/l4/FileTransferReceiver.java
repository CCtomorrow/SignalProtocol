package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.CrcUtils;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.log.ProtocolLogger;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * L4 单向、单文件串行 Macro-Chunk 大文件接收状态机。
 * <p>
 * 支持 .part 临时文件 + .meta 断点记录持久化、单宏块落盘 CRC32 校验与整文件 SHA-256 原子提交。
 */
public final class FileTransferReceiver {

    private final ProtocolLogger logger;
    private final FileTransferSender.MessageSender messageSender;

    private Path receiveDir;
    private FileReceiveListener listener;

    private int activeTransferId;
    private FileTransferPayloads.FileOffer activeOffer;
    private String expectedSha256Hex;
    private Path targetFile;
    private Path partFile;
    private Path metaFile;
    private RandomAccessFile partRaf;
    private int committedNextChunkIdx;

    /** 仅用于测试：在校验指定宏块前主动注入一次落盘篡改，验证 CHUNK_ACK(RETRY) 恢复 */
    private int corruptOnceChunkIdx = -1;

    public FileTransferReceiver(ProtocolLogger logger, FileTransferSender.MessageSender messageSender) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.messageSender = Objects.requireNonNull(messageSender, "messageSender");
    }

    public void enable(Path receiveDir, FileReceiveListener listener) throws IOException {
        this.receiveDir = Objects.requireNonNull(receiveDir, "receiveDir");
        this.listener = listener;
        Files.createDirectories(receiveDir);
    }

    public void setCorruptOnceChunkIdx(int chunkIdx) {
        this.corruptOnceChunkIdx = chunkIdx;
    }

    public int committedNextChunkIdx() {
        return committedNextChunkIdx;
    }

    public void onMessage(L4Message msg, long nowMs) {
        if (receiveDir == null) {
            logger.warn("L4-File", "收到文件消息但未启用接收目录");
            return;
        }
        switch (msg.msgType()) {
            case FILE_OFFER -> handleOffer(FileTransferPayloads.decodeFileOffer(msg.body()), nowMs);
            case FILE_DATA -> handleData(msg.reqId(), FileTransferPayloads.decodeFileDataSlice(msg.body()));
            case CHUNK_CHECK -> handleChunkCheck(FileTransferPayloads.decodeChunkCheck(msg.body()), nowMs);
            case FILE_FINISH -> handleFinish(FileTransferPayloads.decodeTransferIdOnly(msg.body()), nowMs);
            default -> {
            }
        }
    }

    public void close() {
        closePartQuietly();
        activeOffer = null;
    }

    private void handleOffer(FileTransferPayloads.FileOffer offer, long nowMs) {
        closePartQuietly();
        String safeName = sanitizeFileName(offer.fileName());
        if (safeName == null || offer.chunkSize() <= 0) {
            byte[] reject = FileTransferPayloads.encodeFileResume(
                    new FileTransferPayloads.FileResume(offer.transferId(), L4Status.INVALID_ARG, 0, 0));
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_RESUME, L4Status.INVALID_ARG, 0, offer.transferId(), reject),
                    true,
                    nowMs);
            return;
        }

        this.activeTransferId = offer.transferId();
        this.activeOffer = offer;
        this.expectedSha256Hex = ByteCodec.toHex(offer.sha256());
        this.targetFile = receiveDir.resolve(safeName);
        this.partFile = receiveDir.resolve(safeName + ".part");
        this.metaFile = receiveDir.resolve(safeName + ".meta");

        try {
            int resumeChunk = loadOrResetMeta(offer);
            this.committedNextChunkIdx = resumeChunk;
            this.partRaf = new RandomAccessFile(partFile.toFile(), "rw");
            if (resumeChunk == 0) {
                this.partRaf.setLength(0);
            }
            long acceptedOffset = Math.min(offer.totalSize(), (long) resumeChunk * offer.chunkSize());
            logger.info("L4-File", "接收 FILE_OFFER: id=" + offer.transferId()
                    + ", file=" + safeName
                    + ", resumeChunk=" + resumeChunk);
            byte[] resumeBody = FileTransferPayloads.encodeFileResume(
                    new FileTransferPayloads.FileResume(offer.transferId(), L4Status.OK, resumeChunk, acceptedOffset));
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_RESUME, L4Status.OK, 0, offer.transferId(), resumeBody),
                    true,
                    nowMs);
        } catch (IOException e) {
            logger.error("L4-File", "初始化接收文件失败", e);
            closePartQuietly();
            byte[] errBody = FileTransferPayloads.encodeFileResume(
                    new FileTransferPayloads.FileResume(offer.transferId(), L4Status.INTERNAL_ERR, 0, 0));
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_RESUME, L4Status.INTERNAL_ERR, 0, offer.transferId(), errBody),
                    true,
                    nowMs);
        }
    }

    private void handleData(int transferId, FileTransferPayloads.FileDataSlice slice) {
        if (activeOffer == null || transferId != activeTransferId || partRaf == null) {
            return;
        }
        long fileOffset = (long) slice.chunkIdx() * activeOffer.chunkSize() + slice.chunkOffset();
        try {
            partRaf.seek(fileOffset);
            partRaf.write(slice.data());
        } catch (IOException e) {
            logger.error("L4-File", "写入文件分片失败: offset=" + fileOffset, e);
        }
    }

    private void handleChunkCheck(FileTransferPayloads.ChunkCheck check, long nowMs) {
        if (activeOffer == null || check.transferId() != activeTransferId || partRaf == null) {
            return;
        }
        long chunkBase = (long) check.chunkIdx() * activeOffer.chunkSize();
        int len = check.chunkLen();
        try {
            if (corruptOnceChunkIdx == check.chunkIdx()) {
                corruptOnceChunkIdx = -1;
                partRaf.seek(chunkBase);
                int orig = partRaf.read();
                if (orig >= 0) {
                    partRaf.seek(chunkBase);
                    partRaf.write(orig ^ 0xFF);
                }
            }

            partRaf.getChannel().force(false);
            if (partRaf.length() < chunkBase + len) {
                sendChunkAck(check.transferId(), check.chunkIdx(), L4Status.RETRY, nowMs);
                return;
            }
            byte[] buf = new byte[len];
            partRaf.seek(chunkBase);
            partRaf.readFully(buf);
            long actualCrc = CrcUtils.crc32Ieee(buf, 0, len);
            if (actualCrc != check.chunkCrc32()) {
                logger.warn("L4-File", "宏块 CRC 校验失败: chunk=" + check.chunkIdx()
                        + ", expected=" + check.chunkCrc32() + ", actual=" + actualCrc);
                sendChunkAck(check.transferId(), check.chunkIdx(), L4Status.RETRY, nowMs);
                return;
            }

            if (check.chunkIdx() >= committedNextChunkIdx) {
                committedNextChunkIdx = check.chunkIdx() + 1;
                saveMeta(activeOffer, committedNextChunkIdx);
            }
            sendChunkAck(check.transferId(), check.chunkIdx(), L4Status.OK, nowMs);
        } catch (IOException e) {
            logger.error("L4-File", "校验宏块异常", e);
            sendChunkAck(check.transferId(), check.chunkIdx(), L4Status.ABORT, nowMs);
        }
    }

    private void handleFinish(int transferId, long nowMs) {
        if (activeOffer == null || transferId != activeTransferId) {
            return;
        }
        closePartQuietly();
        try {
            long actualSize = Files.size(partFile);
            byte[] actualSha = FileTransferPayloads.sha256File(partFile);
            boolean ok = (actualSize == activeOffer.totalSize()) && Arrays.equals(actualSha, activeOffer.sha256());
            if (!ok) {
                logger.warn("L4-File", "整文件 SHA-256 终验失败: size=" + actualSize + "/" + activeOffer.totalSize());
                byte[] doneBody = FileTransferPayloads.encodeFileDone(transferId, L4Status.HASH_ERR);
                messageSender.send(
                        ProtocolConstants.CH_MESSAGE,
                        new L4Message(L4MsgType.FILE_DONE, L4Status.HASH_ERR, 0, transferId, doneBody),
                        true,
                        nowMs);
                return;
            }

            try {
                Files.move(partFile, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(partFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.deleteIfExists(metaFile);

            logger.info("L4-File", "文件接收完成并落盘: " + targetFile + " (" + actualSize + " B)");
            byte[] doneBody = FileTransferPayloads.encodeFileDone(transferId, L4Status.OK);
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_DONE, L4Status.OK, 0, transferId, doneBody),
                    true,
                    nowMs);
            if (listener != null) {
                listener.onFileReceived(transferId, targetFile, actualSize, expectedSha256Hex);
            }
            activeOffer = null;
        } catch (IOException e) {
            logger.error("L4-File", "完成文件提交失败", e);
            byte[] doneBody = FileTransferPayloads.encodeFileDone(transferId, L4Status.ABORT);
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_DONE, L4Status.ABORT, 0, transferId, doneBody),
                    true,
                    nowMs);
        }
    }

    private void sendChunkAck(int transferId, int chunkIdx, int result, long nowMs) {
        byte[] body = FileTransferPayloads.encodeChunkAck(new FileTransferPayloads.ChunkAck(transferId, chunkIdx, result));
        messageSender.send(
                ProtocolConstants.CH_MESSAGE,
                new L4Message(L4MsgType.CHUNK_ACK, result, 0, transferId, body),
                true,
                nowMs);
    }

    private int loadOrResetMeta(FileTransferPayloads.FileOffer offer) throws IOException {
        if (Files.isRegularFile(metaFile) && Files.isRegularFile(partFile)) {
            List<String> lines = Files.readAllLines(metaFile, StandardCharsets.UTF_8);
            if (lines.size() >= 4
                    && lines.get(0).equals(expectedSha256Hex)
                    && Long.parseLong(lines.get(1)) == offer.totalSize()
                    && Integer.parseInt(lines.get(2)) == offer.chunkSize()) {
                int savedNextChunk = Integer.parseInt(lines.get(3));
                long expectedMinBytes = Math.min(offer.totalSize(), (long) savedNextChunk * offer.chunkSize());
                if (savedNextChunk >= 0 && Files.size(partFile) >= expectedMinBytes) {
                    return savedNextChunk;
                }
            }
        }
        saveMeta(offer, 0);
        return 0;
    }

    private void saveMeta(FileTransferPayloads.FileOffer offer, int nextChunkIdx) throws IOException {
        String content = expectedSha256Hex + "\n"
                + offer.totalSize() + "\n"
                + offer.chunkSize() + "\n"
                + nextChunkIdx + "\n";
        Files.writeString(metaFile, content, StandardCharsets.UTF_8);
    }

    private static String sanitizeFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return null;
        }
        String normalized = rawName.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = (slash >= 0) ? normalized.substring(slash + 1) : normalized;
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        return base;
    }

    private void closePartQuietly() {
        if (partRaf != null) {
            try {
                partRaf.close();
            } catch (IOException ignored) {
            }
            partRaf = null;
        }
    }
}
