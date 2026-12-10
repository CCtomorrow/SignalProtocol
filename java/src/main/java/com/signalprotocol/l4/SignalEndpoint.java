package com.signalprotocol.l4;

import com.signalprotocol.l1.Frame;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l2.ProtocolEngine;
import com.signalprotocol.log.ProtocolLogger;

import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

/**
 * L4 纯单线程 Sans-I/O 应用端点（无并发 Future、无线程锁、无直接磁盘耦合，1:1 对应 C/C++ 核心结构体）。
 */
public final class SignalEndpoint {

    /**
     * 协议事件监听回调接口（由外层异步外壳或测试驱动实现）。
     */
    public interface EndpointListener {
        default void onConnected(int sessionId) {
        }

        default void onClosed(String reason) {
        }

        default void onRpcResponse(int reqId, int status, int cmdId, byte[] body) {
        }

        default void onPush(int cmdId, byte[] body) {
        }

        default void onFileSendComplete(int transferId, FileTransferResult result, Throwable error) {
        }

        default void onFileReceiveComplete(int transferId, String fileName, long totalBytes, String sha256Hex) {
        }
    }

    private record PendingRpc(long deadlineMs, int cmdId) {
    }

    private final ProtocolEngine engine;
    private final ProtocolLogger logger;
    private final FileTransferSender fileSender;
    private final FileTransferReceiver fileReceiver;

    private final Map<Integer, PendingRpc> pendingRpcs = new HashMap<>();
    private final Map<Integer, RpcHandler> rpcHandlers = new HashMap<>();

    private EndpointListener listener = new EndpointListener() {
    };
    private int nextReqId = 1;
    private int nextTransferId = 1;

    public SignalEndpoint(LinkProfile profile, ProtocolLogger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.engine = new ProtocolEngine(profile, logger);
        FileTransferSender.MessageSender sender = (ch, msg, ackNow, nowMs) ->
                engine.sendMessage(ch, L4Codec.encode(msg), true, ackNow, nowMs);
        this.fileSender = new FileTransferSender(
                engine,
                logger,
                sender,
                (tid, res, err) -> listener.onFileSendComplete(tid, res, err));
        this.fileReceiver = new FileTransferReceiver(
                logger,
                sender,
                (tid, name, bytes, sha) -> listener.onFileReceiveComplete(tid, name, bytes, sha));

        this.engine.setOnConnected(sid -> listener.onConnected(sid));
        this.engine.setOnMessage(this::handleL3Message);
        this.engine.setOnClosed(reason -> {
            fileSender.abort(reason);
            fileReceiver.close();
            if (!pendingRpcs.isEmpty()) {
                Iterator<Map.Entry<Integer, PendingRpc>> it = pendingRpcs.entrySet().iterator();
                while (it.hasNext()) {
                    var entry = it.next();
                    it.remove();
                    listener.onRpcResponse(entry.getKey(), L4Status.ABORT, entry.getValue().cmdId(), Frame.EMPTY_PAYLOAD);
                }
            }
            listener.onClosed(reason);
        });
    }

    public void setListener(EndpointListener listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    public void setFileWriteStore(FileStore.FileWriteStore writeStore) {
        fileReceiver.setWriteStore(writeStore);
    }

    public FileStore.FileWriteStore fileWriteStore() {
        return fileReceiver.writeStore();
    }

    public void connect(long nowMs) {
        engine.connect(nowMs);
    }

    public void connectWithSessionId(int sessionId, long nowMs) {
        engine.connectWithSessionId(sessionId, nowMs);
    }

    public void feedBytes(byte[] bytes, long nowMs) {
        engine.feedBytes(bytes, nowMs);
        fileSender.pump(nowMs);
    }

    public void feedBytes(byte[] bytes, int off, int len, long nowMs) {
        engine.feedBytes(bytes, off, len, nowMs);
        fileSender.pump(nowMs);
    }

    public void tick(long nowMs) {
        engine.tick(nowMs);
        fileSender.pump(nowMs);
        checkRpcTimeouts(nowMs);
    }

    /**
     * 拉式发送出口：调用方循环拉取并写出到物理链路，直到返回 0。
     */
    public int pollTransmit(byte[] outBuf, long nowMs) {
        return engine.pollTransmit(outBuf, nowMs);
    }

    public void close(long nowMs) {
        fileSender.abort("本地主动关闭");
        fileReceiver.close();
        engine.close(nowMs);
    }

    /**
     * 发送异步 RPC 请求，返回生成的 {@code reqId}，结果或超时通过 {@link EndpointListener#onRpcResponse} 回调。
     */
    public int sendRequest(int channelId, int cmdId, byte[] body, long timeoutMs, long nowMs) {
        int reqId = nextReqId++;
        if (reqId == 0) {
            reqId = nextReqId++;
        }
        pendingRpcs.put(reqId, new PendingRpc(nowMs + timeoutMs, cmdId));
        L4Message msg = new L4Message(L4MsgType.REQ, L4Status.OK, cmdId, reqId, body);
        engine.sendMessage(channelId, L4Codec.encode(msg), true, true, nowMs);
        return reqId;
    }

    public void push(int channelId, int cmdId, byte[] body, boolean reliable, long nowMs) {
        L4Message msg = new L4Message(L4MsgType.PUSH, L4Status.OK, cmdId, 0, body);
        engine.sendMessage(channelId, L4Codec.encode(msg), reliable, false, nowMs);
    }

    public void registerHandler(int cmdId, RpcHandler handler) {
        Objects.requireNonNull(handler, "handler");
        rpcHandlers.put(cmdId, handler);
    }

    public int sendFile(FileStore.FileReadHandle handle, int chunkSize, long nowMs) {
        int transferId = nextTransferId++;
        if (transferId == 0) {
            transferId = nextTransferId++;
        }
        fileSender.startSend(transferId, handle, chunkSize, nowMs);
        return transferId;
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
                    listener.onRpcResponse(msg.reqId(), msg.status(), msg.cmdId(), msg.body());
                }
            }
            case PUSH -> listener.onPush(msg.cmdId(), msg.body());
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
        Iterator<Map.Entry<Integer, PendingRpc>> it = pendingRpcs.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (nowMs >= entry.getValue().deadlineMs()) {
                it.remove();
                listener.onRpcResponse(entry.getKey(), L4Status.TIMEOUT, entry.getValue().cmdId(), Frame.EMPTY_PAYLOAD);
            }
        }
    }
}
