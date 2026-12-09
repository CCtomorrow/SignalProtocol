package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.Frame;

import java.util.Arrays;
import java.util.Objects;

/**
 * L4 8 字节固定小端序消息头编解码器。
 */
public final class L4Codec {

    public static final int HEADER_SIZE = 8;

    private L4Codec() {
    }

    public static byte[] encode(L4Message msg) {
        Objects.requireNonNull(msg, "msg");
        byte[] body = msg.body();
        byte[] out = new byte[HEADER_SIZE + body.length];
        ByteCodec.writeU8(out, 0, msg.msgType().code());
        ByteCodec.writeU8(out, 1, msg.status());
        ByteCodec.writeU16Le(out, 2, msg.cmdId());
        ByteCodec.writeU32Le(out, 4, msg.reqId() & 0xFFFFFFFFL);
        if (body.length > 0) {
            System.arraycopy(body, 0, out, HEADER_SIZE, body.length);
        }
        return out;
    }

    public static L4Message decode(byte[] raw) {
        Objects.requireNonNull(raw, "raw");
        if (raw.length < HEADER_SIZE) {
            throw new IllegalArgumentException("L4 消息长度不足 8 字节: " + raw.length);
        }
        int typeCode = ByteCodec.readU8(raw, 0);
        L4MsgType msgType = L4MsgType.fromCode(typeCode);
        if (msgType == null) {
            throw new IllegalArgumentException("未知 L4 MsgType: 0x" + Integer.toHexString(typeCode));
        }
        int status = ByteCodec.readU8(raw, 1);
        int cmdId = ByteCodec.readU16Le(raw, 2);
        int reqId = ByteCodec.readI32Le(raw, 4);
        byte[] body = (raw.length == HEADER_SIZE)
                ? Frame.EMPTY_PAYLOAD
                : Arrays.copyOfRange(raw, HEADER_SIZE, raw.length);
        return new L4Message(msgType, status, cmdId, reqId, body);
    }
}
