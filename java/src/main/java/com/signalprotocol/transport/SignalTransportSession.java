package com.signalprotocol.transport;

import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l4.FileReceiveListener;
import com.signalprotocol.l4.FileStore;
import com.signalprotocol.l4.FileTransferResult;
import com.signalprotocol.l4.L4Status;
import com.signalprotocol.l4.LocalFileStore;
import com.signalprotocol.l4.PushListener;
import com.signalprotocol.l4.RpcHandler;
import com.signalprotocol.l4.RpcResponse;
import com.signalprotocol.l4.SignalEndpoint;
import com.signalprotocol.log.SpLogger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 传输适配层公共会话基类（在最外层承接线程锁、{@code CompletableFuture}、本地文件存储与 {@code pollTransmit} 拉式发送循环）。
 */
public abstract class SignalTransportSession implements Closeable {

    protected final SpLogger logger;
    protected final SignalEndpoint endpoint;
    protected final Object engineLock = new Object();

    private final byte[] txBuf = new byte[ProtocolConstants.HEADER_SIZE
            + ProtocolConstants.ABSOLUTE_MAX_PAYLOAD
            + ProtocolConstants.TRAILER_CRC32_SIZE];
    private final CompletableFuture<Integer> connectedFuture = new CompletableFuture<>();
    private final Map<Integer, CompletableFuture<RpcResponse>> pendingRpcFutures = new ConcurrentHashMap<>();
    private final Map<Integer, PushListener> pushListeners = new ConcurrentHashMap<>();
    private final ScheduledExecutorService ticker;

    private volatile FileReceiveListener fileReceiveListener;
    private volatile LocalFileStore localFileStore;
    private CompletableFuture<FileTransferResult> activeFileFuture;
    private Path activeSourceFile;
    private volatile boolean closed;

