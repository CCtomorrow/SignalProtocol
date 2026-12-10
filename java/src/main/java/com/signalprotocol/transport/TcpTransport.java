package com.signalprotocol.transport;

import com.signalprotocol.l2.LinkProfile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * TCP 传输适配器（自动切换 TCP_LIGHT 模式并强制开启 TCP_NODELAY）。
 */
public final class TcpTransport extends SignalTransportSession {

    private final ServerSocket serverSocket;
    private volatile Socket socket;
    private volatile OutputStream out;
    private final Thread workerThread;

    private TcpTransport(String name, LinkProfile profile, ServerSocket serverSocket, Socket clientSocket)
            throws IOException {
        super(name, profile);
        this.serverSocket = serverSocket;
        if (clientSocket != null) {
            attachSocket(clientSocket);
        }
        this.workerThread = new Thread(this::ioLoop, name + "-io");
        this.workerThread.setDaemon(true);
    }

    public static TcpTransport startServer(int port) throws IOException {
        return startServer(port, LinkProfile.tcp());
    }

    public static TcpTransport startServer(int port, LinkProfile profile) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("127.0.0.1", port));
        TcpTransport transport = new TcpTransport("TcpServer", profile, ss, null);
        transport.start();
        return transport;
    }

    public static TcpTransport connectClient(String host, int port) throws IOException {
        return connectClient(host, port, LinkProfile.tcp());
    }

    public static TcpTransport connectClient(String host, int port, LinkProfile profile) throws IOException {
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 5000);
        TcpTransport transport = new TcpTransport("TcpClient", profile, null, sock);
        transport.start();
        transport.startClientHandshake();
        return transport;
    }

    private void start() {
        workerThread.start();
        startTicker();
    }

    public int localPort() {
        if (serverSocket != null) {
            return serverSocket.getLocalPort();
        }
        return socket != null ? socket.getLocalPort() : -1;
    }

    private void attachSocket(Socket s) throws IOException {
        s.setTcpNoDelay(true);
        this.socket = s;
        this.out = s.getOutputStream();
    }

    private void detachSocket() {
        Socket s = this.socket;
        this.socket = null;
        this.out = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void ioLoop() {
        try {
            if (serverSocket != null) {
                while (!isClosed()) {
                    Socket accepted = serverSocket.accept();
                    attachSocket(accepted);
                    readFromSocket(accepted);
                    synchronized (engineLock) {
                        endpoint.engine().parser().reset();
                    }
                    detachSocket();
                }
            } else if (socket != null) {
                readFromSocket(socket);
            }
        } catch (IOException e) {
            if (!isClosed()) {
                logger.warn("TCP 接收循环异常退出: " + e.getMessage());
            }
        }
    }

    private void readFromSocket(Socket targetSocket) {
        try (InputStream in = targetSocket.getInputStream()) {
            byte[] buf = new byte[8192];
            while (!isClosed()) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                onInboundBytes(buf, 0, n);
            }
        } catch (IOException e) {
            if (!isClosed()) {
                logger.warn("TCP 连接读取结束: " + e.getMessage());
            }
        }
    }

    @Override
    protected void writeBytes(byte[] buf, int off, int len) throws IOException {
        OutputStream targetOut = this.out;
        if (targetOut == null) {
            return;
        }
        synchronized (targetOut) {
            targetOut.write(buf, off, len);
            targetOut.flush();
        }
    }

    @Override
    protected void closeTransport() throws IOException {
        if (socket != null) {
            socket.close();
        }
        if (serverSocket != null) {
            serverSocket.close();
        }
        workerThread.interrupt();
    }
}
