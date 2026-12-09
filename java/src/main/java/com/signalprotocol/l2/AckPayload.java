package com.signalprotocol.l2;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.Frame;

import java.util.Objects;

/**
 * ACK 帧载荷编解码（支持 Len = 0 / 8 / 12 三种紧凑格式）。
 */
public record AckPayload(long sackBitmap, Long echoTs) {

    public byte[] encode() {
        if (sackBitmap == 0L && echoTs == null) {
            return Frame.EMPTY_PAYLOAD;
        }
        if (echoTs == null) {
            byte[] out = new byte[8];
            ByteCodec.writeU64Le(out, 0, sackBitmap);
            return out;
        }
        byte[] out = new byte[12];
        ByteCodec.writeU64Le(out, 0, sackBitmap);
        ByteCodec.writeU32Le(out, 8, echoTs & 0xFFFFFFFFL);
        return out;
    }

    public static AckPayload decode(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        return switch (payload.length) {
            case 0 -> new AckPayload(0L, null);
            case 8 -> new AckPayload(ByteCodec.readU64Le(payload, 0), null);
            case 12 -> new AckPayload(ByteCodec.readU64Le(payload, 0), ByteCodec.readU32Le(payload, 8));
            default -> throw new IllegalArgumentException("非法的 ACK 载荷长度: " + payload.length);
        };
    }
}
