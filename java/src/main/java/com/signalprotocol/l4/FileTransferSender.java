package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.ProtocolEngine;
import com.signalprotocol.l2.SessionState;
import com.signalprotocol.log.ProtocolLogger;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.zip.CRC32;

/**
 * L4 单向、单文件串行 Macro-Chunk 大文件发送状态机。
 */
public final class FileTransferSender {

    private static final int MAX_CHUNKS_IN_FLIGHT = 2;
    private static final int MAX_L2_QUEUE_DEPTH = 16;

    private enum State {
        IDLE,
        WAIT_RESUME,
        SENDING,
        WAIT_DONE
    }

    @FunctionalInterface
    public interface MessageSender {
        void send(int channelId, L4Message message, boolean ackNow, long nowMs);
    }

    private final ProtocolEngine engine;
    private final ProtocolLogger logger;
    private final MessageSender messageSender;

    private State state = State.IDLE;
    private int transferId;
    private Path sourceFile;
    private long totalSize;
    private int chunkSize;
    private int totalChunks;
    private byte[] sha256;
    private String sha256Hex;
    private RandomAccessFile raf;

    private int currentChunkIdx;
    private int currentChunkOffset;
    private final CRC32 currentChunkCrc = new CRC32();
    private final Set<Integer> awaitingAckChunks = new LinkedHashSet<>();

    private int resumedFromChunk;
    private int retriedChunks;
    private CompletableFuture<FileTransferResult> activeFuture;

