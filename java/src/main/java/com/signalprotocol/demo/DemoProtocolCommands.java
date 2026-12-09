package com.signalprotocol.demo;

/**
 * 客户端/服务端联调演示的默认端口与 RPC 指令字约定。
 */
public final class DemoProtocolCommands {

    private DemoProtocolCommands() {
    }

    /** 直连基准端口 */
    public static final int DEFAULT_UDP_DIRECT_PORT = 19001;
    public static final int DEFAULT_TCP_DIRECT_PORT = 19002;

    /** 故障注入代理端口 */
    public static final int DEFAULT_UDP_LOSSY_REORDER_PORT = 19101;
    public static final int DEFAULT_UDP_ACK_LOSS_PORT = 19102;
    public static final int DEFAULT_UDP_NOISY_BT_SERIAL_PORT = 19103;
    public static final int DEFAULT_UDP_HID_1024_PORT = 19104;
    public static final int DEFAULT_TCP_HALF_STICKY_PORT = 19105;

    /** 演示 RPC 指令字 */
    public static final int CMD_ECHO = 0x0001;
    public static final int CMD_SLOW_COMPUTE = 0x0002;
    public static final int CMD_IDEMPOTENT_INC = 0x0003;
    public static final int CMD_EMERGENCY_STOP = 0x0004;
    public static final int CMD_PAUSE_RECV = 0x0005;
    public static final int CMD_CORRUPT_NEXT_CHUNK = 0x0006;
    public static final int CMD_GET_SERVER_STATS = 0x0007;
    public static final int CMD_RESET_DEMO_STATE = 0x0008;

    /** 演示 PUSH 事件号 */
    public static final int PUSH_TELEMETRY = 0x0101;

    /**
     * 服务端对外暴露的 7 个连接端点配置。
     */
    public record ServerEndpoints(
            String host,
            int udpDirectPort,
            int tcpDirectPort,
            int udpLossyReorderPort,
            int udpAckLossPort,
            int udpNoisyBtSerialPort,
            int udpHid1024Port,
            int tcpHalfStickyPort) {

        public static ServerEndpoints defaults() {
            return new ServerEndpoints(
                    "127.0.0.1",
                    DEFAULT_UDP_DIRECT_PORT,
                    DEFAULT_TCP_DIRECT_PORT,
                    DEFAULT_UDP_LOSSY_REORDER_PORT,
                    DEFAULT_UDP_ACK_LOSS_PORT,
                    DEFAULT_UDP_NOISY_BT_SERIAL_PORT,
                    DEFAULT_UDP_HID_1024_PORT,
                    DEFAULT_TCP_HALF_STICKY_PORT);
        }
    }
}
