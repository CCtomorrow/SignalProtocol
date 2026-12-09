package com.signalprotocol.l1;

/**
 * 协议核心常量定义，严格对齐 docs/protocol-design.md 线格式规范。
 */
public final class ProtocolConstants {

    private ProtocolConstants() {
    }

    /** 帧头前导魔数第 1 字节 */
    public static final byte MAGIC_0 = (byte) 0xAA;
    /** 帧头前导魔数第 2 字节 */
    public static final byte MAGIC_1 = 0x55;

    /** 当前协议版本号（4 bit） */
    public static final int PROTOCOL_VERSION = 0x1;

    /** 固定帧头长度（字节） */
    public static final int HEADER_SIZE = 16;
    /** 负载 CRC32 尾部长度（字节，Len == 0 时省略） */
    public static final int TRAILER_CRC32_SIZE = 4;

    /** 高优先级控制/心跳/握手通道 */
    public static final int CH_CONTROL = 0;
    /** 普通 RPC 与内存级长数据通道 */
    public static final int CH_MESSAGE = 1;
    /** 单向大文件传输通道 */
    public static final int CH_FILE = 2;
    /** 默认通道数量 */
    public static final int CHANNEL_COUNT = 3;

    /** bit 0: 可靠传输标志 */
    public static final int FLAG_RELIABLE = 0x01;
    /** bit 1: 消息首分片标志 */
    public static final int FLAG_FRAG_START = 0x02;
    /** bit 2: 消息尾分片标志 */
    public static final int FLAG_FRAG_END = 0x04;
    /** bit 3: 要求接收端立即回执 ACK */
    public static final int FLAG_ACK_NOW = 0x08;
    /** bit 4..7: 预留位掩码（线格式必须为 0） */
    public static final int FLAGS_RESERVED_MASK = 0xF0;

    /** 各传输介质单帧最大有效负载预设（字节） */
    public static final int DEFAULT_HID_MAX_FRAME = 1024;
    public static final int DEFAULT_HID_MAX_PAYLOAD = 1004;
    public static final int DEFAULT_BT_MAX_FRAME = 990;
    public static final int DEFAULT_BT_MAX_PAYLOAD = 970;
    public static final int DEFAULT_UDP_MAX_FRAME = 1200;
    public static final int DEFAULT_UDP_MAX_PAYLOAD = 1180;
    public static final int DEFAULT_TCP_MAX_PAYLOAD = 4096;

    /** L1 解析器允许接收的单帧最大负载防御上限 */
    public static final int ABSOLUTE_MAX_PAYLOAD = 16384;
}
