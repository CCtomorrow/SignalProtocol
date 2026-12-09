package com.signalprotocol.demo;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.FrameType;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.log.SpLogger;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 真实 UDP 故障注入代理。
 * <p>
 * 对客户端表现为独立的服务端 UDP 端口，将收发数据报按 {@link LinkFaultProfile} 注入丢包、
 * 定向丢 ACK、乱序延迟、比特误码、伪魔数垃圾前导与 USB HID 1024B 定长补零后转发给真实后端。
 */
public final class FaultyUdpProxy implements Closeable {

    private final LinkFaultProfile profile;
    private final SpLogger logger;
    private final DatagramSocket frontSocket;
    private final DatagramSocket backSocket;
    private final InetSocketAddress backendAddress;
    private final Random random;
    private final ScheduledExecutorService scheduler;
    private final Thread frontRxThread;
    private final Thread backRxThread;

    private volatile SocketAddress clientAddress;
    private volatile boolean closed;

    private final AtomicLong totalPackets = new AtomicLong();
    private final AtomicLong droppedUp = new AtomicLong();
    private final AtomicLong droppedDown = new AtomicLong();
    private final AtomicLong droppedAck = new AtomicLong();
    private final AtomicLong reordered = new AtomicLong();
    private final AtomicLong corrupted = new AtomicLong();
    private final AtomicLong garbageInjected = new AtomicLong();
    private final AtomicLong paddedToReport = new AtomicLong();

