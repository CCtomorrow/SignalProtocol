package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.log.ProtocolLogger;

import java.io.IOException;
import java.util.Objects;

/**
 * L4 单向、单文件串行 Macro-Chunk 大文件接收纯状态机（通过 {@link FileStore.FileWriteStore} 解耦存储）。
 */
public final class FileTransferReceiver {

    @FunctionalInterface
    public interface ReceiveCompleteCallback {
        void onReceived(int transferId, String fileName, long totalBytes, String sha256Hex);
    }

    private final ProtocolLogger logger;
    private final FileTransferSender.MessageSender messageSender;
    private final ReceiveCompleteCallback completeCallback;

    private FileStore.FileWriteStore writeStore;
    private int activeTransferId;
    private FileTransferPayloads.FileOffer activeOffer;
    private String expectedSha256Hex;

    public FileTransferReceiver(
            ProtocolLogger logger,
            FileTransferSender.MessageSender messageSender,
            ReceiveCompleteCallback completeCallback) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.messageSender = Objects.requireNonNull(messageSender, "messageSender");
        this.completeCallback = Objects.requireNonNull(completeCallback, "completeCallback");
    }

    public void setWriteStore(FileStore.FileWriteStore writeStore) {
        this.writeStore = writeStore;
    }

    public FileStore.FileWriteStore writeStore() {
        return writeStore;
    }

    public int committedNextChunkIdx() {
        return writeStore == null ? 0 : writeStore.committedNextChunkIdx();
    }

    public void onMessage(L4Message msg, long nowMs) {
        if (writeStore == null) {
            logger.warn("L4-File", "收到文件消息但未配置文件存储后端");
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
        if (writeStore != null) {
            writeStore.closeActive();
        }
        activeOffer = null;
    }

    private void handleOffer(FileTransferPayloads.FileOffer offer, long nowMs) {
        this.activeTransferId = offer.transferId();
        this.activeOffer = offer;
        this.expectedSha256Hex = ByteCodec.toHex(offer.sha256());

        try {
            int resumeChunk = writeStore.openOrResume(
                    offer.fileName(),
                    offer.sha256(),
                    offer.totalSize(),
                    offer.chunkSize());
            long acceptedOffset = Math.min(offer.totalSize(), (long) resumeChunk * offer.chunkSize());
            logger.info("L4-File", "接收 FILE_OFFER: id=" + offer.transferId()
                    + ", file=" + offer.fileName()
                    + ", resumeChunk=" + resumeChunk);
            byte[] resumeBody = FileTransferPayloads.encodeFileResume(
                    new FileTransferPayloads.FileResume(offer.transferId(), L4Status.OK, resumeChunk, acceptedOffset));
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_RESUME, L4Status.OK, 0, offer.transferId(), resumeBody),
                    true,
                    nowMs);
        } catch (IllegalArgumentException e) {
            activeOffer = null;
            byte[] reject = FileTransferPayloads.encodeFileResume(
                    new FileTransferPayloads.FileResume(offer.transferId(), L4Status.INVALID_ARG, 0, 0));
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_RESUME, L4Status.INVALID_ARG, 0, offer.transferId(), reject),
                    true,
                    nowMs);
        } catch (IOException e) {
            logger.error("L4-File", "初始化接收文件失败", e);
            activeOffer = null;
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
        if (activeOffer == null || transferId != activeTransferId) {
            return;
        }
        long fileOffset = (long) slice.chunkIdx() * activeOffer.chunkSize() + slice.chunkOffset();
        try {
            byte[] data = slice.data();
            writeStore.writeAt(fileOffset, data, 0, data.length);
        } catch (IOException e) {
            logger.error("L4-File", "写入文件分片失败: offset=" + fileOffset, e);
        }
    }

    private void handleChunkCheck(FileTransferPayloads.ChunkCheck check, long nowMs) {
        if (activeOffer == null || check.transferId() != activeTransferId) {
            return;
        }
        long chunkBase = (long) check.chunkIdx() * activeOffer.chunkSize();
        try {
            long actualCrc = writeStore.flushAndCrc32(chunkBase, check.chunkLen());
            if (actualCrc < 0 || actualCrc != check.chunkCrc32()) {
                logger.warn("L4-File", "宏块 CRC 校验失败: chunk=" + check.chunkIdx()
                        + ", expected=" + check.chunkCrc32() + ", actual=" + actualCrc);
                sendChunkAck(check.transferId(), check.chunkIdx(), L4Status.RETRY, nowMs);
                return;
            }
            if (check.chunkIdx() >= writeStore.committedNextChunkIdx()) {
                writeStore.commitChunk(check.chunkIdx() + 1);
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
        try {
            boolean ok = writeStore.verifyAndFinalize(activeOffer.totalSize(), activeOffer.sha256());
            if (!ok) {
                logger.warn("L4-File", "整文件 SHA-256 终验失败: size=" + activeOffer.totalSize());
                byte[] doneBody = FileTransferPayloads.encodeFileDone(transferId, L4Status.HASH_ERR);
                messageSender.send(
                        ProtocolConstants.CH_MESSAGE,
                        new L4Message(L4MsgType.FILE_DONE, L4Status.HASH_ERR, 0, transferId, doneBody),
                        true,
                        nowMs);
                return;
            }

            logger.info("L4-File", "文件接收完成并落盘: " + activeOffer.fileName()
                    + " (" + activeOffer.totalSize() + " B)");
            byte[] doneBody = FileTransferPayloads.encodeFileDone(transferId, L4Status.OK);
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_DONE, L4Status.OK, 0, transferId, doneBody),
                    true,
                    nowMs);
            completeCallback.onReceived(
                    transferId,
                    activeOffer.fileName(),
                    activeOffer.totalSize(),
                    expectedSha256Hex);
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
}
