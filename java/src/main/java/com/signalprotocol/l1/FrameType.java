package com.signalprotocol.l1;

/**
 * L1 帧类型枚举（占 Ver|Type 字段低 4 位）。
 */
public enum FrameType {
    DATA(0x1),
    ACK(0x2),
    PING(0x3),
    PONG(0x4),
    SYN(0x5),
    SYN_ACK(0x6),
    RST(0x7),
    FIN(0x8),
    FIN_ACK(0x9);

    private final int code;

    FrameType(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static FrameType fromCode(int code) {
        for (FrameType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        return null;
    }
}
