package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.ProtocolEngine;
import com.signalprotocol.l2.SessionState;
import com.signalprotocol.log.ProtocolLogger;

import java.io.IOException;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * L4 单向、单文件串行 Macro-Chunk 大文件发送纯状态机（无并发 Future 与直接磁盘耦合）。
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

    @FunctionalInterface
    public interface CompletionCallback {
        void onComplete(int transferId, FileTransferResult result, Throwable error);
    }

    private final ProtocolEngine engine;
    private final ProtocolLogger logger;
    private final MessageSender messageSender;
    private final CompletionCallback completionCallback;

    private State state = State.IDLE;
    private int transferId;
    private FileStore.FileReadHandle readHandle;
    private long totalSize;
    private int chunkSize;
    private int totalChunks;
    private String sha256Hex;
    private byte[] readBuf = new byte[ProtocolConstants.DEFAULT_TCP_MAX_PAYLOAD];

    private int currentChunkIdx;
    private int currentChunkOffset;
    private final CRC32 currentChunkCrc = new CRC32();
    private long awaitingAckMask;
    private int awaitingAckBase;
    private int awaitingAckCount;

    private int resumedFromChunk;
    private int retriedChunks;

    public FileTransferSender(
            ProtocolEngine engine,
            ProtocolLogger logger,
            MessageSender messageSender,
            CompletionCallback completionCallback) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.messageSender = Objects.requireNonNull(messageSender, "messageSender");
        this.completionCallback = Objects.requireNonNull(completionCallback, "completionCallback");
    }

    public boolean isActive() {
        return state != State.IDLE;
    }

    public void startSend(
            int transferId,
            FileStore.FileReadHandle handle,
            int chunkSize,
            long nowMs) {
        if (state != State.IDLE) {
            throw new IllegalStateException("已有正在进行的单向文件传输任务");
        }
        Objects.requireNonNull(handle, "handle");
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize 必须大于 0: " + chunkSize);
        }

        this.transferId = transferId;
        this.readHandle = handle;
        this.totalSize = handle.totalSize();
        this.chunkSize = chunkSize;
        this.totalChunks = (totalSize == 0) ? 0 : (int) ((totalSize + chunkSize - 1) / chunkSize);
        byte[] sha256 = handle.sha256();
        this.sha256Hex = ByteCodec.toHex(sha256);

        this.currentChunkIdx = 0;
        this.currentChunkOffset = 0;
        this.currentChunkCrc.reset();
        this.awaitingAckMask = 0L;
        this.awaitingAckBase = 0;
        this.awaitingAckCount = 0;
        this.resumedFromChunk = 0;
        this.retriedChunks = 0;
        this.state = State.WAIT_RESUME;

        byte[] offerPayload = FileTransferPayloads.encodeFileOffer(new FileTransferPayloads.FileOffer(
                transferId,
                totalSize,
                chunkSize,
                sha256,
                handle.fileName()));
        logger.info("L4-File", "发起 FILE_OFFER: id=" + transferId
                + ", file=" + handle.fileName()
                + ", size=" + totalSize
                + ", chunkSize=" + chunkSize);
        messageSender.send(
                ProtocolConstants.CH_MESSAGE,
                new L4Message(L4MsgType.FILE_OFFER, L4Status.OK, 0, transferId, offerPayload),
                true,
                nowMs);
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
        if (readBuf.length < sliceMaxData) {
            readBuf = new byte[sliceMaxData];
        }

        while (state == State.SENDING
                && currentChunkIdx < totalChunks
                && awaitingAckCount < MAX_CHUNKS_IN_FLIGHT
                && engine.channelState(ProtocolConstants.CH_FILE).queuedCount() < MAX_L2_QUEUE_DEPTH) {
            long chunkBaseOffset = (long) currentChunkIdx * chunkSize;
            int thisChunkLen = (int) Math.min(chunkSize, totalSize - chunkBaseOffset);

            if (currentChunkOffset == 0) {
                currentChunkCrc.reset();
            }

            int remaining = thisChunkLen - currentChunkOffset;
            int toRead = Math.min(sliceMaxData, remaining);
            try {
                readHandle.readAt(chunkBaseOffset + currentChunkOffset, readBuf, 0, toRead);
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
                markChunkAwaitingAck(currentChunkIdx);
                currentChunkIdx++;
                currentChunkOffset = 0;
                currentChunkCrc.reset();
            }
        }

        if (state == State.SENDING && currentChunkIdx >= totalChunks && awaitingAckCount == 0) {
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
        this.awaitingAckBase = resumeChunk;
        this.awaitingAckMask = 0L;
        this.awaitingAckCount = 0;
        this.currentChunkOffset = 0;
        this.currentChunkCrc.reset();
        this.state = State.SENDING;
        logger.info("L4-File", "收到 FILE_RESUME: id=" + transferId + ", 从宏块 #" + resumeChunk + " 开始传输");
        pump(nowMs);
    }

    private void handleChunkAck(FileTransferPayloads.ChunkAck ack, long nowMs) {
        if ((state != State.SENDING && state != State.WAIT_DONE) || ack.transferId() != transferId) {
            return;
        }
        if (ack.result() == L4Status.OK) {
            clearChunkAwaitingAck(ack.chunkIdx());
            pump(nowMs);
            return;
        }
        if (ack.result() == L4Status.RETRY) {
            retriedChunks++;
            logger.warn("L4-File", "收到 CHUNK_ACK(RETRY): id=" + transferId + ", 重传宏块 #" + ack.chunkIdx());
            int retryFrom = Math.max(0, ack.chunkIdx());
            if (retryFrom < currentChunkIdx) {
                currentChunkIdx = retryFrom;
                currentChunkOffset = 0;
                currentChunkCrc.reset();
            }
            // 回退清除 >= retryFrom 的在途标记
            for (int c = retryFrom; c < awaitingAckBase + 64; c++) {
                clearChunkAwaitingAck(c);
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
        int tid = transferId;
        FileTransferResult result = new FileTransferResult(
                tid,
                null,
                totalSize,
                resumedFromChunk,
                retriedChunks,
                sha256Hex);
        int status = done.result();
        cleanupState();
        if (status == L4Status.OK) {
            logger.info("L4-File", "文件发送完成并通过对端 SHA-256 校验: id=" + tid + ", sha256=" + sha256Hex);
            completionCallback.onComplete(tid, result, null);
        } else {
            completionCallback.onComplete(tid, null, new IOException("对端整文件校验失败: status=" + status));
        }
    }

    private void markChunkAwaitingAck(int chunkIdx) {
        if (awaitingAckCount == 0) {
            awaitingAckBase = chunkIdx;
        }
        int bit = chunkIdx - awaitingAckBase;
        if (bit >= 0 && bit < 64 && (awaitingAckMask & (1L << bit)) == 0L) {
            awaitingAckMask |= (1L << bit);
            awaitingAckCount++;
        }
    }

    private void clearChunkAwaitingAck(int chunkIdx) {
        int bit = chunkIdx - awaitingAckBase;
        if (bit >= 0 && bit < 64 && (awaitingAckMask & (1L << bit)) != 0L) {
            awaitingAckMask &= ~(1L << bit);
            awaitingAckCount--;
            while (awaitingAckCount > 0 && (awaitingAckMask & 1L) == 0L) {
                awaitingAckMask >>>= 1;
                awaitingAckBase++;
            }
        }
    }

    private void failTransfer(Throwable error) {
        int tid = transferId;
        cleanupState();
        completionCallback.onComplete(tid, null, error);
    }

    private void cleanupState() {
        state = State.IDLE;
        awaitingAckMask = 0L;
        awaitingAckCount = 0;
        if (readHandle != null) {
            try {
                readHandle.close();
            } catch (IOException ignored) {
            }
            readHandle = null;
        }
    }
}
