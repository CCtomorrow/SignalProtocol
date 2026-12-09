package com.signalprotocol.demo;

/**
 * 独立启动的演示客户端入口（需先启动 {@link DemoServerMain}，再运行本类）。
 */
public final class DemoClientMain {

    private DemoClientMain() {
    }

    public static void main(String[] args) throws Exception {
        DemoClientRunner runner = new DemoClientRunner(DemoProtocolCommands.ServerEndpoints.defaults());
        runner.runAllScenarios();
    }
}
