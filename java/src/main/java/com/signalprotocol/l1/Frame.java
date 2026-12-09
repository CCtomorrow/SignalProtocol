package com.signalprotocol.l1;

import java.util.Arrays;
import java.util.Objects;

/**
 * L1 协议帧不可变数据结构。
 */
public final class Frame {

    public static final byte[] EMPTY_PAYLOAD = new byte[0];

    private final int version;
    private final FrameType type;
    private final int flags;
    private final int sessionId;
    private final int channelId;
    private final int rwnd;
    private final int seq;
    private final byte[] payload;

    public Frame(
            int version,
            FrameType type,
            int flags,
            int sessionId,
            int channelId,
            int rwnd,
            int seq,
            byte[] payload) {
        if (version < 0 || version > 0xF) {
            throw new IllegalArgumentException("version 越界: " + version);
        }
        this.type = Objects.requireNonNull(type, "type");
        if ((flags & ProtocolConstants.FLAGS_RESERVED_MASK) != 0) {
            throw new IllegalArgumentException("flags 预留位必须为 0: 0x" + Integer.toHexString(flags));
        }
        if (sessionId < 0 || sessionId > 0xFFFF) {
            throw new IllegalArgumentException("sessionId 越界: " + sessionId);
        }
        if (channelId < 0 || channelId > 0xFF) {
            throw new IllegalArgumentException("channelId 越界: " + channelId);
        }
        if (rwnd < 0 || rwnd > 0xFF) {
            throw new IllegalArgumentException("rwnd 越界: " + rwnd);
        }
        byte[] safePayload = (payload == null || payload.length == 0) ? EMPTY_PAYLOAD : Arrays.copyOf(payload, payload.length);
        if (safePayload.length > 0xFFFF) {
            throw new IllegalArgumentException("payload 超过 uint16 上限: " + safePayload.length);
        }
        this.version = version;
        this.flags = flags & 0xFF;
        this.sessionId = sessionId;
        this.channelId = channelId;
        this.rwnd = rwnd;
        this.seq = seq;
        this.payload = safePayload;
    }

    public static Frame of(FrameType type, int flags, int sessionId, int channelId, int rwnd, int seq, byte[] payload) {
        return new Frame(ProtocolConstants.PROTOCOL_VERSION, type, flags, sessionId, channelId, rwnd, seq, payload);
    }

    public int version() {
        return version;
    }

    public FrameType type() {
        return type;
    }

    public int flags() {
        return flags;
    }

    public int sessionId() {
        return sessionId;
    }

    public int channelId() {
        return channelId;
    }

    public int rwnd() {
        return rwnd;
    }

    public int seq() {
        return seq;
    }

    /**
     * 返回负载副本，避免外部修改破坏不可变性。
     */
    public byte[] payload() {
        return payload.length == 0 ? EMPTY_PAYLOAD : Arrays.copyOf(payload, payload.length);
    }

    public int payloadLength() {
        return payload.length;
    }

    /**
     * 仅供内部只读路径使用，避免额外拷贝。
     */
    public byte[] unsafePayloadView() {
        return payload;
    }

    public boolean isReliable() {
        return (flags & ProtocolConstants.FLAG_RELIABLE) != 0;
    }

    public boolean isFragStart() {
        return (flags & ProtocolConstants.FLAG_FRAG_START) != 0;
    }

    public boolean isFragEnd() {
        return (flags & ProtocolConstants.FLAG_FRAG_END) != 0;
    }

    public boolean isAckNow() {
        return (flags & ProtocolConstants.FLAG_ACK_NOW) != 0;
    }

    public int encodedLength() {
        return ProtocolConstants.HEADER_SIZE
                + (payload.length == 0 ? 0 : payload.length + ProtocolConstants.TRAILER_CRC32_SIZE);
    }
}