    public FaultyUdpProxy(int listenPort, int backendPort, LinkFaultProfile profile) throws IOException {
        this.profile = Objects.requireNonNull(profile, "profile");
        this.logger = SpLogger.getLogger("UdpProxy[" + profile.name() + "]");
        this.frontSocket = new DatagramSocket(new InetSocketAddress("127.0.0.1", listenPort));
        this.backSocket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        this.backendAddress = new InetSocketAddress("127.0.0.1", backendPort);
        this.random = new Random(profile.seed());
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "udp-proxy-tx-" + listenPort);
            t.setDaemon(true);
            return t;
        });
        this.frontRxThread = new Thread(this::frontLoop, "udp-proxy-front-" + listenPort);
        this.frontRxThread.setDaemon(true);
        this.backRxThread = new Thread(this::backLoop, "udp-proxy-back-" + listenPort);
        this.backRxThread.setDaemon(true);
        this.frontRxThread.start();
        this.backRxThread.start();
    }

    public int listenPort() {
        return frontSocket.getLocalPort();
    }

    public void resetStats() {
        totalPackets.set(0);
        droppedUp.set(0);
        droppedDown.set(0);
        droppedAck.set(0);
        reordered.set(0);
        corrupted.set(0);
        garbageInjected.set(0);
        paddedToReport.set(0);
    }

    public String statsSummary() {
        return String.format(
                "total=%d, dropUp=%d, dropDown=%d, dropAck=%d, reorder=%d, corrupt=%d, garbage=%d, hidPad=%d",
                totalPackets.get(),
                droppedUp.get(),
                droppedDown.get(),
                droppedAck.get(),
                reordered.get(),
                corrupted.get(),
                garbageInjected.get(),
                paddedToReport.get());
    }

    private void frontLoop() {
        byte[] buf = new byte[4096];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (!closed) {
            try {
                pkt.setLength(buf.length);
                frontSocket.receive(pkt);
                clientAddress = pkt.getSocketAddress();
                byte[] copy = Arrays.copyOfRange(pkt.getData(), pkt.getOffset(), pkt.getOffset() + pkt.getLength());
                forwardPacket(copy, true, backSocket, backendAddress);
            } catch (IOException e) {
                if (!closed) {
                    logger.warn("上行代理接收退出: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void backLoop() {
        byte[] buf = new byte[4096];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (!closed) {
            try {
                pkt.setLength(buf.length);
                backSocket.receive(pkt);
                SocketAddress targetClient = clientAddress;
                if (targetClient == null) {
                    continue;
                }
                byte[] copy = Arrays.copyOfRange(pkt.getData(), pkt.getOffset(), pkt.getOffset() + pkt.getLength());
                forwardPacket(copy, false, frontSocket, targetClient);
            } catch (IOException e) {
                if (!closed) {
                    logger.warn("下行代理接收退出: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void forwardPacket(byte[] raw, boolean upstream, DatagramSocket outSocket, SocketAddress target) {
        totalPackets.incrementAndGet();

        boolean isAck;
        double dropRoll;
        double corruptRoll;
        double garbageRoll;
        double reorderRoll;
        int delayMs;

        synchronized (random) {
            isAck = isAckFrame(raw);
            if (profile.ackDropRate() > 0 && isAck && random.nextDouble() < profile.ackDropRate()) {
                droppedAck.incrementAndGet();
                return;
            }
            dropRoll = random.nextDouble();
            double dropLimit = upstream ? profile.upDropRate() : profile.downDropRate();
            if (dropRoll < dropLimit) {
                if (upstream) {
                    droppedUp.incrementAndGet();
                } else {
                    droppedDown.incrementAndGet();
                }
                return;
            }
            corruptRoll = random.nextDouble();
            garbageRoll = random.nextDouble();
            reorderRoll = random.nextDouble();
            int span = Math.max(0, profile.maxDelayMs() - profile.minDelayMs());
            delayMs = profile.minDelayMs() + (span > 0 ? random.nextInt(span + 1) : 0);
            if (reorderRoll < profile.reorderRate()) {
                delayMs += 15 + random.nextInt(25);
                reordered.incrementAndGet();
            }
        }

        byte[] payload = raw;
        if (profile.corruptByteRate() > 0 && corruptRoll < profile.corruptByteRate() && payload.length > 0) {
            payload = Arrays.copyOf(payload, payload.length);
            int pos;
            synchronized (random) {
                pos = random.nextInt(payload.length);
            }
            payload[pos] ^= 0x01;
            corrupted.incrementAndGet();
        }

        if (profile.injectGarbagePrefix() && garbageRoll < 0.25) {
            payload = prependFakeMagicGarbage(payload);
            garbageInjected.incrementAndGet();
        }

        if (profile.padToFixedReportSize() > 0 && payload.length < profile.padToFixedReportSize()) {
            payload = Arrays.copyOf(payload, profile.padToFixedReportSize());
            paddedToReport.incrementAndGet();
        }

        final byte[] sendBytes = payload;
        if (delayMs <= 0) {
            sendQuietly(outSocket, target, sendBytes);
        } else {
            scheduler.schedule(() -> sendQuietly(outSocket, target, sendBytes), delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void sendQuietly(DatagramSocket socket, SocketAddress target, byte[] bytes) {
        if (closed) {
            return;
        }
        try {
            socket.send(new DatagramPacket(bytes, bytes.length, target));
        } catch (IOException ignored) {
        }
    }

    private static boolean isAckFrame(byte[] raw) {
        if (raw.length < ProtocolConstants.HEADER_SIZE) {
            return false;
        }
        if (raw[0] != ProtocolConstants.MAGIC_0 || raw[1] != ProtocolConstants.MAGIC_1) {
            return false;
        }
        int typeCode = raw[2] & 0x0F;
        return typeCode == FrameType.ACK.code();
    }

    private static byte[] prependFakeMagicGarbage(byte[] realFrame) {
        // 构造含噪声字节 + 伪 0xAA 0x55 魔数与损坏 Payload Len=60000 的前导垃圾
        byte[] garbage = new byte[18];
        garbage[0] = 0x11;
        garbage[1] = 0x22;
        garbage[2] = ProtocolConstants.MAGIC_0;
        garbage[3] = ProtocolConstants.MAGIC_1;
        garbage[4] = 0x11;
        ByteCodec.writeU16Le(garbage, 14, 60000);
        // 故意保留错误 Hdr CRC16，验证对端解析器立即滑动重同步
        byte[] combined = new byte[garbage.length + realFrame.length];
        System.arraycopy(garbage, 0, combined, 0, garbage.length);
        System.arraycopy(realFrame, 0, combined, garbage.length, realFrame.length);
        return combined;
    }

    @Override
    public void close() {
        closed = true;
        scheduler.shutdownNow();
        frontSocket.close();
        backSocket.close();
        frontRxThread.interrupt();
        backRxThread.interrupt();
    }
}
