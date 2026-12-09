package com.signalprotocol.transport;

import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l4.FileReceiveListener;
import com.signalprotocol.l4.FileTransferResult;
import com.signalprotocol.l4.PushListener;
import com.signalprotocol.l4.RpcHandler;
import com.signalprotocol.l4.RpcResponse;
import com.signalprotocol.l4.SignalEndpoint;
import com.signalprotocol.log.SpLogger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 传输适配层公共会话基类（统一锁保护 Sans-I/O 端点、收包线程与 5ms 周期 tick 调度）。
 */
public abstract class SignalTransportSession implements Closeable {

    protected final SpLogger logger;
    protected final SignalEndpoint endpoint;
    protected final Object engineLock = new Object();
    private final CompletableFuture<Integer> connectedFuture = new CompletableFuture<>();
    private final ScheduledExecutorService ticker;
    private volatile boolean closed;

    protected SignalTransportSession(String name, LinkProfile profile) {
        this.logger = SpLogger.getLogger(name);
        this.endpoint = new SignalEndpoint(profile, logger);
        this.endpoint.setOnEmitBytes(this::writeOutboundBytesSafe);
        this.endpoint.setOnConnected(sid -> {
            logger.info("会话已就绪: sessionId=" + sid);
            connectedFuture.complete(sid);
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
                    endpoint.tick(monotonicNowMs());
                }
            }
        }, 5, 5, TimeUnit.MILLISECONDS);
    }

    protected final void startClientHandshake() {
        synchronized (engineLock) {
            endpoint.connect(monotonicNowMs());
        }
    }

    protected final void onInboundBytes(byte[] data, int off, int len) {
        if (closed || len <= 0) {
            return;
        }
        synchronized (engineLock) {
            if (!closed) {
                endpoint.feedBytes(data, off, len, monotonicNowMs());
            }
        }
    }

    protected final boolean isClosed() {
        return closed;
    }

    protected static long monotonicNowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private void writeOutboundBytesSafe(byte[] bytes) {
        if (closed) {
            return;
        }
        try {
            writeBytes(bytes);
        } catch (IOException e) {
            if (!closed) {
                logger.warn("发送底层字节失败: " + e.getMessage());
            }
        }
    }

    protected abstract void writeBytes(byte[] bytes) throws IOException;

    public CompletableFuture<Integer> connectedFuture() {
        return connectedFuture;
    }

    public int awaitConnected(long timeout, TimeUnit unit) throws Exception {
        return connectedFuture.get(timeout, unit);
    }

    public CompletableFuture<RpcResponse> request(int channelId, int cmdId, byte[] body, long timeoutMs) {
        synchronized (engineLock) {
            return endpoint.request(channelId, cmdId, body, timeoutMs, monotonicNowMs());
        }
    }

    public void push(int channelId, int cmdId, byte[] body, boolean reliable) {
        synchronized (engineLock) {
            endpoint.push(channelId, cmdId, body, reliable, monotonicNowMs());
        }
    }

    public void registerHandler(int cmdId, RpcHandler handler) {
        endpoint.registerHandler(cmdId, handler);
    }

    public void registerPushListener(int cmdId, PushListener listener) {
        endpoint.registerPushListener(cmdId, listener);
    }

    public CompletableFuture<FileTransferResult> sendFile(Path sourceFile, int chunkSize) {
        Objects.requireNonNull(sourceFile, "sourceFile");
        synchronized (engineLock) {
            return endpoint.sendFile(sourceFile, chunkSize, monotonicNowMs());
        }
    }

    public void enableFileReceive(Path receiveDir, FileReceiveListener listener) throws IOException {
        endpoint.enableFileReceive(receiveDir, listener);
    }

    public SignalEndpoint endpoint() {
        return endpoint;
    }

    public void setCorruptReceivedChunkOnce(int chunkIdx) {
        synchronized (engineLock) {
            endpoint.setCorruptReceivedChunkOnce(chunkIdx);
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
                endpoint.close(monotonicNowMs());
            } catch (Exception ignored) {
            }
        }
        ticker.shutdownNow();
        closeTransport();
    }

    protected abstract void closeTransport() throws IOException;
}
