package com.signalprotocol.l4;

import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l2.ProtocolEngine;
import com.signalprotocol.log.ProtocolLogger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * L4 应用端点（聚合 L1/L2/L3 引擎 + 内置 RPC 配对 + 单向 Macro-Chunk 大文件收发）。
 * <p>
 * 同样遵循 Sans-I/O 驱动方式：不自建阻塞网络线程，由外部测试回环或 Transport Adapter 驱动。
 */
public final class SignalEndpoint {

    private record PendingRpc(long deadlineMs, CompletableFuture<RpcResponse> future) {
    }

    private final ProtocolEngine engine;
    private final ProtocolLogger logger;
    private final FileTransferSender fileSender;
    private final FileTransferReceiver fileReceiver;

    private final AtomicInteger reqIdSeq = new AtomicInteger(1);
    private final AtomicInteger transferIdSeq = new AtomicInteger(1);
    private final Map<Integer, PendingRpc> pendingRpcs = new ConcurrentHashMap<>();
    private final Map<Integer, RpcHandler> rpcHandlers = new ConcurrentHashMap<>();
    private final Map<Integer, PushListener> pushListeners = new ConcurrentHashMap<>();

    public SignalEndpoint(LinkProfile profile, ProtocolLogger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.engine = new ProtocolEngine(profile, logger);
        FileTransferSender.MessageSender sender = (ch, msg, ackNow, nowMs) ->
                engine.sendMessage(ch, L4Codec.encode(msg), true, ackNow, nowMs);
        this.fileSender = new FileTransferSender(engine, logger, sender);
        this.fileReceiver = new FileTransferReceiver(logger, sender);

        this.engine.setOnMessage((ch, raw) -> handleL3Message(ch, raw, lastTickNowMs));
        this.engine.setOnClosed(reason -> {
            fileSender.abort(reason);
            fileReceiver.close();
            pendingRpcs.forEach((id, pending) ->
                    pending.future().completeExceptionally(new IOException("会话已关闭: " + reason)));
            pendingRpcs.clear();
        });
    }

    private long lastTickNowMs;

    public void setOnEmitBytes(Consumer<byte[]> onEmitBytes) {
        engine.setOnEmitBytes(onEmitBytes);
    }

    public void setOnConnected(IntConsumer onConnected) {
        engine.setOnConnected(onConnected);
    }

    public void connect(long nowMs) {
        this.lastTickNowMs = nowMs;
        engine.connect(nowMs);
    }

    public void connectWithSessionId(int sessionId, long nowMs) {
        this.lastTickNowMs = nowMs;
        engine.connectWithSessionId(sessionId, nowMs);
    }

    public void feedBytes(byte[] bytes, long nowMs) {
        this.lastTickNowMs = nowMs;
        engine.feedBytes(bytes, nowMs);
        fileSender.pump(nowMs);
    }

    public void feedBytes(byte[] bytes, int off, int len, long nowMs) {
        this.lastTickNowMs = nowMs;
        engine.feedBytes(bytes, off, len, nowMs);
        fileSender.pump(nowMs);
    }

    public void tick(long nowMs) {
        this.lastTickNowMs = nowMs;
        engine.tick(nowMs);
        fileSender.pump(nowMs);
        checkRpcTimeouts(nowMs);
    }

    public void close(long nowMs) {
        this.lastTickNowMs = nowMs;
        fileSender.abort("本地主动关闭");
        fileReceiver.close();
        engine.close(nowMs);
    }

    /**
     * 发起异步 RPC 请求，协议自动分配 ReqID 并在收到响应或超时时完成 Future。
     */
    public CompletableFuture<RpcResponse> request(
            int channelId,
            int cmdId,
            byte[] body,
            long timeoutMs,
            long nowMs) {
        this.lastTickNowMs = nowMs;
        int reqId = reqIdSeq.getAndIncrement();
        CompletableFuture<RpcResponse> future = new CompletableFuture<>();
        pendingRpcs.put(reqId, new PendingRpc(nowMs + timeoutMs, future));

        L4Message msg = new L4Message(L4MsgType.REQ, L4Status.OK, cmdId, reqId, body);
        engine.sendMessage(channelId, L4Codec.encode(msg), true, true, nowMs);
        return future;
    }