    public FileTransferSender(ProtocolEngine engine, ProtocolLogger logger, MessageSender messageSender) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.messageSender = Objects.requireNonNull(messageSender, "messageSender");
    }

    public boolean isActive() {
        return state != State.IDLE;
    }

    public CompletableFuture<FileTransferResult> startSend(
            int transferId,
            Path sourceFile,
            int chunkSize,
            long nowMs) {
        if (state != State.IDLE) {
            CompletableFuture<FileTransferResult> failed = new CompletableFuture<>();
            failed.completeExceptionally(new IllegalStateException("已有正在进行的单向文件传输任务"));
            return failed;
        }
        Objects.requireNonNull(sourceFile, "sourceFile");
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize 必须大于 0: " + chunkSize);
        }
        if (!Files.isRegularFile(sourceFile)) {
            throw new IllegalArgumentException("文件不存在或不是普通文件: " + sourceFile);
        }

        try {
            this.totalSize = Files.size(sourceFile);
            this.sha256 = FileTransferPayloads.sha256File(sourceFile);
            this.sha256Hex = ByteCodec.toHex(this.sha256);
            this.raf = new RandomAccessFile(sourceFile.toFile(), "r");
        } catch (IOException e) {
            closeQuietly();
            CompletableFuture<FileTransferResult> failed = new CompletableFuture<>();
            failed.completeExceptionally(e);
            return failed;
        }

        this.transferId = transferId;
        this.sourceFile = sourceFile;
        this.chunkSize = chunkSize;
        this.totalChunks = (totalSize == 0) ? 0 : (int) ((totalSize + chunkSize - 1) / chunkSize);
        this.currentChunkIdx = 0;
        this.currentChunkOffset = 0;
        this.currentChunkCrc.reset();
        this.awaitingAckChunks.clear();
        this.resumedFromChunk = 0;
        this.retriedChunks = 0;
        this.activeFuture = new CompletableFuture<>();
        this.state = State.WAIT_RESUME;

        byte[] offerPayload = FileTransferPayloads.encodeFileOffer(new FileTransferPayloads.FileOffer(
                transferId,
                totalSize,
                chunkSize,
                sha256,
                sourceFile.getFileName().toString()));
        logger.info("L4-File", "发起 FILE_OFFER: id=" + transferId
                + ", file=" + sourceFile.getFileName()
                + ", size=" + totalSize
                + ", chunkSize=" + chunkSize);
        messageSender.send(
                ProtocolConstants.CH_MESSAGE,
                new L4Message(L4MsgType.FILE_OFFER, L4Status.OK, 0, transferId, offerPayload),
                true,
                nowMs);
        return activeFuture;
    }

    public void onControlMessage(L4Message msg, long nowMs) {
        if (state == State.IDLE) {
            return;
        }
        switch (msg.msgType()) {
            case FILE_RESUME -> handleResume(FileTransferPayloads.decodeFileResume(msg.body()), nowMs);
            case CHUNK_ACK -> handleChunkAck(FileTransferPayloads.decodeChunkAck(msg.body()), nowMs);
            case FILE_DONE -> handleFileDone(FileTransferPayloads.decodeFileDone(msg.body()));
            default -> {
            }
        }
    }

    public void pump(long nowMs) {
        if (state != State.SENDING || engine.state() != SessionState.ESTABLISHED) {
            return;
        }
        int sliceMaxData = Math.max(64, engine.negotiatedMaxPayload() - 16);
        byte[] readBuf = new byte[sliceMaxData];

        while (state == State.SENDING
                && currentChunkIdx < totalChunks
                && awaitingAckChunks.size() < MAX_CHUNKS_IN_FLIGHT
                && engine.channelState(ProtocolConstants.CH_FILE).queuedCount() < MAX_L2_QUEUE_DEPTH) {
            long chunkBaseOffset = (long) currentChunkIdx * chunkSize;
            int thisChunkLen = (int) Math.min(chunkSize, totalSize - chunkBaseOffset);

            if (currentChunkOffset == 0) {
                currentChunkCrc.reset();
            }

            int remaining = thisChunkLen - currentChunkOffset;
            int toRead = Math.min(sliceMaxData, remaining);
            try {
                raf.seek(chunkBaseOffset + currentChunkOffset);
                raf.readFully(readBuf, 0, toRead);
            } catch (IOException e) {
                failTransfer(e);
                return;
            }

            currentChunkCrc.update(readBuf, 0, toRead);
            byte[] sliceBody = FileTransferPayloads.encodeFileDataSlice(
                    currentChunkIdx,
                    currentChunkOffset,
                    readBuf,
                    0,
                    toRead);
            messageSender.send(
                    ProtocolConstants.CH_FILE,
                    new L4Message(L4MsgType.FILE_DATA, L4Status.OK, 0, transferId, sliceBody),
                    false,
                    nowMs);
            currentChunkOffset += toRead;

            if (currentChunkOffset >= thisChunkLen) {
                long crcValue = currentChunkCrc.getValue();
                byte[] checkBody = FileTransferPayloads.encodeChunkCheck(
                        new FileTransferPayloads.ChunkCheck(transferId, currentChunkIdx, thisChunkLen, crcValue));
                messageSender.send(
                        ProtocolConstants.CH_FILE,
                        new L4Message(L4MsgType.CHUNK_CHECK, L4Status.OK, 0, transferId, checkBody),
                        true,
                        nowMs);
                awaitingAckChunks.add(currentChunkIdx);
                currentChunkIdx++;
                currentChunkOffset = 0;
                currentChunkCrc.reset();
            }
        }

        if (state == State.SENDING && currentChunkIdx >= totalChunks && awaitingAckChunks.isEmpty()) {
            state = State.WAIT_DONE;
            byte[] finishBody = FileTransferPayloads.encodeTransferIdOnly(transferId);
            messageSender.send(
                    ProtocolConstants.CH_MESSAGE,
                    new L4Message(L4MsgType.FILE_FINISH, L4Status.OK, 0, transferId, finishBody),
                    true,
                    nowMs);
        }
    }

    public void abort(String reason) {
        if (state != State.IDLE) {
            failTransfer(new IOException("文件发送中止: " + reason));
        }
    }

    private void handleResume(FileTransferPayloads.FileResume resume, long nowMs) {
        if (state != State.WAIT_RESUME || resume.transferId() != transferId) {
            return;
        }
        if (resume.status() != L4Status.OK) {
            failTransfer(new IOException("对端拒绝 FILE_OFFER: status=" + resume.status()));
            return;
        }
        int resumeChunk = Math.max(0, Math.min(totalChunks, resume.nextChunkIdx()));
        this.currentChunkIdx = resumeChunk;
        this.resumedFromChunk = resumeChunk;
        this.currentChunkOffset = 0;
        this.currentChunkCrc.reset();
        this.awaitingAckChunks.clear();
        this.state = State.SENDING;
        logger.info("L4-File", "收到 FILE_RESUME: id=" + transferId + ", 从宏块 #" + resumeChunk + " 开始传输");
        pump(nowMs);
    }

    private void handleChunkAck(FileTransferPayloads.ChunkAck ack, long nowMs) {
        if ((state != State.SENDING && state != State.WAIT_DONE) || ack.transferId() != transferId) {
            return;
        }
        if (ack.result() == L4Status.OK) {
            awaitingAckChunks.remove(ack.chunkIdx());
            pump(nowMs);
            return;
        }
        if (ack.result() == L4Status.RETRY) {
            retriedChunks++;
            logger.warn("L4-File", "收到 CHUNK_ACK(RETRY): id=" + transferId + ", 重传宏块 #" + ack.chunkIdx());
            int retryFrom = Math.max(0, ack.chunkIdx());
            awaitingAckChunks.removeIf(idx -> idx >= retryFrom);
            if (retryFrom < currentChunkIdx) {
                currentChunkIdx = retryFrom;
                currentChunkOffset = 0;
                currentChunkCrc.reset();
            }
            state = State.SENDING;
            pump(nowMs);
            return;
        }
        failTransfer(new IOException("对端中止宏块传输: result=" + ack.result()));
    }

    private void handleFileDone(FileTransferPayloads.FileDone done) {
        if (state != State.WAIT_DONE || done.transferId() != transferId) {
            return;
        }
        CompletableFuture<FileTransferResult> future = activeFuture;
        FileTransferResult result = new FileTransferResult(
                transferId,
                sourceFile,
                totalSize,
                resumedFromChunk,
                retriedChunks,
                sha256Hex);
        int status = done.result();
        cleanupState();
        if (status == L4Status.OK) {
            logger.info("L4-File", "文件发送完成并通过对端 SHA-256 校验: id=" + transferId + ", sha256=" + sha256Hex);
            if (future != null) {
                future.complete(result);
            }
        } else {
            if (future != null) {
                future.completeExceptionally(new IOException("对端整文件校验失败: status=" + status));
            }
        }
    }

    private void failTransfer(Throwable error) {
        CompletableFuture<FileTransferResult> future = activeFuture;
        cleanupState();
        if (future != null) {
            future.completeExceptionally(error);
        }
    }

    private void cleanupState() {
        state = State.IDLE;
        activeFuture = null;
        awaitingAckChunks.clear();
        closeQuietly();
    }

    private void closeQuietly() {
        if (raf != null) {
            try {
                raf.close();
            } catch (IOException ignored) {
            }
            raf = null;
        }
    }
}
