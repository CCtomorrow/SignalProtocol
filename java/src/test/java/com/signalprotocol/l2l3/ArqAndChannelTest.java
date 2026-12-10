package com.signalprotocol.l2l3;

import com.signalprotocol.l1.Frame;
import com.signalprotocol.l1.FrameCodec;
import com.signalprotocol.l1.FrameStreamParser;
import com.signalprotocol.l1.FrameType;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l2.ProtocolEngine;
import com.signalprotocol.l2.SessionState;
import com.signalprotocol.l2.TransportMode;
import com.signalprotocol.log.ProtocolLogger;
import org.junit.Assert;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * L2/L3 可靠传输、SACK 补包、流控、通道优先级与会话隔离单元测试（拉式 pollTransmit 驱动）。
 */
public class ArqAndChannelTest {

    /**
     * 确定性故障注入内存回环链路（支持丢包、定向丢 ACK、乱序、半包切片）。
     */
    private static final class FaultLink {
        private final ProtocolEngine a;
        private final ProtocolEngine b;
        private final Random random;
        private final byte[] txBuf = new byte[ProtocolConstants.HEADER_SIZE
                + ProtocolConstants.ABSOLUTE_MAX_PAYLOAD
                + ProtocolConstants.TRAILER_CRC32_SIZE];
        private final List<byte[]> aToBQueue = new ArrayList<>();
        private final List<byte[]> bToAQueue = new ArrayList<>();
        private final List<Frame> observedAtoB = new ArrayList<>();
        private final List<Frame> observedBtoA = new ArrayList<>();
        private final FrameStreamParser obsParserA = new FrameStreamParser();
        private final FrameStreamParser obsParserB = new FrameStreamParser();

        double dropRateAtoB = 0.0;
        double dropRateBtoA = 0.0;
        boolean reorderAtoB = false;
        boolean splitHalfPackets = false;
        Predicate<Frame> dropFilterAtoB = f -> false;
        Predicate<Frame> dropFilterBtoA = f -> false;

        FaultLink(ProtocolEngine a, ProtocolEngine b, long seed) {
            this.a = a;
            this.b = b;
            this.random = new Random(seed);
        }

        void drainOutgoing(long nowMs) {
            int n;
            while ((n = a.pollTransmit(txBuf, nowMs)) > 0) {
                byte[] pkt = Arrays.copyOf(txBuf, n);
                obsParserA.feed(pkt, observedAtoB::add);
                Frame decoded = FrameCodec.decodeSingle(pkt, 0, pkt.length, ProtocolConstants.ABSOLUTE_MAX_PAYLOAD);
                if (!dropFilterAtoB.test(decoded) && random.nextDouble() >= dropRateAtoB) {
                    aToBQueue.add(pkt);
                }
            }
            while ((n = b.pollTransmit(txBuf, nowMs)) > 0) {
                byte[] pkt = Arrays.copyOf(txBuf, n);
                obsParserB.feed(pkt, observedBtoA::add);
                Frame decoded = FrameCodec.decodeSingle(pkt, 0, pkt.length, ProtocolConstants.ABSOLUTE_MAX_PAYLOAD);
                if (!dropFilterBtoA.test(decoded) && random.nextDouble() >= dropRateBtoA) {
                    bToAQueue.add(pkt);
                }
            }
        }

        void step(long nowMs) {
            drainOutgoing(nowMs);

            if (reorderAtoB && aToBQueue.size() > 2) {
                Collections.shuffle(aToBQueue, random);
            }
            List<byte[]> toB = new ArrayList<>(aToBQueue);
            aToBQueue.clear();
            for (byte[] pkt : toB) {
                feedChunked(b, pkt, nowMs);
            }

            List<byte[]> toA = new ArrayList<>(bToAQueue);
            bToAQueue.clear();
            for (byte[] pkt : toA) {
                feedChunked(a, pkt, nowMs);
            }

            a.tick(nowMs);
            b.tick(nowMs);
            drainOutgoing(nowMs);
        }

        private void feedChunked(ProtocolEngine target, byte[] pkt, long nowMs) {
            if (!splitHalfPackets || pkt.length < 4) {
                target.feedBytes(pkt, nowMs);
                return;
            }
            int cut = 1 + random.nextInt(pkt.length - 1);
            target.feedBytes(pkt, 0, cut, nowMs);
            target.feedBytes(pkt, cut, pkt.length - cut, nowMs);
        }

        void runTicks(int count, long stepMs, long startNowMs) {
            long t = startNowMs;
            for (int i = 0; i < count; i++) {
                step(t);
                t += stepMs;
            }
        }
    }

    private static LinkProfile fastUdpProfile() {
        return LinkProfile.udp().toBuilder()
                .maxPayload(256)
                .maxWindow(32)
                .initialRtoMs(30)
                .minRtoMs(20)
                .maxRtoMs(300)
                .maxRetries(15)
                .zeroWindowProbeMs(30)
                .heartbeatIntervalMs(0)
                .heartbeatTimeoutMs(0)
                .build();
    }

