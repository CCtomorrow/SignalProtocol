package com.signalprotocol.demo;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l2.ProtocolEngine;
import com.signalprotocol.l2.TransportMode;
import com.signalprotocol.l4.FileTransferPayloads;
import com.signalprotocol.l4.FileTransferResult;
import com.signalprotocol.l4.L4Status;
import com.signalprotocol.l4.RpcResponse;
import com.signalprotocol.log.SpLogger;
import com.signalprotocol.transport.SignalTransportSession;
import com.signalprotocol.transport.TcpTransport;
import com.signalprotocol.transport.UdpTransport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 客户端 7 大实战场景联调执行器（可独立运行连接 {@link DemoServerMain}，也可嵌入自动化集成测试）。
 */
public final class DemoClientRunner {

    private final SpLogger logger = SpLogger.getLogger(DemoClientRunner.class);
    private final DemoProtocolCommands.ServerEndpoints endpoints;

    public DemoClientRunner(DemoProtocolCommands.ServerEndpoints endpoints) {
        this.endpoints = endpoints;
    }

    public void runAllScenarios() throws Exception {
        Path workDir = Files.createTempDirectory("signal-demo-client-");
        try {
            logger.info("========== 开始执行 SignalProtocol 多链路客户端实战测试 (共 7 个场景) ==========");
            long totalStart = System.currentTimeMillis();

            runScenario1UdpDirectBaseline();
            runScenario2UdpLossyReorder(workDir);
            runScenario3UdpAckLossIdempotent();
            runScenario4NoisySerialBluetoothResync();
            runScenario5UsbHid1024ZeroWindowProbe();
            runScenario6FileRetryPreemptAndResume(workDir);
            runScenario7TcpDirectAndFragmentedProxy(workDir);

            long elapsed = System.currentTimeMillis() - totalStart;
            logger.info("========== 全部 7 个客户端/服务端联调场景验证通过！总耗时: " + elapsed + " ms ==========");
        } finally {
            deleteDirQuietly(workDir);
        }
    }

    private static LinkProfile tunedUdpClientProfile() {
        return LinkProfile.udp().toBuilder()
                .initialRtoMs(50)
                .minRtoMs(30)
                .maxRtoMs(800)
                .maxRetries(16)
                .zeroWindowProbeMs(40)
                .delayedAckMs(10)
                .build();
    }

    private void resetServerDemoState(SignalTransportSession client) throws Exception {
        RpcResponse resp = client.request(
                ProtocolConstants.CH_CONTROL,
                DemoProtocolCommands.CMD_RESET_DEMO_STATE,
                new byte[0],
                5000).get(5, TimeUnit.SECONDS);
        assertTrue(resp.isOk(), "重置服务端统计状态失败");
    }

    private Map<String, String> fetchServerStats(SignalTransportSession client) throws Exception {
        RpcResponse resp = client.request(
                ProtocolConstants.CH_CONTROL,
                DemoProtocolCommands.CMD_GET_SERVER_STATS,
                new byte[0],
                5000).get(5, TimeUnit.SECONDS);
        assertTrue(resp.isOk(), "拉取服务端统计失败");
        String text = new String(resp.body(), StandardCharsets.UTF_8);
        Map<String, String> map = new HashMap<>();
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return map;
    }

