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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * L4 纯单线程 Sans-I/O 端点测试（不依赖 CompletableFuture，验证并发 RPC 配对、超时、PUSH 与断点续传）。
 */
public class RpcAndFileTransferTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class EndpointPair {
        final SignalEndpoint client;
        final SignalEndpoint server;
        final byte[] txBuf = new byte[ProtocolConstants.HEADER_SIZE
                + ProtocolConstants.ABSOLUTE_MAX_PAYLOAD
                + ProtocolConstants.TRAILER_CRC32_SIZE];
        boolean dropServerResponses;

        final Map<Integer, RpcResponse> rpcResponses = new HashMap<>();
        final List<byte[]> receivedPushes = new ArrayList<>();
        final AtomicReference<FileTransferResult> lastSendResult = new AtomicReference<>();
        final AtomicReference<Throwable> lastSendError = new AtomicReference<>();
        final AtomicReference<String> lastReceivedFileSha = new AtomicReference<>();
        final AtomicInteger receivedFilesCount = new AtomicInteger();

        EndpointPair(LinkProfile profile) {
            this.client = new SignalEndpoint(profile, ProtocolLogger.NOOP);
            this.server = new SignalEndpoint(profile, ProtocolLogger.NOOP);

            this.client.setListener(new SignalEndpoint.EndpointListener() {
                @Override
                public void onRpcResponse(int reqId, int status, int cmdId, byte[] body) {
                    rpcResponses.put(reqId, new RpcResponse(status, cmdId, reqId, body));
                }

                @Override
                public void onFileSendComplete(int transferId, FileTransferResult result, Throwable error) {
                    lastSendResult.set(result);
                    lastSendError.set(error);
                }
            });

            this.server.setListener(new SignalEndpoint.EndpointListener() {
                @Override
                public void onPush(int cmdId, byte[] body) {
                    if (cmdId == 100) {
                        receivedPushes.add(body);
                    }
                }

                @Override
                public void onFileReceiveComplete(int transferId, String fileName, long totalBytes, String sha256Hex) {
                    lastReceivedFileSha.set(sha256Hex);
                    receivedFilesCount.incrementAndGet();
                }
            });
        }

        long pump(int ticks, long startMs, long stepMs) {
            return pumpUntil(ticks, startMs, stepMs, () -> false);
        }