    @Test
    public void testLossyReorderAndLongMessageReassembly() {
        LinkProfile profile = fastUdpProfile();
        ProtocolEngine client = new ProtocolEngine(profile, ProtocolLogger.NOOP);
        ProtocolEngine server = new ProtocolEngine(profile, ProtocolLogger.NOOP);

        List<byte[]> serverReceived = new ArrayList<>();
        server.setOnMessage((ch, msg, now) -> {
            if (ch == ProtocolConstants.CH_MESSAGE) {
                serverReceived.add(msg);
            }
        });

        FaultLink link = new FaultLink(client, server, 20261209L);
        client.connectWithSessionId(1001, 0);
        link.runTicks(5, 10, 10);
        Assert.assertEquals(SessionState.ESTABLISHED, client.state());
        Assert.assertEquals(SessionState.ESTABLISHED, server.state());

        // 开启 15% 双向丢包 + 乱序 + 半包切分
        link.dropRateAtoB = 0.15;
        link.dropRateBtoA = 0.15;
        link.reorderAtoB = true;
        link.splitHalfPackets = true;

        List<byte[]> expected = new ArrayList<>();
        Random payloadRng = new Random(99);
        for (int i = 0; i < 8; i++) {
            int size = (i % 2 == 0) ? 120 : (3072 + i * 500);
            byte[] msg = new byte[size];
            payloadRng.nextBytes(msg);
            msg[0] = (byte) i;
            expected.add(msg);
            client.sendMessage(ProtocolConstants.CH_MESSAGE, msg, true, 100);
        }

        link.runTicks(250, 15, 115);

        Assert.assertEquals(expected.size(), serverReceived.size());
        for (int i = 0; i < expected.size(); i++) {
            Assert.assertArrayEquals("消息 " + i + " 内容不一致", expected.get(i), serverReceived.get(i));
        }
        Assert.assertTrue("应触发过重传补包", client.channelState(ProtocolConstants.CH_MESSAGE).framesRetransmitted() > 0);
    }

    @Test
    public void testAckLossIdempotentDeduplication() {
        LinkProfile profile = fastUdpProfile();
        ProtocolEngine client = new ProtocolEngine(profile, ProtocolLogger.NOOP);
        ProtocolEngine server = new ProtocolEngine(profile, ProtocolLogger.NOOP);

        AtomicInteger deliveredCount = new AtomicInteger();
        List<byte[]> delivered = new ArrayList<>();
        server.setOnMessage((ch, msg, now) -> {
            deliveredCount.incrementAndGet();
            delivered.add(msg);
        });

        FaultLink link = new FaultLink(client, server, 7);
        client.connectWithSessionId(2002, 0);
        link.runTicks(5, 10, 10);

        // 先丢掉前 2 个 ACK，制造发送端 RTO 超时重传
        AtomicInteger droppedAck = new AtomicInteger();
        link.dropFilterBtoA = f -> f.type() == FrameType.ACK && droppedAck.getAndIncrement() < 2;

        byte[] cmd = "unlock-door".getBytes(StandardCharsets.UTF_8);
        client.sendMessage(ProtocolConstants.CH_CONTROL, cmd, true, 100);
        link.runTicks(30, 15, 115);

        Assert.assertEquals("重复帧绝不能重复提交上层", 1, deliveredCount.get());
        Assert.assertArrayEquals(cmd, delivered.get(0));
        Assert.assertTrue("服务端应识别出重复帧并重发 ACK", server.channelState(ProtocolConstants.CH_CONTROL).duplicateFramesReceived() >= 1);
        Assert.assertEquals(0, client.channelState(ProtocolConstants.CH_CONTROL).inFlightCount());
    }

    @Test
    public void testZeroWindowFlowControlAndProbeRecovery() {
        LinkProfile profile = fastUdpProfile().toBuilder().maxWindow(4).zeroWindowProbeMs(25).build();
        ProtocolEngine client = new ProtocolEngine(profile, ProtocolLogger.NOOP);
        ProtocolEngine server = new ProtocolEngine(profile, ProtocolLogger.NOOP);

        List<byte[]> received = new ArrayList<>();
        server.setOnMessage((ch, msg, now) -> received.add(msg));

        FaultLink link = new FaultLink(client, server, 13);
        client.connectWithSessionId(3003, 0);
        link.runTicks(5, 10, 10);

        // 服务端开启接收暂停，通告 Rwnd = 0
        server.channelState(ProtocolConstants.CH_MESSAGE).setReceivePaused(true);

        byte[] first = "m1".getBytes(StandardCharsets.UTF_8);
        byte[] second = "m2".getBytes(StandardCharsets.UTF_8);
        client.sendMessage(ProtocolConstants.CH_MESSAGE, first, true, 100);
        link.runTicks(6, 15, 115);

        Assert.assertEquals(0, received.size());
        Assert.assertEquals(0, client.channelState(ProtocolConstants.CH_MESSAGE).peerRwnd());

        // 再发第二条应被窗口阻塞在队列中，且期间触发零窗口探测 PING
        client.sendMessage(ProtocolConstants.CH_MESSAGE, second, true, 220);
        link.runTicks(6, 20, 240);
        Assert.assertEquals(0, received.size());
        Assert.assertTrue(link.observedAtoB.stream().anyMatch(f -> f.type() == FrameType.PING));

        // 解除暂停，零窗口探测应拉回 Rwnd 并顺利收齐两条消息
        server.channelState(ProtocolConstants.CH_MESSAGE).setReceivePaused(false);
        link.runTicks(20, 20, 380);
        Assert.assertEquals(2, received.size());
        Assert.assertArrayEquals(first, received.get(0));
        Assert.assertArrayEquals(second, received.get(1));
    }

