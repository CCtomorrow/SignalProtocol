package com.signalprotocol.l2;

/**
 * L2 可靠传输模式。
 */
public enum TransportMode {
    /** 完整 ARQ（滑动窗口 + 累积 ACK + 64-bit SACK + 动态 RTO），用于串口/HID/蓝牙/UDP */
    FULL_ARQ(0),
    /** TCP 轻量模式（关闭 L2 单帧重传，依赖 TCP 有序流，保留帧校验/多通道/心跳） */
    TCP_LIGHT(1);

    private final int code;

    TransportMode(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static TransportMode fromCode(int code) {
        for (TransportMode mode : values()) {
            if (mode.code == code) {
                return mode;
            }
        }
        return null;
    }
}