        long pumpUntil(int ticks, long startMs, long stepMs, BooleanSupplier stopCondition) {
            long t = startMs;
            for (int i = 0; i < ticks; i++) {
                boolean moved;
                do {
                    moved = false;
                    int n;
                    while (!stopCondition.getAsBoolean() && (n = client.pollTransmit(txBuf, t)) > 0) {
                        moved = true;
                        server.feedBytes(Arrays.copyOf(txBuf, n), t);
                    }
                    while (!stopCondition.getAsBoolean() && (n = server.pollTransmit(txBuf, t)) > 0) {
                        moved = true;
                        if (!dropServerResponses) {
                            client.feedBytes(Arrays.copyOf(txBuf, n), t);
                        }
                    }
                } while (moved && !stopCondition.getAsBoolean());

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
    public void testConcurrentRpcOutOfOrderResponsesPushAndTimeout() {
        EndpointPair pair = new EndpointPair(testProfile());

        pair.server.registerHandler(1, (cmd, body) -> {
            byte[] resp = new byte[3072];
            new Random(11).nextBytes(resp);
            resp[0] = body[0];
            return RpcHandler.Result.ok(resp);
        });
        pair.server.registerHandler(2, (cmd, body) ->
                RpcHandler.Result.ok(("pong:" + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));

        long now = 0;
        pair.client.connectWithSessionId(101, now);
        now = pair.pump(5, 10, 10);
        Assert.assertEquals(SessionState.ESTABLISHED, pair.client.engine().state());

        int req1 = pair.client.sendRequest(ProtocolConstants.CH_MESSAGE, 1, new byte[]{0x7A}, 1000, now);
        int req2 = pair.client.sendRequest(ProtocolConstants.CH_CONTROL, 2, "fast".getBytes(StandardCharsets.UTF_8), 1000, now);
        int reqUnknown = pair.client.sendRequest(ProtocolConstants.CH_CONTROL, 999, new byte[0], 1000, now);
        pair.client.push(ProtocolConstants.CH_CONTROL, 100, "telemetry-1".getBytes(StandardCharsets.UTF_8), false, now);

        now = pair.pump(30, now, 10);

        RpcResponse r1 = pair.rpcResponses.get(req1);
        RpcResponse r2 = pair.rpcResponses.get(req2);
        RpcResponse rUnknown = pair.rpcResponses.get(reqUnknown);
        Assert.assertNotNull(r1);
        Assert.assertNotNull(r2);
        Assert.assertNotNull(rUnknown);
        Assert.assertEquals(3072, r1.body().length);
        Assert.assertEquals(0x7A, r1.body()[0]);
        Assert.assertEquals("pong:fast", new String(r2.body(), StandardCharsets.UTF_8));
        Assert.assertEquals(L4Status.UNKNOWN_CMD, rUnknown.status());
        Assert.assertEquals(1, pair.receivedPushes.size());
        Assert.assertEquals("telemetry-1", new String(pair.receivedPushes.get(0), StandardCharsets.UTF_8));

        // 模拟无响应超时
        pair.dropServerResponses = true;
        int reqTimeout = pair.client.sendRequest(
                ProtocolConstants.CH_CONTROL, 2, "drop".getBytes(StandardCharsets.UTF_8), 100, now);
        pair.pump(20, now, 20);
        RpcResponse rTimeout = pair.rpcResponses.get(reqTimeout);
        Assert.assertNotNull(rTimeout);
        Assert.assertEquals(L4Status.TIMEOUT, rTimeout.status());
    }

    @Test
    public void testMacroChunkCorruptionRetryAndCrossSessionResume() throws Exception {
        Path srcDir = tempFolder.newFolder("src").toPath();
        Path dstDir = tempFolder.newFolder("dst").toPath();

        Path srcFile = srcDir.resolve("firmware-v1.bin");
        byte[] content = new byte[320 * 1024 + 123];
        new Random(42).nextBytes(content);
        Files.write(srcFile, content);
        String expectedSha = ByteCodec.toHex(FileTransferPayloads.sha256File(srcFile));

        int chunkSize = 64 * 1024;

        // ===== 第 1 阶段：第 0 块故意注入一次落盘损坏触发 RETRY；传完第 2 块后主动断开模拟掉线 =====
        EndpointPair session1 = new EndpointPair(testProfile());
        LocalFileStore store1 = new LocalFileStore(dstDir);
        store1.setCorruptOnceChunkIdx(0);
        session1.server.setFileWriteStore(store1);

        session1.client.connectWithSessionId(2001, 0);
        long now = session1.pump(5, 10, 10);

        session1.client.sendFile(LocalFileStore.openReadHandle(srcFile), chunkSize, now);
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
        Assert.assertNull("尚未传完前不应提前完成", session1.lastSendResult.get());
        session1.client.close(now);
        session1.server.close(now);

        // ===== 第 2 阶段：新建会话（新 Session ID），从断点继续传输直至 SHA-256 终验落盘 =====
        EndpointPair session2 = new EndpointPair(testProfile());
        LocalFileStore store2 = new LocalFileStore(dstDir);
        session2.server.setFileWriteStore(store2);

        session2.client.connectWithSessionId(2002, 10_000);
        now = session2.pump(5, 10_010, 10);

        session2.client.sendFile(LocalFileStore.openReadHandle(srcFile), chunkSize, now);
        now = session2.pump(400, now, 10);

        FileTransferResult res = session2.lastSendResult.get();
        Assert.assertNotNull("第 2 次续传应在有限步内完成", res);
        Assert.assertNull(session2.lastSendError.get());
        Assert.assertTrue("应从断点宏块续传而非从 0 重传", res.resumedFromChunk() >= 2);
        Assert.assertEquals(expectedSha, res.sha256Hex());
        Assert.assertEquals(expectedSha, session2.lastReceivedFileSha.get());
        Assert.assertEquals(1, session2.receivedFilesCount.get());
        Assert.assertNotNull(store2.lastSavedFile());
        Assert.assertFalse("完成后 .meta 应被清理", Files.exists(metaFile));
        Assert.assertFalse("完成后 .part 应被原子重命名清理", Files.exists(dstDir.resolve("firmware-v1.bin.part")));
        Assert.assertArrayEquals(content, Files.readAllBytes(store2.lastSavedFile()));

        // 再单独验证一次单会话内的宏块校验失败 -> CHUNK_ACK(RETRY) 计数与恢复
        Path srcFile2 = srcDir.resolve("patch.bin");
        byte[] content2 = new byte[150 * 1024];
        new Random(7).nextBytes(content2);
        Files.write(srcFile2, content2);
        String expectedSha2 = ByteCodec.toHex(FileTransferPayloads.sha256File(srcFile2));

        session2.lastSendResult.set(null);
        store2.setCorruptOnceChunkIdx(1);
        session2.client.sendFile(LocalFileStore.openReadHandle(srcFile2), chunkSize, now);
        session2.pump(300, now, 10);
        FileTransferResult res3 = session2.lastSendResult.get();
        Assert.assertNotNull(res3);
        Assert.assertEquals(1, res3.retriedChunks());
        Assert.assertEquals(expectedSha2, session2.lastReceivedFileSha.get());
        Assert.assertArrayEquals(content2, Files.readAllBytes(dstDir.resolve("patch.bin")));
    }
}
