package com.signalprotocol.demo;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.FrameStreamParser;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l4.RpcHandler;
import com.signalprotocol.log.SpLogger;
import com.signalprotocol.transport.SignalTransportSession;
import com.signalprotocol.transport.TcpTransport;
import com.signalprotocol.transport.UdpTransport;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 演示与联调服务端：同时提供 UDP/TCP 直连及 5 条真实故障注入代理链路。
 */
public final class DemoServer implements Closeable {

    private final SpLogger logger = SpLogger.getLogger(DemoServer.class);
    private final UdpTransport udpBackend;
    private final TcpTransport tcpBackend;
    private final FaultyUdpProxy lossyReorderProxy;
    private final FaultyUdpProxy ackLossProxy;
    private final FaultyUdpProxy noisySerialBtProxy;
    private final FaultyUdpProxy hid1024Proxy;
    private final FaultyTcpProxy tcpHalfStickyProxy;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "demo-server-timer");
        t.setDaemon(true);
        return t;
    });

    private final AtomicInteger idempotentCounter = new AtomicInteger();
    private final AtomicInteger emergencyStopCount = new AtomicInteger();
    private final AtomicInteger pushCount = new AtomicInteger();
    private final AtomicInteger filesReceivedCount = new AtomicInteger();
    private final AtomicReference<String> lastFileSha = new AtomicReference<>("");

    public DemoServer(DemoProtocolCommands.ServerEndpoints ports, Path receiveDir) throws IOException {
        LinkProfile udpServerProfile = LinkProfile.udp().toBuilder()
                .initialRtoMs(50)
                .minRtoMs(30)
                .maxRtoMs(800)
                .maxRetries(16)
                .zeroWindowProbeMs(40)
                .delayedAckMs(10)
                .build();
        LinkProfile tcpServerProfile = LinkProfile.tcp().toBuilder()
                .maxWindow(128)
                .build();

        this.udpBackend = UdpTransport.bindServer(ports.udpDirectPort(), udpServerProfile);
        this.tcpBackend = TcpTransport.startServer(ports.tcpDirectPort(), tcpServerProfile);

        this.lossyReorderProxy = new FaultyUdpProxy(
                ports.udpLossyReorderPort(),
                udpBackend.localPort(),
                LinkFaultProfile.lossyReorderUdp());
        this.ackLossProxy = new FaultyUdpProxy(
                ports.udpAckLossPort(),
                udpBackend.localPort(),
                LinkFaultProfile.ackLossUdp());
        this.noisySerialBtProxy = new FaultyUdpProxy(
                ports.udpNoisyBtSerialPort(),
                udpBackend.localPort(),
                LinkFaultProfile.noisySerialBtUdp());
        this.hid1024Proxy = new FaultyUdpProxy(
                ports.udpHid1024Port(),
                udpBackend.localPort(),
                LinkFaultProfile.usbHid1024Udp());
        this.tcpHalfStickyProxy = new FaultyTcpProxy(
                ports.tcpHalfStickyPort(),
                tcpBackend.localPort(),
                LinkFaultProfile.fragmentedTcp());

        registerHandlers(udpBackend, receiveDir.resolve("udp"));
        registerHandlers(tcpBackend, receiveDir.resolve("tcp"));
    }

    public static DemoServer startWithDefaultPorts(Path receiveDir) throws IOException {
        return new DemoServer(DemoProtocolCommands.ServerEndpoints.defaults(), receiveDir);
    }

    public static DemoServer startWithEphemeralPorts(Path receiveDir) throws IOException {
        return new DemoServer(new DemoProtocolCommands.ServerEndpoints("127.0.0.1", 0, 0, 0, 0, 0, 0, 0), receiveDir);
    }

    public DemoProtocolCommands.ServerEndpoints endpoints() {
        return new DemoProtocolCommands.ServerEndpoints(
                "127.0.0.1",
                udpBackend.localPort(),
                tcpBackend.localPort(),
                lossyReorderProxy.listenPort(),
                ackLossProxy.listenPort(),
                noisySerialBtProxy.listenPort(),
                hid1024Proxy.listenPort(),
                tcpHalfStickyProxy.listenPort());
    }

    private void registerHandlers(SignalTransportSession session, Path dir) throws IOException {
        session.enableFileReceive(dir, (tid, path, totalBytes, sha256Hex) -> {
            filesReceivedCount.incrementAndGet();
            lastFileSha.set(sha256Hex);
            logger.info("服务端文件落盘完成: file=" + path.getFileName() + ", bytes=" + totalBytes + ", sha=" + sha256Hex);
        });

        session.registerHandler(DemoProtocolCommands.CMD_ECHO, (cmd, body) -> RpcHandler.Result.ok(body));

        session.registerHandler(DemoProtocolCommands.CMD_SLOW_COMPUTE, (cmd, body) -> {
            int delayMs = body.length >= 4 ? Math.max(0, Math.min(2000, ByteCodec.readI32Le(body, 0))) : 50;
            if (delayMs > 0) {
                Thread.sleep(delayMs);
            }
            byte[] payload = body.length > 4 ? Arrays.copyOfRange(body, 4, body.length) : new byte[0];
            return RpcHandler.Result.ok(payload);
        });

        session.registerHandler(DemoProtocolCommands.CMD_IDEMPOTENT_INC, (cmd, body) -> {
            int value = idempotentCounter.incrementAndGet();
            byte[] resp = new byte[4];
            ByteCodec.writeU32Le(resp, 0, value & 0xFFFFFFFFL);
            return RpcHandler.Result.ok(resp);
        });

        session.registerHandler(DemoProtocolCommands.CMD_EMERGENCY_STOP, (cmd, body) -> {
            int count = emergencyStopCount.incrementAndGet();
            logger.info("收到 Ch0 紧急控制指令 E-STOP #" + count);
            return RpcHandler.Result.ok(("E-STOP-ACK:" + count).getBytes(StandardCharsets.UTF_8));
        });

        session.registerHandler(DemoProtocolCommands.CMD_PAUSE_RECV, (cmd, body) -> {
            int pauseMs = body.length >= 4 ? Math.max(50, Math.min(2000, ByteCodec.readI32Le(body, 0))) : 250;
            var ch = session.endpoint().engine().channelState(ProtocolConstants.CH_MESSAGE);
            ch.setReceivePaused(true);
            timer.schedule(() -> {
                ch.setReceivePaused(false);
                logger.info("服务端 CH_MESSAGE 已自动恢复接收 (Rwnd > 0)");
            }, pauseMs, TimeUnit.MILLISECONDS);
            return RpcHandler.Result.ok("PAUSED".getBytes(StandardCharsets.UTF_8));
        });

        session.registerHandler(DemoProtocolCommands.CMD_CORRUPT_NEXT_CHUNK, (cmd, body) -> {
            int chunkIdx = body.length >= 4 ? ByteCodec.readI32Le(body, 0) : 0;
            session.setCorruptReceivedChunkOnce(chunkIdx);
            return RpcHandler.Result.ok("ARMED".getBytes(StandardCharsets.UTF_8));
        });

        session.registerHandler(DemoProtocolCommands.CMD_GET_SERVER_STATS, (cmd, body) -> {
            String stats = buildStatsReport(session);
            return RpcHandler.Result.ok(stats.getBytes(StandardCharsets.UTF_8));
        });

        session.registerHandler(DemoProtocolCommands.CMD_RESET_DEMO_STATE, (cmd, body) -> {
            idempotentCounter.set(0);
            emergencyStopCount.set(0);
            pushCount.set(0);
            filesReceivedCount.set(0);
            lastFileSha.set("");
            lossyReorderProxy.resetStats();
            ackLossProxy.resetStats();
            noisySerialBtProxy.resetStats();
            hid1024Proxy.resetStats();
            tcpHalfStickyProxy.resetStats();
            return RpcHandler.Result.ok("RESET_OK".getBytes(StandardCharsets.UTF_8));
        });

        session.registerPushListener(DemoProtocolCommands.PUSH_TELEMETRY, (cmd, body) -> {
            pushCount.incrementAndGet();
        });
    }

    private String buildStatsReport(SignalTransportSession currentSession) {
        FrameStreamParser parser = currentSession.endpoint().engine().parser();
        long dupFrames = 0;
        for (int ch = 0; ch < ProtocolConstants.CHANNEL_COUNT; ch++) {
            dupFrames += currentSession.endpoint().engine().channelState(ch).duplicateFramesReceived();
        }
        return "idempotentCount=" + idempotentCounter.get() + "\n"
                + "emergencyStopCount=" + emergencyStopCount.get() + "\n"
                + "pushCount=" + pushCount.get() + "\n"
                + "committedChunkIdx=" + currentSession.endpoint().committedFileChunkIdx() + "\n"
                + "filesReceivedCount=" + filesReceivedCount.get() + "\n"
                + "lastFileSha=" + lastFileSha.get() + "\n"
                + "headerCrcErrors=" + parser.headerCrcErrors() + "\n"
                + "payloadCrcErrors=" + parser.payloadCrcErrors() + "\n"
                + "resyncBytesDropped=" + parser.resyncBytesDropped() + "\n"
                + "duplicateFramesReceived=" + dupFrames + "\n"
                + "lossyProxy=" + lossyReorderProxy.statsSummary() + "\n"
                + "ackLossProxy=" + ackLossProxy.statsSummary() + "\n"
                + "noisyProxy=" + noisySerialBtProxy.statsSummary() + "\n"
                + "hidProxy=" + hid1024Proxy.statsSummary() + "\n"
                + "tcpProxy=" + tcpHalfStickyProxy.statsSummary() + "\n";
    }

    @Override
    public void close() throws IOException {
        timer.shutdownNow();
        lossyReorderProxy.close();
        ackLossProxy.close();
        noisySerialBtProxy.close();
        hid1024Proxy.close();
        tcpHalfStickyProxy.close();
        udpBackend.close();
        tcpBackend.close();
    }
}
