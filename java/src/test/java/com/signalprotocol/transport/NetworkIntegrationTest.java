package com.signalprotocol.transport;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l4.FileTransferPayloads;
import com.signalprotocol.l4.FileTransferResult;
import com.signalprotocol.l4.RpcHandler;
import com.signalprotocol.l4.RpcResponse;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 本地真实 UDP (FULL_ARQ) 与 TCP (TCP_LIGHT) 端到端集成测试。
 */
public class NetworkIntegrationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testRealUdpFullArqRpcAndLargeFileTransfer() throws Exception {
        Path srcDir = tempFolder.newFolder("udp-src").toPath();
        Path dstDir = tempFolder.newFolder("udp-dst").toPath();
        Path srcFile = srcDir.resolve("udp-sample-1mb.bin");
        byte[] fileBytes = new byte[1024 * 1024 + 517];
        new Random(2026).nextBytes(fileBytes);
        Files.write(srcFile, fileBytes);
        String expectedSha = ByteCodec.toHex(FileTransferPayloads.sha256File(srcFile));

        CountDownLatch pushLatch = new CountDownLatch(1);
        AtomicReference<String> pushValue = new AtomicReference<>();
        CountDownLatch fileLatch = new CountDownLatch(1);
        AtomicReference<Path> savedPath = new AtomicReference<>();

        try (UdpTransport server = UdpTransport.bindServer(0);
             UdpTransport client = UdpTransport.connectClient("127.0.0.1", server.localPort())) {

            server.enableFileReceive(dstDir, (tid, path, bytes, sha) -> {
                savedPath.set(path);
                fileLatch.countDown();
            });
            server.registerHandler(10, (cmd, body) -> RpcHandler.Result.ok(body));
            server.registerPushListener(20, (cmd, body) -> {
                pushValue.set(new String(body, StandardCharsets.UTF_8));
                pushLatch.countDown();
            });

            int sidClient = client.awaitConnected(5, TimeUnit.SECONDS);
            int sidServer = server.awaitConnected(5, TimeUnit.SECONDS);
            Assert.assertEquals(sidClient, sidServer);

            // 1. 并发测试：1 个 4KB 长消息 RPC + 1 个小控制包 RPC + 1 个 PUSH
            byte[] bigReq = new byte[4096];
            new Random(1).nextBytes(bigReq);
            CompletableFuture<RpcResponse> rpcBig = client.request(ProtocolConstants.CH_MESSAGE, 10, bigReq, 5000);
            CompletableFuture<RpcResponse> rpcSmall = client.request(
                    ProtocolConstants.CH_CONTROL, 10, "ping-ctrl".getBytes(StandardCharsets.UTF_8), 5000);
            client.push(ProtocolConstants.CH_CONTROL, 20, "udp-push-ok".getBytes(StandardCharsets.UTF_8), true);

            Assert.assertArrayEquals(bigReq, rpcBig.get(5, TimeUnit.SECONDS).body());
            Assert.assertEquals("ping-ctrl", new String(rpcSmall.get(5, TimeUnit.SECONDS).body(), StandardCharsets.UTF_8));
            Assert.assertTrue(pushLatch.await(5, TimeUnit.SECONDS));
            Assert.assertEquals("udp-push-ok", pushValue.get());

            // 2. 1MB 文件传输（256KB 宏块）
            CompletableFuture<FileTransferResult> fileFuture = client.sendFile(srcFile, 256 * 1024);
            FileTransferResult result = fileFuture.get(15, TimeUnit.SECONDS);
            Assert.assertEquals(expectedSha, result.sha256Hex());
            Assert.assertTrue(fileLatch.await(5, TimeUnit.SECONDS));
            Assert.assertArrayEquals(fileBytes, Files.readAllBytes(savedPath.get()));
        }
    }

    @Test
    public void testRealTcpLightRpcAndLargeFileTransfer() throws Exception {
        Path srcDir = tempFolder.newFolder("tcp-src").toPath();
        Path dstDir = tempFolder.newFolder("tcp-dst").toPath();
        Path srcFile = srcDir.resolve("tcp-sample-1mb.bin");
        byte[] fileBytes = new byte[1024 * 1024 + 99];
        new Random(8888).nextBytes(fileBytes);
        Files.write(srcFile, fileBytes);
        String expectedSha = ByteCodec.toHex(FileTransferPayloads.sha256File(srcFile));

        CountDownLatch fileLatch = new CountDownLatch(1);
        AtomicReference<Path> savedPath = new AtomicReference<>();

        try (TcpTransport server = TcpTransport.startServer(0);
             TcpTransport client = TcpTransport.connectClient("127.0.0.1", server.localPort())) {

            server.enableFileReceive(dstDir, (tid, path, bytes, sha) -> {
                savedPath.set(path);
                fileLatch.countDown();
            });
            server.registerHandler(11, (cmd, body) -> {
                byte[] rev = new byte[body.length];
                for (int i = 0; i < body.length; i++) {
                    rev[i] = body[body.length - 1 - i];
                }
                return RpcHandler.Result.ok(rev);
            });

            int sidClient = client.awaitConnected(5, TimeUnit.SECONDS);
            int sidServer = server.awaitConnected(5, TimeUnit.SECONDS);
            Assert.assertEquals(sidClient, sidServer);

            byte[] req = "SignalProtocol-TCP".getBytes(StandardCharsets.UTF_8);
            RpcResponse resp = client.request(ProtocolConstants.CH_CONTROL, 11, req, 5000).get(5, TimeUnit.SECONDS);
            Assert.assertTrue(resp.isOk());
            Assert.assertEquals("PCT-locotorPlangiS", new String(resp.body(), StandardCharsets.UTF_8));

            FileTransferResult result = client.sendFile(srcFile, 256 * 1024).get(15, TimeUnit.SECONDS);
            Assert.assertEquals(expectedSha, result.sha256Hex());
            Assert.assertTrue(fileLatch.await(5, TimeUnit.SECONDS));
            Assert.assertArrayEquals(fileBytes, Files.readAllBytes(savedPath.get()));
        }
    }
}