    protected SignalTransportSession(String name, LinkProfile profile) {
        this.logger = SpLogger.getLogger(name);
        this.endpoint = new SignalEndpoint(profile, logger);
        this.endpoint.setListener(new SignalEndpoint.EndpointListener() {
            @Override
            public void onConnected(int sessionId) {
                logger.info("会话已就绪: sessionId=" + sessionId);
                connectedFuture.complete(sessionId);
            }

            @Override
            public void onRpcResponse(int reqId, int status, int cmdId, byte[] body) {
                CompletableFuture<RpcResponse> future = pendingRpcFutures.remove(reqId);
                if (future == null) {
                    return;
                }
                if (status == L4Status.TIMEOUT) {
                    future.completeExceptionally(new TimeoutException("RPC 请求超时: reqId=" + reqId));
                } else if (status == L4Status.ABORT) {
                    future.completeExceptionally(new IOException("会话已关闭"));
                } else {
                    future.complete(new RpcResponse(status, cmdId, reqId, body));
                }
            }

            @Override
            public void onPush(int cmdId, byte[] body) {
                PushListener listener = pushListeners.get(cmdId);
                if (listener != null) {
                    listener.onPush(cmdId, body);
                }
            }

            @Override
            public void onFileSendComplete(int transferId, FileTransferResult result, Throwable error) {
                CompletableFuture<FileTransferResult> future = activeFileFuture;
                Path src = activeSourceFile;
                activeFileFuture = null;
                activeSourceFile = null;
                if (future == null) {
                    return;
                }
                if (error != null) {
                    future.completeExceptionally(error);
                } else {
                    future.complete(new FileTransferResult(
                            result.transferId(),
                            src,
                            result.totalBytes(),
                            result.resumedFromChunk(),
                            result.retriedChunks(),
                            result.sha256Hex()));
                }
            }

            @Override
            public void onFileReceiveComplete(int transferId, String fileName, long totalBytes, String sha256Hex) {
                FileReceiveListener listener = fileReceiveListener;
                LocalFileStore store = localFileStore;
                if (listener != null && store != null) {
                    listener.onFileReceived(transferId, store.lastSavedFile(), totalBytes, sha256Hex);
                }
            }
        });
        this.ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name + "-tick");
            t.setDaemon(true);
            return t;
        });
    }

    protected final void startTicker() {
        ticker.scheduleAtFixedRate(() -> {
            if (closed) {
                return;
            }
            synchronized (engineLock) {
                if (!closed) {
                    long now = monotonicNowMs();
                    endpoint.tick(now);
                    drainTransmit(now);
                }
            }
        }, 5, 5, TimeUnit.MILLISECONDS);
    }

    protected final void startClientHandshake() {
        synchronized (engineLock) {
            long now = monotonicNowMs();
            endpoint.connect(now);
            drainTransmit(now);
        }
    }

    protected final void onInboundBytes(byte[] data, int off, int len) {
        if (closed || len <= 0) {
            return;
        }
        synchronized (engineLock) {
            if (!closed) {
                long now = monotonicNowMs();
                endpoint.feedBytes(data, off, len, now);
                drainTransmit(now);
            }
        }
    }

    protected final void drainTransmit(long nowMs) {
        while (!closed) {
            int n = endpoint.pollTransmit(txBuf, nowMs);
            if (n <= 0) {
                break;
            }
            try {
                writeBytes(txBuf, 0, n);
            } catch (IOException e) {
                if (!closed) {
                    logger.warn("发送底层字节失败: " + e.getMessage());
                }
                break;
            }
        }
    }

    protected final boolean isClosed() {
        return closed;
    }

    protected static long monotonicNowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    protected abstract void writeBytes(byte[] buf, int off, int len) throws IOException;

    public CompletableFuture<Integer> connectedFuture() {
        return connectedFuture;
    }

    public int awaitConnected(long timeout, TimeUnit unit) throws Exception {
        return connectedFuture.get(timeout, unit);
    }

    public CompletableFuture<RpcResponse> request(int channelId, int cmdId, byte[] body, long timeoutMs) {
        synchronized (engineLock) {
            long now = monotonicNowMs();
            CompletableFuture<RpcResponse> future = new CompletableFuture<>();
            int reqId = endpoint.sendRequest(channelId, cmdId, body, timeoutMs, now);
            pendingRpcFutures.put(reqId, future);
            drainTransmit(now);
            return future;
        }
    }

    public void push(int channelId, int cmdId, byte[] body, boolean reliable) {
        synchronized (engineLock) {
            long now = monotonicNowMs();
            endpoint.push(channelId, cmdId, body, reliable, now);
            drainTransmit(now);
        }
    }

    public void registerHandler(int cmdId, RpcHandler handler) {
        endpoint.registerHandler(cmdId, handler);
    }

    public void registerPushListener(int cmdId, PushListener listener) {
        Objects.requireNonNull(listener, "listener");
        pushListeners.put(cmdId, listener);
    }

    public CompletableFuture<FileTransferResult> sendFile(Path sourceFile, int chunkSize) {
        Objects.requireNonNull(sourceFile, "sourceFile");
        synchronized (engineLock) {
            if (activeFileFuture != null) {
                CompletableFuture<FileTransferResult> failed = new CompletableFuture<>();
                failed.completeExceptionally(new IllegalStateException("已有正在进行的单向文件传输任务"));
                return failed;
            }
            try {
                FileStore.FileReadHandle handle = LocalFileStore.openReadHandle(sourceFile);
                CompletableFuture<FileTransferResult> future = new CompletableFuture<>();
                this.activeFileFuture = future;
                this.activeSourceFile = sourceFile;
                long now = monotonicNowMs();
                endpoint.sendFile(handle, chunkSize, now);
                drainTransmit(now);
                return future;
            } catch (IOException e) {
                CompletableFuture<FileTransferResult> failed = new CompletableFuture<>();
                failed.completeExceptionally(e);
                return failed;
            }
        }
    }

    public void enableFileReceive(Path receiveDir, FileReceiveListener listener) throws IOException {
        LocalFileStore store = new LocalFileStore(receiveDir);
        this.localFileStore = store;
        this.fileReceiveListener = listener;
        endpoint.setFileWriteStore(store);
    }

    public SignalEndpoint endpoint() {
        return endpoint;
    }

    public void setCorruptReceivedChunkOnce(int chunkIdx) {
        synchronized (engineLock) {
            if (localFileStore != null) {
                localFileStore.setCorruptOnceChunkIdx(chunkIdx);
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        synchronized (engineLock) {
            try {
                long now = monotonicNowMs();
                endpoint.close(now);
                int n;
                while ((n = endpoint.pollTransmit(txBuf, now)) > 0) {
                    writeBytes(txBuf, 0, n);
                }
            } catch (Exception ignored) {
            }
        }
        ticker.shutdownNow();
        closeTransport();
    }

    protected abstract void closeTransport() throws IOException;
}
