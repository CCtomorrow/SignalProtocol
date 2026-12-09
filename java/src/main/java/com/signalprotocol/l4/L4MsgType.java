package com.signalprotocol.l4;

/**
 * L4 应用消息类型枚举（位于 8 字节 L4 消息头第 0 字节）。
 */
public enum L4MsgType {
    REQ(0x01),
    RESP(0x02),
    PUSH(0x03),
    FILE_OFFER(0x10),
    FILE_RESUME(0x11),
    CHUNK_CHECK(0x12),
    CHUNK_ACK(0x13),
    FILE_FINISH(0x14),
    FILE_DONE(0x15),
    FILE_DATA(0x16);

    private final int code;

    L4MsgType(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static L4MsgType fromCode(int code) {
        for (L4MsgType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        return null;
    }
}