    /**
     * 发送单向事件/遥测推送（无需配对响应）。
     */
    public void push(int channelId, int cmdId, byte[] body, boolean reliable, long nowMs) {
        this.lastTickNowMs = nowMs;
        L4Message msg = new L4Message(L4MsgType.PUSH, L4Status.OK, cmdId, 0, body);
        engine.sendMessage(channelId, L4Codec.encode(msg), reliable, false, nowMs);
    }

    public void registerHandler(int cmdId, RpcHandler handler) {
        Objects.requireNonNull(handler, "handler");
        rpcHandlers.put(cmdId, handler);
    }

    public void registerPushListener(int cmdId, PushListener listener) {
        Objects.requireNonNull(listener, "listener");
        pushListeners.put(cmdId, listener);
    }

    public CompletableFuture<FileTransferResult> sendFile(Path sourceFile, int chunkSize, long nowMs) {
        this.lastTickNowMs = nowMs;
        int transferId = transferIdSeq.getAndIncrement();
        return fileSender.startSend(transferId, sourceFile, chunkSize, nowMs);
    }

    public void enableFileReceive(Path receiveDir, FileReceiveListener listener) throws IOException {
        fileReceiver.enable(receiveDir, listener);
    }

    public void setCorruptReceivedChunkOnce(int chunkIdx) {
        fileReceiver.setCorruptOnceChunkIdx(chunkIdx);
    }

    public int committedFileChunkIdx() {
        return fileReceiver.committedNextChunkIdx();
    }

    public ProtocolEngine engine() {
        return engine;
    }

    private void handleL3Message(int channelId, byte[] raw, long nowMs) {
        L4Message msg;
        try {
            msg = L4Codec.decode(raw);
        } catch (IllegalArgumentException e) {
            logger.warn("L4", "收到非法 L4 消息: " + e.getMessage());
            return;
        }

        switch (msg.msgType()) {
            case REQ -> handleIncomingReq(channelId, msg, nowMs);
            case RESP -> {
                PendingRpc pending = pendingRpcs.remove(msg.reqId());
                if (pending != null) {
                    pending.future().complete(new RpcResponse(msg.status(), msg.cmdId(), msg.reqId(), msg.body()));
                }
            }
            case PUSH -> {
                PushListener listener = pushListeners.get(msg.cmdId());
                if (listener != null) {
                    listener.onPush(msg.cmdId(), msg.body());
                }
            }
            case FILE_RESUME, CHUNK_ACK, FILE_DONE -> fileSender.onControlMessage(msg, nowMs);
            case FILE_OFFER, FILE_DATA, CHUNK_CHECK, FILE_FINISH -> fileReceiver.onMessage(msg, nowMs);
        }
    }

    private void handleIncomingReq(int channelId, L4Message req, long nowMs) {
        RpcHandler handler = rpcHandlers.get(req.cmdId());
        if (handler == null) {
            L4Message resp = new L4Message(L4MsgType.RESP, L4Status.UNKNOWN_CMD, req.cmdId(), req.reqId(), null);
            engine.sendMessage(channelId, L4Codec.encode(resp), true, true, nowMs);
            return;
        }
        try {
            RpcHandler.Result result = handler.handle(req.cmdId(), req.body());
            L4Message resp = new L4Message(
                    L4MsgType.RESP,
                    result.status(),
                    req.cmdId(),
                    req.reqId(),
                    result.body());
            engine.sendMessage(channelId, L4Codec.encode(resp), true, true, nowMs);
        } catch (Exception e) {
            logger.error("L4", "RPC 处理器执行异常: cmdId=" + req.cmdId(), e);
            L4Message resp = new L4Message(L4MsgType.RESP, L4Status.INTERNAL_ERR, req.cmdId(), req.reqId(), null);
            engine.sendMessage(channelId, L4Codec.encode(resp), true, true, nowMs);
        }
    }

    private void checkRpcTimeouts(long nowMs) {
        if (pendingRpcs.isEmpty()) {
            return;
        }
        var it = pendingRpcs.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (nowMs >= entry.getValue().deadlineMs()) {
                it.remove();
                entry.getValue().future().completeExceptionally(
                        new TimeoutException("RPC 请求超时: reqId=" + entry.getKey()));
            }
        }
    }
}
