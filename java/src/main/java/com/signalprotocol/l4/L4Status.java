package com.signalprotocol.l4;

/**
 * L4 统一状态码（位于 8 字节 L4 消息头第 1 字节）。
 */
public final class L4Status {

    private L4Status() {
    }

    public static final int OK = 0x00;
    public static final int UNKNOWN_CMD = 0x01;
    public static final int INVALID_ARG = 0x02;
    public static final int BUSY = 0x03;
    public static final int TIMEOUT = 0x04;
    public static final int INTERNAL_ERR = 0x05;
    public static final int RETRY = 0x06;
    public static final int HASH_ERR = 0x07;
    public static final int ABORT = 0x08;
}
