package com.signalprotocol.l2;

import com.signalprotocol.l1.ByteCodec;

import java.util.Objects;

/**
 * SYN / SYN_ACK 握手载荷编解码（固定 12 字节小端序）。
 */
public record HandshakePayload(
        int maxPayload,
        TransportMode transportMode,
        int maxWnd,
        int features,
        long echoTs) {

    public static final int SIZE = 12;
    public static final int FEATURE_L4_RPC = 0x01;
    public static final int FEATURE_L4_FILE = 0x02;
    public static final int DEFAULT_FEATURES = FEATURE_L4_RPC | FEATURE_L4_FILE;

    public byte[] encode() {
        byte[] out = new byte[SIZE];
        ByteCodec.writeU16Le(out, 0, maxPayload);
        ByteCodec.writeU8(out, 2, transportMode.code());
        ByteCodec.writeU8(out, 3, maxWnd);
        ByteCodec.writeU32Le(out, 4, features & 0xFFFFFFFFL);
        ByteCodec.writeU32Le(out, 8, echoTs & 0xFFFFFFFFL);
        return out;
    }

    public static HandshakePayload decode(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length != SIZE) {
            throw new IllegalArgumentException("握手载荷长度必须为 12 字节，实际: " + payload.length);
        }
        int maxPayload = ByteCodec.readU16Le(payload, 0);
        TransportMode mode = TransportMode.fromCode(ByteCodec.readU8(payload, 2));
        if (mode == null) {
            throw new IllegalArgumentException("未知传输模式: " + ByteCodec.readU8(payload, 2));
        }
        int maxWnd = ByteCodec.readU8(payload, 3);
        int features = ByteCodec.readI32Le(payload, 4);
        long echoTs = ByteCodec.readU32Le(payload, 8);
        return new HandshakePayload(maxPayload, mode, maxWnd, features, echoTs);
    }
}
