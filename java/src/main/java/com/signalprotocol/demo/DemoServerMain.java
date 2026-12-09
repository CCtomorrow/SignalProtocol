package com.signalprotocol.demo;

import com.signalprotocol.log.SpLogger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * 独立启动的演示服务端入口（先运行本类，再运行 {@link DemoClientMain}）。
 */
public final class DemoServerMain {

    private DemoServerMain() {
    }

    public static void main(String[] args) throws Exception {
        SpLogger logger = SpLogger.getLogger(DemoServerMain.class);
        Path receiveDir = Files.createTempDirectory("signal-demo-server-rx-");
        DemoServer server = DemoServer.startWithDefaultPorts(receiveDir);
        DemoProtocolCommands.ServerEndpoints ep = server.endpoints();

        CountDownLatch stopLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("正在关闭演示服务端...");
            try {
                server.close();
            } catch (Exception e) {
                logger.error("关闭服务端异常", e);
            } finally {
                stopLatch.countDown();
            }
        }, "demo-server-shutdown"));

        logger.info("========== SignalProtocol 演示服务端已就绪 ==========");
        logger.info("接收文件目录: " + receiveDir.toAbsolutePath());
        logger.info("  [1] UDP 直连基准          -> 127.0.0.1:" + ep.udpDirectPort());
        logger.info("  [2] UDP 15%丢包+25%乱序   -> 127.0.0.1:" + ep.udpLossyReorderPort());
        logger.info("  [3] UDP 40%定向丢ACK      -> 127.0.0.1:" + ep.udpAckLossPort());
        logger.info("  [4] 模拟串口/蓝牙误码垃圾 -> 127.0.0.1:" + ep.udpNoisyBtSerialPort());
        logger.info("  [5] 模拟USB HID 1024B补零 -> 127.0.0.1:" + ep.udpHid1024Port());
        logger.info("  [6] TCP 直连(TCP_LIGHT)   -> 127.0.0.1:" + ep.tcpDirectPort());
        logger.info("  [7] TCP 极端半包粘包代理  -> 127.0.0.1:" + ep.tcpHalfStickyPort());
        logger.info("请启动 DemoClientMain (或执行 .\\gradlew.bat runClient) 开始多链路测试...");

        stopLatch.await();
    }
}
