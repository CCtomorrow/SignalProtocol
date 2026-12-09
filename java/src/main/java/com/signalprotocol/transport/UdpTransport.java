package com.signalprotocol.transport;

import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.Objects;

/**
 * UDP 传输适配器（默认启用 FULL_ARQ 模式，单帧严格控制 <= 1200 B）。
 */
public final class UdpTransport extends SignalTransportSession {

    private final DatagramSocket socket;
    private final boolean serverMode;
    private volatile SocketAddress remoteAddress;
    private final Thread readerThread;

    private UdpTransport(
            String name,
            LinkProfile profile,
            DatagramSocket socket,
            SocketAddress remoteAddress,
            boolean serverMode) {
        super(name, profile);
        this.socket = Objects.requireNonNull(socket, "socket");
        this.remoteAddress = remoteAddress;
        this.serverMode = serverMode;
        this.readerThread = new Thread(this::readLoop, name + "-rx");
        this.readerThread.setDaemon(true);
    }

    public static UdpTransport bindServer(int port) throws SocketException {
        return bindServer(port, LinkProfile.udp());
    }

    public static UdpTransport bindServer(int port, LinkProfile profile) throws SocketException {
        DatagramSocket sock = new DatagramSocket(new InetSocketAddress("127.0.0.1", port));
        UdpTransport transport = new UdpTransport("UdpServer", profile, sock, null, true);
        transport.start();
        return transport;
    }

    public static UdpTransport connectClient(String host, int port) throws SocketException {
        return connectClient(host, port, LinkProfile.udp());
    }

    public static UdpTransport connectClient(String host, int port, LinkProfile profile) throws SocketException {
        InetSocketAddress target = new InetSocketAddress(host, port);
        DatagramSocket sock = new DatagramSocket();
        sock.connect(target);
        UdpTransport transport = new UdpTransport("UdpClient", profile, sock, target, false);
        transport.start();
        transport.startClientHandshake();
        return transport;
    }

    private void start() {
        readerThread.start();
        startTicker();
    }

    public int localPort() {
        return socket.getLocalPort();
    }

    private void readLoop() {
        byte[] rxBuf = new byte[Math.max(2048, ProtocolConstants.ABSOLUTE_MAX_PAYLOAD + 64)];
        DatagramPacket packet = new DatagramPacket(rxBuf, rxBuf.length);
        while (!isClosed()) {
            try {
                packet.setLength(rxBuf.length);
                socket.receive(packet);
                // 长驻服务端每次收包同步更新对端地址，支持多轮客户端重连与多代理端口接入
                if (serverMode || remoteAddress == null) {
                    remoteAddress = packet.getSocketAddress();
                }
                onInboundBytes(packet.getData(), packet.getOffset(), packet.getLength());
            } catch (IOException e) {
                if (!isClosed()) {
                    logger.warn("UDP 接收循环异常退出: " + e.getMessage());
                }
                break;
            }
        }
    }

    @Override
    protected void writeBytes(byte[] bytes) throws IOException {
        if (bytes.length > ProtocolConstants.DEFAULT_UDP_MAX_FRAME) {
            logger.warn("UDP 出站帧超出 1200B 建议上限: " + bytes.length + " B");
        }
        SocketAddress target = remoteAddress;
        if (target == null) {
            return;
        }
        DatagramPacket packet = new DatagramPacket(bytes, bytes.length, target);
        socket.send(packet);
    }

    @Override
    protected void closeTransport() {
        socket.close();
        readerThread.interrupt();
    }
}
