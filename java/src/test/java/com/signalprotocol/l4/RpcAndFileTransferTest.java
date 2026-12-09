package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.LinkProfile;
import com.signalprotocol.l2.SessionState;
import com.signalprotocol.log.ProtocolLogger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * L4 内置 RPC（并发配对、超时、PUSH）与单向 Macro-Chunk 大文件断点续传/宏块重传单元测试。
 */
public class RpcAndFileTransferTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class EndpointPair {
        final SignalEndpoint client;
        final SignalEndpoint server;
        final Deque<byte[]> c2s = new ArrayDeque<>();
        final Deque<byte[]> s2c = new ArrayDeque<>();

        EndpointPair(LinkProfile profile) {
            this.client = new SignalEndpoint(profile, ProtocolLogger.NOOP);
            this.server = new SignalEndpoint(profile, ProtocolLogger.NOOP);
            this.client.setOnEmitBytes(c2s::addLast);
            this.server.setOnEmitBytes(s2c::addLast);
        }

        long pump(int ticks, long startMs, long stepMs) {
            return pumpUntil(ticks, startMs, stepMs, () -> false);
        }

        long pumpUntil(int ticks, long startMs, long stepMs, java.util.function.BooleanSupplier stopCondition) {
            long t = startMs;
            for (int i = 0; i < ticks; i++) {
                while ((!c2s.isEmpty() || !s2c.isEmpty()) && !stopCondition.getAsBoolean()) {
                    if (!c2s.isEmpty()) {
                        server.feedBytes(c2s.pollFirst(), t);
                    }
                    if (!s2c.isEmpty() && !stopCondition.getAsBoolean()) {
                        client.feedBytes(s2c.pollFirst(), t);
                    }
                }
                if (stopCondition.getAsBoolean()) {
                    return t;
                }
                client.tick(t);
                server.tick(t);
                t += stepMs;
            }
            return t;
        }
    }

    private static LinkProfile testProfile() {
        return LinkProfile.udp().toBuilder()
                .maxPayload(512)
                .maxWindow(32)
                .initialRtoMs(30)
                .minRtoMs(20)
                .maxRtoMs(300)
                .heartbeatIntervalMs(0)
                .heartbeatTimeoutMs(0)
                .build();
    }

    @Test
    public void testConcurrentRpcOutOfOrderResponsesPushAndTimeout() throws Exception {
        EndpointPair pair = new EndpointPair(testProfile());
        List<byte[]> receivedPushes = new ArrayList<>();

        // 注册指令：cmd=1 返回 3KB 长响应；cmd=2 返回 4B 短响应
        pair.server.registerHandler(1, (cmd, body) -> {
            byte[] resp = new byte[3072];
            new Random(11).nextBytes(resp);
            resp[0] = body[0];
            return RpcHandler.Result.ok(resp);
        });
        pair.server.registerHandler(2, (cmd, body) ->
                RpcHandler.Result.ok(("pong:" + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));
        pair.server.registerPushListener(100, (cmd, body) -> receivedPushes.add(body));

        long now = 0;
        pair.client.connectWithSessionId(101, now);
        now = pair.pump(5, 10, 10);
        Assert.assertEquals(SessionState.ESTABLISHED, pair.client.engine().state());

        // 并发发起 3 个请求 + 1 个 PUSH + 1 个未知指令请求
        CompletableFuture<RpcResponse> f1 = pair.client.request(
                ProtocolConstants.CH_MESSAGE, 1, new byte[]{0x7A}, 1000, now);
        CompletableFuture<RpcResponse> f2 = pair.client.request(
                ProtocolConstants.CH_CONTROL, 2, "fast".getBytes(StandardCharsets.UTF_8), 1000, now);
        CompletableFuture<RpcResponse> fUnknown = pair.client.request(
                ProtocolConstants.CH_CONTROL, 999, new byte[0], 1000, now);
        pair.client.push(ProtocolConstants.CH_CONTROL, 100, "telemetry-1".getBytes(StandardCharsets.UTF_8), false, now);

        now = pair.pump(30, now, 10);

        Assert.assertTrue(f1.isDone());
        Assert.assertTrue(f2.isDone());
        Assert.assertTrue(fUnknown.isDone());
        Assert.assertEquals(3072, f1.get().body().length);
        Assert.assertEquals(0x7A, f1.get().body()[0]);
        Assert.assertEquals("pong:fast", new String(f2.get().body(), StandardCharsets.UTF_8));
        Assert.assertEquals(L4Status.UNKNOWN_CMD, fUnknown.get().status());
        Assert.assertEquals(1, receivedPushes.size());
        Assert.assertEquals("telemetry-1", new String(receivedPushes.get(0), StandardCharsets.UTF_8));

        // 模拟无响应超时
        pair.s2c.clear();
        pair.server.setOnEmitBytes(b -> {
        });
        CompletableFuture<RpcResponse> fTimeout = pair.client.request(
                ProtocolConstants.CH_CONTROL, 2, "drop".getBytes(StandardCharsets.UTF_8), 100, now);
        pair.pump(20, now, 20);
        Assert.assertTrue(fTimeout.isCompletedExceptionally());
        try {
            fTimeout.get();
            Assert.fail("预期应抛出 TimeoutException");
        } catch (ExecutionException e) {
            Assert.assertTrue(e.getCause() instanceof TimeoutException);
        }
    }

    @Test
    public void testMacroChunkCorruptionRetryAndCrossSessionResume() throws Exception {
        Path srcDir = tempFolder.newFolder("src").toPath();
        Path dstDir = tempFolder.newFolder("dst").toPath();

        // 构造约 320 KB 文件，使用 64 KB Macro-Chunk（共 5 块），便于快速验证块校验重传与断点续传
        Path srcFile = srcDir.resolve("firmware-v1.bin");
        byte[] content = new byte[320 * 1024 + 123];
        new Random(42).nextBytes(content);
        Files.write(srcFile, content);
        String expectedSha = ByteCodec.toHex(FileTransferPayloads.sha256File(srcFile));

        int chunkSize = 64 * 1024;

        // ===== 第 1 阶段：第 0 块故意注入一次落盘损坏触发 RETRY；传完第 2 块后主动断开模拟掉线 =====
        EndpointPair session1 = new EndpointPair(testProfile());
        session1.server.enableFileReceive(dstDir, null);
        session1.server.setCorruptReceivedChunkOnce(0);

        session1.client.connectWithSessionId(2001, 0);
        long now = session1.pump(5, 10, 10);

        CompletableFuture<FileTransferResult> f1 = session1.client.sendFile(srcFile, chunkSize, now);
        // 推进直到 .meta 记录完成 >= 2 个宏块后立即切断连接
        Path metaFile = dstDir.resolve("firmware-v1.bin.meta");
        now = session1.pumpUntil(200, now, 5, () -> {
            if (!Files.isRegularFile(metaFile)) {
                return false;
            }
            try {
                List<String> lines = Files.readAllLines(metaFile, StandardCharsets.UTF_8);
                return lines.size() >= 4 && Integer.parseInt(lines.get(3)) >= 2;
            } catch (Exception ignored) {
                return false;
            }
        });
        Assert.assertTrue("应已生成断点 .meta 文件", Files.isRegularFile(metaFile));
        int savedChunk = Integer.parseInt(Files.readAllLines(metaFile, StandardCharsets.UTF_8).get(3));
        Assert.assertTrue("断点进度应 >= 2", savedChunk >= 2);
        Assert.assertFalse("尚未传完前不应提前完成", f1.isDone());
        session1.client.close(now);
        session1.server.close(now);

        // ===== 第 2 阶段：新建会话（新 Session ID），从断点继续传输直至 SHA-256 终验落盘 =====
        EndpointPair session2 = new EndpointPair(testProfile());
        AtomicReference<Path> receivedFileRef = new AtomicReference<>();
        AtomicReference<String> receivedShaRef = new AtomicReference<>();
        AtomicInteger completedCount = new AtomicInteger();
        session2.server.enableFileReceive(dstDir, (tid, path, bytes, sha) -> {
            receivedFileRef.set(path);
            receivedShaRef.set(sha);
            completedCount.incrementAndGet();
        });

        session2.client.connectWithSessionId(2002, 10_000);
        now = session2.pump(5, 10_010, 10);

        CompletableFuture<FileTransferResult> f2 = session2.client.sendFile(srcFile, chunkSize, now);
        now = session2.pump(400, now, 10);

        Assert.assertTrue("第 2 次续传应在有限步内完成", f2.isDone());
        FileTransferResult res = f2.get();
        Assert.assertTrue("应从断点宏块续传而非从 0 重传", res.resumedFromChunk() >= 2);
        Assert.assertEquals(expectedSha, res.sha256Hex());
        Assert.assertEquals(expectedSha, receivedShaRef.get());
        Assert.assertEquals(1, completedCount.get());
        Assert.assertNotNull(receivedFileRef.get());
        Assert.assertFalse("完成后 .meta 应被清理", Files.exists(metaFile));
        Assert.assertFalse("完成后 .part 应被原子重命名清理", Files.exists(dstDir.resolve("firmware-v1.bin.part")));
        Assert.assertArrayEquals(content, Files.readAllBytes(receivedFileRef.get()));

        // 再单独验证一次单会话内的宏块校验失败 -> CHUNK_ACK(RETRY) 计数与恢复
        Path srcFile2 = srcDir.resolve("patch.bin");
        byte[] content2 = new byte[150 * 1024];
        new Random(7).nextBytes(content2);
        Files.write(srcFile2, content2);
        String expectedSha2 = ByteCodec.toHex(FileTransferPayloads.sha256File(srcFile2));

        session2.server.setCorruptReceivedChunkOnce(1);
        CompletableFuture<FileTransferResult> f3 = session2.client.sendFile(srcFile2, chunkSize, now);
        session2.pump(300, now, 10);
        Assert.assertTrue(f3.isDone());
        FileTransferResult res3 = f3.get();
        Assert.assertEquals(1, res3.retriedChunks());
        Assert.assertEquals(expectedSha2, receivedShaRef.get());
        Assert.assertArrayEquals(content2, Files.readAllBytes(dstDir.resolve("patch.bin")));
    }
}