    /**
     * 场景 1：UDP 直连基线 —— 握手 + 并发乱序响应 RPC（慢计算+快控制+8KB长数据）+ PUSH
     */
    private void runScenario1UdpDirectBaseline() throws Exception {
        logger.info("[场景 1/7] UDP 直连基线（并发乱序 RPC + 8KB 长消息 + PUSH）...");
        try (UdpTransport client = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpDirectPort(), tunedUdpClientProfile())) {
            int sid = client.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(client);

            byte[] slowReq = new byte[12];
            ByteCodec.writeU32Le(slowReq, 0, 70);
            System.arraycopy("slow-res".getBytes(StandardCharsets.US_ASCII), 0, slowReq, 4, 8);

            byte[] bigReq = new byte[8192];
            new Random(101).nextBytes(bigReq);

            CompletableFuture<RpcResponse> fSlow = client.request(
                    ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_SLOW_COMPUTE, slowReq, 5000);
            CompletableFuture<RpcResponse> fFast = client.request(
                    ProtocolConstants.CH_CONTROL,
                    DemoProtocolCommands.CMD_ECHO,
                    "fast-ctrl".getBytes(StandardCharsets.UTF_8),
                    5000);
            CompletableFuture<RpcResponse> fBig = client.request(
                    ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_ECHO, bigReq, 5000);
            client.push(ProtocolConstants.CH_CONTROL, DemoProtocolCommands.PUSH_TELEMETRY, new byte[]{1, 2, 3}, true);

            assertEquals("fast-ctrl", new String(fFast.get(5, TimeUnit.SECONDS).body(), StandardCharsets.UTF_8));
            assertEquals("slow-res", new String(fSlow.get(5, TimeUnit.SECONDS).body(), StandardCharsets.US_ASCII));
            assertBytesEquals(bigReq, fBig.get(5, TimeUnit.SECONDS).body(), "8KB 长消息回显不一致");

            Map<String, String> stats = fetchServerStats(client);
            assertEquals("1", stats.get("pushCount"));
            logger.info("[场景 1/7] 通过！sid=" + sid + ", pushCount=" + stats.get("pushCount"));
        }
    }

    /**
     * 场景 2：UDP 15% 丢包 + 25% 乱序代理 —— 验证 SACK 快速重传、补包与 256KB 文件无损传输
     */
    private void runScenario2UdpLossyReorder(Path workDir) throws Exception {
        logger.info("[场景 2/7] UDP 15%丢包 + 25%乱序补包（10条混合RPC + 256KB文件）...");
        Path file = createRandomFile(workDir.resolve("lossy-256k.bin"), 256 * 1024 + 333, 202);
        String expectedSha = ByteCodec.toHex(FileTransferPayloads.sha256File(file));

        try (UdpTransport client = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpLossyReorderPort(), tunedUdpClientProfile())) {
            client.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(client);

            List<CompletableFuture<RpcResponse>> futures = new ArrayList<>();
            List<byte[]> expectedBodies = new ArrayList<>();
            Random rng = new Random(203);
            for (int i = 0; i < 10; i++) {
                int len = (i % 2 == 0) ? 128 : (4096 + i * 512);
                byte[] body = new byte[len];
                rng.nextBytes(body);
                body[0] = (byte) i;
                expectedBodies.add(body);
                futures.add(client.request(ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_ECHO, body, 10_000));
            }
            for (int i = 0; i < futures.size(); i++) {
                byte[] actual = futures.get(i).get(12, TimeUnit.SECONDS).body();
                assertBytesEquals(expectedBodies.get(i), actual, "弱网 RPC #" + i + " 内容不一致");
            }

            FileTransferResult fileRes = client.sendFile(file, 64 * 1024).get(25, TimeUnit.SECONDS);
            assertEquals(expectedSha, fileRes.sha256Hex());

            ProtocolEngine eng = client.endpoint().engine();
            long retx = eng.channelState(ProtocolConstants.CH_MESSAGE).framesRetransmitted()
                    + eng.channelState(ProtocolConstants.CH_FILE).framesRetransmitted();
            long fastRetx = eng.channelState(ProtocolConstants.CH_MESSAGE).fastRetransmits()
                    + eng.channelState(ProtocolConstants.CH_FILE).fastRetransmits();
            assertTrue(retx > 0, "在 15% 丢包下客户端应实际触发过重传补包");

            Map<String, String> stats = fetchServerStats(client);
            logger.info("[场景 2/7] 通过！客户端重传=" + retx + " (含快速重传=" + fastRetx
                    + "), 代理注入=[" + stats.get("lossyProxy") + "]");
        }
    }

    /**
     * 场景 3：UDP 40% 定向丢 ACK —— 验证发送端重传与接收端幂等去重（业务绝不重复执行）
     */
    private void runScenario3UdpAckLossIdempotent() throws Exception {
        logger.info("[场景 3/7] UDP 40%定向丢ACK（验证ACK回执补发与业务幂等去重）...");
        try (UdpTransport client = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpAckLossPort(), tunedUdpClientProfile())) {
            client.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(client);

            for (int i = 1; i <= 10; i++) {
                RpcResponse resp = client.request(
                        ProtocolConstants.CH_CONTROL,
                        DemoProtocolCommands.CMD_IDEMPOTENT_INC,
                        new byte[0],
                        8000).get(8, TimeUnit.SECONDS);
                assertTrue(resp.isOk(), "幂等自增调用失败");
                int counter = ByteCodec.readI32Le(resp.body(), 0);
                assertTrue(counter == i, "业务计数器应严格等于 " + i + "，实际=" + counter + "（不能重复执行）");
            }

            Map<String, String> stats = fetchServerStats(client);
            assertEquals("10", stats.get("idempotentCount"));
            logger.info("[场景 3/7] 通过！业务计数严格=10, 服务端去重帧数=" + stats.get("duplicateFramesReceived")
                    + ", 代理注入=[" + stats.get("ackLossProxy") + "]");
        }
    }

    /**
     * 场景 4：模拟串口/经典蓝牙误码与伪 0xAA 0x55 垃圾前导（验证 L1 Hdr CRC16 防卡死重同步）
     */
    private void runScenario4NoisySerialBluetoothResync() throws Exception {
        logger.info("[场景 4/7] 模拟串口/蓝牙（≤970B载荷 + 比特误码 + 伪魔数错长垃圾重同步）...");
        LinkProfile btProfile = LinkProfile.bluetooth().toBuilder()
                .initialRtoMs(50)
                .minRtoMs(30)
                .maxRtoMs(800)
                .maxRetries(16)
                .build();
        try (UdpTransport client = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpNoisyBtSerialPort(), btProfile)) {
            client.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(client);
            assertTrue(client.endpoint().engine().negotiatedMaxPayload() <= ProtocolConstants.DEFAULT_BT_MAX_PAYLOAD,
                    "协商单帧负载应 <= 970B");

            byte[] msg = new byte[6000];
            new Random(404).nextBytes(msg);
            for (int i = 0; i < 6; i++) {
                RpcResponse resp = client.request(
                        ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_ECHO, msg, 10_000).get(10, TimeUnit.SECONDS);
                assertBytesEquals(msg, resp.body(), "串口/蓝牙噪声链路 6KB 回显不一致 #" + i);
            }

            Map<String, String> stats = fetchServerStats(client);
            long resyncDropped = Long.parseLong(stats.get("resyncBytesDropped"));
            assertTrue(resyncDropped > 0, "服务端应触发过 L1 垃圾重同步丢弃字节");
            logger.info("[场景 4/7] 通过！服务端重同步丢弃字节=" + resyncDropped
                    + ", 代理注入=[" + stats.get("noisyProxy") + "]");
        }
    }

    /**
     * 场景 5：模拟 USB HID 1024B 定长补零 + 8% 丢包 + 零窗口反压与探测恢复
     */
    private void runScenario5UsbHid1024ZeroWindowProbe() throws Exception {
        logger.info("[场景 5/7] 模拟 USB HID（1024B补零 + 8%丢包 + Rwnd=0零窗口探测恢复）...");
        LinkProfile hidProfile = LinkProfile.usbHid().toBuilder()
                .initialRtoMs(50)
                .minRtoMs(30)
                .maxRtoMs(800)
                .maxRetries(16)
                .zeroWindowProbeMs(40)
                .build();
        try (UdpTransport client = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpHid1024Port(), hidProfile)) {
            client.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(client);

            // 让服务端暂停 CH_MESSAGE 接收 250ms（通告 Rwnd=0），随后立刻发 CH_MESSAGE 6KB 请求
            byte[] pauseArg = new byte[4];
            ByteCodec.writeU32Le(pauseArg, 0, 250);
            RpcResponse pauseResp = client.request(
                    ProtocolConstants.CH_CONTROL, DemoProtocolCommands.CMD_PAUSE_RECV, pauseArg, 5000).get(5, TimeUnit.SECONDS);
            assertEquals("PAUSED", new String(pauseResp.body(), StandardCharsets.UTF_8));

            byte[] msg6k = new byte[6144];
            new Random(505).nextBytes(msg6k);
            long t0 = System.currentTimeMillis();
            RpcResponse echoResp = client.request(
                    ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_ECHO, msg6k, 10_000).get(10, TimeUnit.SECONDS);
            long waitMs = System.currentTimeMillis() - t0;

            assertBytesEquals(msg6k, echoResp.body(), "HID 零窗口恢复后 6KB 数据不一致");
            assertTrue(waitMs >= 180, "应经历过服务端 250ms 暂停反压等待，实际耗时=" + waitMs + "ms");

            Map<String, String> stats = fetchServerStats(client);
            logger.info("[场景 5/7] 通过！反压恢复耗时=" + waitMs + "ms, 代理注入=[" + stats.get("hidProxy") + "]");
        }
    }

    /**
     * 场景 6：大文件 Macro-Chunk 损坏重传 + Ch0 急停抢占 + 跨会话断点续传
     */
    private void runScenario6FileRetryPreemptAndResume(Path workDir) throws Exception {
        logger.info("[场景 6/7] UDP 大文件宏块损坏重传 + Ch0急停抢占 + 跨会话断点续传...");
        int chunkSize = 64 * 1024;

        // 6a: 384KB 文件，注入第 1 宏块损坏触发 CHUNK_ACK(RETRY)，同时并发发送 Ch0 急停控制包
        Path retryFile = createRandomFile(workDir.resolve("macro-retry-384k.bin"), 384 * 1024 + 77, 601);
        String expectedRetrySha = ByteCodec.toHex(FileTransferPayloads.sha256File(retryFile));
        try (UdpTransport client = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpDirectPort(), tunedUdpClientProfile())) {
            client.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(client);

            byte[] corruptArg = new byte[4];
            ByteCodec.writeU32Le(corruptArg, 0, 1);
            RpcResponse armResp = client.request(
                    ProtocolConstants.CH_CONTROL, DemoProtocolCommands.CMD_CORRUPT_NEXT_CHUNK, corruptArg, 5000)
                    .get(5, TimeUnit.SECONDS);
            assertEquals("ARMED", new String(armResp.body(), StandardCharsets.UTF_8));

            CompletableFuture<FileTransferResult> fileFuture = client.sendFile(retryFile, chunkSize);
            CompletableFuture<RpcResponse> eStopFuture = client.request(
                    ProtocolConstants.CH_CONTROL, DemoProtocolCommands.CMD_EMERGENCY_STOP, new byte[0], 5000);

            RpcResponse eStopResp = eStopFuture.get(5, TimeUnit.SECONDS);
            assertTrue(new String(eStopResp.body(), StandardCharsets.UTF_8).startsWith("E-STOP-ACK:"),
                    "Ch0 急停指令应立即响应");

            FileTransferResult res = fileFuture.get(20, TimeUnit.SECONDS);
            assertEquals(expectedRetrySha, res.sha256Hex());
            assertTrue(res.retriedChunks() >= 1, "应至少触发 1 次 CHUNK_ACK(RETRY) 宏块重传");
            logger.info("[场景 6a/7] 宏块校验重传 & Ch0 急停抢占通过！retriedChunks=" + res.retriedChunks());
        }

        // 6b: 2MB 文件（32 个 64KB 宏块），传到 >= 2 块后主动断开 UDP 客户端，再新开会话续传完
        Path resumeFile = createRandomFile(workDir.resolve("resume-2mb.bin"), 2 * 1024 * 1024 + 513, 602);
        String expectedResumeSha = ByteCodec.toHex(FileTransferPayloads.sha256File(resumeFile));
        LinkProfile slowLegProfile = tunedUdpClientProfile().toBuilder().maxWindow(8).build();

        try (UdpTransport leg1 = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpDirectPort(), slowLegProfile)) {
            leg1.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(leg1);

            CompletableFuture<FileTransferResult> leg1Future = leg1.sendFile(resumeFile, chunkSize);
            int committed = 0;
            for (int i = 0; i < 300; i++) {
                if (leg1Future.isDone()) {
                    break;
                }
                Map<String, String> stats = fetchServerStats(leg1);
                committed = Integer.parseInt(stats.get("committedChunkIdx"));
                if (committed >= 2) {
                    break;
                }
                Thread.sleep(10);
            }
            assertTrue(committed >= 2 && committed < 32,
                    "应在中断前已落盘 >= 2 块且尚未完成整文件，实际 committed=" + committed);
            logger.info("[场景 6b/7] 第一阶段已落盘宏块=" + committed + "/32，模拟掉线主动断开连接...");
        }

        // 新建 UDP 客户端（新 Session ID）接续传输
        try (UdpTransport leg2 = UdpTransport.connectClient(
                endpoints.host(), endpoints.udpDirectPort(), tunedUdpClientProfile())) {
            leg2.awaitConnected(5, TimeUnit.SECONDS);
            FileTransferResult resumedRes = leg2.sendFile(resumeFile, chunkSize).get(25, TimeUnit.SECONDS);
            assertTrue(resumedRes.resumedFromChunk() >= 2,
                    "新会话应从断点宏块续传，实际 resumedFromChunk=" + resumedRes.resumedFromChunk());
            assertEquals(expectedResumeSha, resumedRes.sha256Hex());
            logger.info("[场景 6b/7] 跨会话断点续传通过！resumedFromChunk=" + resumedRes.resumedFromChunk()
                    + ", sha256=" + resumedRes.sha256Hex());
        }
    }

    /**
     * 场景 7：TCP 直连（TCP_LIGHT）与 TCP 极端半包/粘包代理
     */
    private void runScenario7TcpDirectAndFragmentedProxy(Path workDir) throws Exception {
        logger.info("[场景 7/7] TCP 直连 & 极端半包粘包代理（TCP_LIGHT 零重传 + 32KB RPC + 384KB 文件）...");
        Path tcpFile = createRandomFile(workDir.resolve("tcp-384k.bin"), 384 * 1024 + 19, 701);
        String expectedSha = ByteCodec.toHex(FileTransferPayloads.sha256File(tcpFile));

        // 7a: TCP 直连
        try (TcpTransport directTcp = TcpTransport.connectClient(endpoints.host(), endpoints.tcpDirectPort())) {
            directTcp.awaitConnected(5, TimeUnit.SECONDS);
            assertTrue(directTcp.endpoint().engine().negotiatedMode() == TransportMode.TCP_LIGHT,
                    "TCP 应自动协商为 TCP_LIGHT 模式");
            byte[] req32k = new byte[32 * 1024];
            new Random(702).nextBytes(req32k);
            RpcResponse resp = directTcp.request(
                    ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_ECHO, req32k, 5000).get(5, TimeUnit.SECONDS);
            assertBytesEquals(req32k, resp.body(), "TCP 直连 32KB RPC 回显不一致");
        }

        // 7b: TCP 极端半包代理（5~29B 随机拆包转发）
        try (TcpTransport proxyTcp = TcpTransport.connectClient(endpoints.host(), endpoints.tcpHalfStickyPort())) {
            proxyTcp.awaitConnected(5, TimeUnit.SECONDS);
            resetServerDemoState(proxyTcp);

            byte[] req16k = new byte[16 * 1024];
            new Random(703).nextBytes(req16k);
            RpcResponse resp = proxyTcp.request(
                    ProtocolConstants.CH_MESSAGE, DemoProtocolCommands.CMD_ECHO, req16k, 10_000).get(10, TimeUnit.SECONDS);
            assertBytesEquals(req16k, resp.body(), "TCP 半包代理 16KB RPC 回显不一致");

            FileTransferResult res = proxyTcp.sendFile(tcpFile, 64 * 1024).get(20, TimeUnit.SECONDS);
            assertEquals(expectedSha, res.sha256Hex());
            assertTrue(proxyTcp.endpoint().engine().channelState(ProtocolConstants.CH_FILE).framesRetransmitted() == 0,
                    "TCP_LIGHT 模式不应触发 L2 超时重传");

            Map<String, String> stats = fetchServerStats(proxyTcp);
            logger.info("[场景 7/7] 通过！TCP_LIGHT 零重传, 半包代理统计=[" + stats.get("tcpProxy") + "]");
        }
    }

    private static Path createRandomFile(Path target, int size, long seed) throws IOException {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        Files.write(target, data);
        return target;
    }

    private static void deleteDirQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("预期=" + expected + ", 实际=" + actual);
        }
    }

    private static void assertBytesEquals(byte[] expected, byte[] actual, String message) {
        if (!java.util.Arrays.equals(expected, actual)) {
            throw new AssertionError(message + " (expectedLen=" + expected.length + ", actualLen=" + actual.length + ")");
        }
    }
}