    @Test
    public void testControlChannelPreemptsFileStream() {
        LinkProfile profile = fastUdpProfile().toBuilder().maxPayload(200).maxWindow(64).build();
        ProtocolEngine client = new ProtocolEngine(profile, ProtocolLogger.NOOP);
        ProtocolEngine server = new ProtocolEngine(profile, ProtocolLogger.NOOP);

        FaultLink link = new FaultLink(client, server, 55);
        client.connectWithSessionId(4004, 0);
        link.runTicks(5, 10, 10);
        link.observedAtoB.clear();

        server.channelState(ProtocolConstants.CH_FILE).setReceivePaused(true);
        client.channelState(ProtocolConstants.CH_FILE).updatePeerRwnd(0);
        client.sendMessage(ProtocolConstants.CH_FILE, new byte[2000], true, 100);
        Assert.assertTrue(client.channelState(ProtocolConstants.CH_FILE).queuedCount() > 5);

        // 恢复 Ch2 窗口之前，同时放行并投递 Ch0 控制消息，拉取时 Ch0 必须抢占 Ch2
        server.channelState(ProtocolConstants.CH_FILE).setReceivePaused(false);
        client.channelState(ProtocolConstants.CH_FILE).updatePeerRwnd(32);
        client.sendMessage(ProtocolConstants.CH_CONTROL, "E-STOP".getBytes(StandardCharsets.UTF_8), true, 105);
        link.drainOutgoing(105);

        Frame firstData = link.observedAtoB.stream()
                .filter(f -> f.type() == FrameType.DATA)
                .findFirst()
                .orElseThrow();
        Assert.assertEquals(ProtocolConstants.CH_CONTROL, firstData.channelId());
    }

    @Test
    public void testSessionIdIsolationAndTcpLightMode() {
        // 1. Session ID 失配触发 RST，重启后新 Session ID 可平滑恢复
        LinkProfile udpProfile = fastUdpProfile();
        ProtocolEngine client = new ProtocolEngine(udpProfile, ProtocolLogger.NOOP);
        ProtocolEngine server = new ProtocolEngine(udpProfile, ProtocolLogger.NOOP);
        FaultLink link = new FaultLink(client, server, 77);
        client.connectWithSessionId(5001, 0);
        link.runTicks(5, 10, 10);

        Frame stale = Frame.of(FrameType.DATA, ProtocolConstants.FLAG_RELIABLE, 9999, 1, 16, 0, new byte[]{1, 2});
        link.observedBtoA.clear();
        server.feedBytes(FrameCodec.encode(stale), 100);
        link.drainOutgoing(100);
        Assert.assertTrue(link.observedBtoA.stream().anyMatch(f -> f.type() == FrameType.RST));

        // 2. TCP_LIGHT 模式测试：无 L2 ACK、无重传
        LinkProfile tcpProfile = LinkProfile.tcp();
        ProtocolEngine tcpClient = new ProtocolEngine(tcpProfile, ProtocolLogger.NOOP);
        ProtocolEngine tcpServer = new ProtocolEngine(tcpProfile, ProtocolLogger.NOOP);
        List<byte[]> tcpReceived = new ArrayList<>();
        tcpServer.setOnMessage((ch, msg, now) -> tcpReceived.add(msg));

        FaultLink tcpLink = new FaultLink(tcpClient, tcpServer, 88);
        tcpClient.connectWithSessionId(6001, 0);
        tcpLink.runTicks(5, 10, 10);
        Assert.assertEquals(TransportMode.TCP_LIGHT, tcpClient.negotiatedMode());

        tcpLink.observedAtoB.clear();
        tcpLink.observedBtoA.clear();
        byte[] big = new byte[10_000];
        new Random(3).nextBytes(big);
        tcpClient.sendMessage(ProtocolConstants.CH_MESSAGE, big, true, 100);
        tcpLink.runTicks(5, 10, 110);

        Assert.assertEquals(1, tcpReceived.size());
        Assert.assertArrayEquals(big, tcpReceived.get(0));
        Assert.assertEquals(0, tcpClient.channelState(ProtocolConstants.CH_MESSAGE).framesRetransmitted());
        Assert.assertFalse("TCP_LIGHT 模式不应发送 L2 ACK",
                tcpLink.observedBtoA.stream().anyMatch(f -> f.type() == FrameType.ACK));
    }
}
