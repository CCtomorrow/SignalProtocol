package com.signalprotocol.demo;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

/**
 * 自动化客户端/服务端多链路实战测试：先启动 DemoServer，再运行 DemoClientRunner 全套 7 大场景。
 */
public class ClientServerScenarioTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testServerThenClientAllFaultyLinks() throws Exception {
        Path serverRxDir = tempFolder.newFolder("server-rx").toPath();
        try (DemoServer server = DemoServer.startWithEphemeralPorts(serverRxDir)) {
            DemoClientRunner clientRunner = new DemoClientRunner(server.endpoints());
            clientRunner.runAllScenarios();
        }
    }
}
