package com.signalprotocol.demo;

import com.signalprotocol.log.SpLogger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 真实 TCP 极端半包与微延迟粘包拆分代理。
 */
public final class FaultyTcpProxy implements Closeable {

    private final LinkFaultProfile profile;
    private final SpLogger logger;
    private final ServerSocket serverSocket;
    private final int backendPort;
    private final Random random;
    private final Thread acceptThread;
    private volatile boolean closed;

    private final AtomicLong totalBytesForwarded = new AtomicLong();
    private final AtomicLong splitChunkCount = new AtomicLong();

    public FaultyTcpProxy(int listenPort, int backendPort, LinkFaultProfile profile) throws IOException {
        this.profile = Objects.requireNonNull(profile, "profile");
        this.logger = SpLogger.getLogger("TcpProxy[" + profile.name() + "]");
        this.backendPort = backendPort;
        this.random = new Random(profile.seed());
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress("127.0.0.1", listenPort));
        this.acceptThread = new Thread(this::acceptLoop, "tcp-proxy-accept-" + listenPort);
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public int listenPort() {
        return serverSocket.getLocalPort();
    }

    public void resetStats() {
        totalBytesForwarded.set(0);
        splitChunkCount.set(0);
    }

    public String statsSummary() {
        return String.format("bytes=%d, splitChunks=%d", totalBytesForwarded.get(), splitChunkCount.get());
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                Socket backend = new Socket();
                backend.setTcpNoDelay(true);
                backend.connect(new InetSocketAddress("127.0.0.1", backendPort), 5000);

                Thread up = new Thread(() -> pipeSplit(client, backend), "tcp-proxy-up");
                Thread down = new Thread(() -> pipeSplit(backend, client), "tcp-proxy-down");
                up.setDaemon(true);
                down.setDaemon(true);
                up.start();
                down.start();
            } catch (IOException e) {
                if (!closed) {
                    logger.warn("TCP 代理 accept 退出: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void pipeSplit(Socket src, Socket dst) {
        byte[] buf = new byte[4096];
        int minSplit = Math.max(1, profile.tcpSplitMinBytes());
        int maxSplit = Math.max(minSplit, profile.tcpSplitMaxBytes());
        try (InputStream in = src.getInputStream(); OutputStream out = dst.getOutputStream()) {
            while (!closed) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                int pos = 0;
                while (pos < n && !closed) {
                    int chunkLen;
                    int delayMs;
                    synchronized (random) {
                        chunkLen = minSplit + random.nextInt(maxSplit - minSplit + 1);
                        int span = Math.max(0, profile.maxDelayMs() - profile.minDelayMs());
                        delayMs = profile.minDelayMs() + (span > 0 ? random.nextInt(span + 1) : 0);
                    }
                    int actual = Math.min(chunkLen, n - pos);
                    out.write(buf, pos, actual);
                    out.flush();
                    totalBytesForwarded.addAndGet(actual);
                    splitChunkCount.incrementAndGet();
                    pos += actual;
                    if (delayMs > 0 && pos < n) {
                        try {
                            Thread.sleep(delayMs);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly(src);
            closeQuietly(dst);
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        serverSocket.close();
        acceptThread.interrupt();
    }
}
