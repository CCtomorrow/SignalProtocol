package com.signalprotocol.l1;

import java.util.Arrays;
import java.util.Objects;

/**
 * L1 帧序列化与单帧校验解码器。
 */
public final class FrameCodec {

    private FrameCodec() {
    }

    /**
     * 原地将帧编码写入调用方复用的缓冲区，避免额外内存分配。
     *
     * @return 写入的总字节数（16 或 20 + payloadLen）
     */
    public static int encodeInto(
            int version,
            FrameType type,
            int flags,
            int sessionId,
            int channelId,
            int rwnd,
            int seq,
            byte[] payload,
            int payloadOff,
            int payloadLen,
            byte[] dst,
            int dstOff) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(dst, "dst");
        if (payloadLen < 0 || payloadLen > 0xFFFF) {
            throw new IllegalArgumentException("payloadLen 越界: " + payloadLen);
        }
        int totalLen = ProtocolConstants.HEADER_SIZE
                + (payloadLen == 0 ? 0 : payloadLen + ProtocolConstants.TRAILER_CRC32_SIZE);
        if (dstOff < 0 || dstOff + totalLen > dst.length) {
            throw new IllegalArgumentException("目标缓冲区空间不足: need=" + totalLen);
        }

        dst[dstOff] = ProtocolConstants.MAGIC_0;
        dst[dstOff + 1] = ProtocolConstants.MAGIC_1;
        ByteCodec.writeU8(dst, dstOff + 2, ((version & 0x0F) << 4) | (type.code() & 0x0F));
        ByteCodec.writeU8(dst, dstOff + 3, flags);
        ByteCodec.writeU16Le(dst, dstOff + 4, sessionId);
        ByteCodec.writeU8(dst, dstOff + 6, channelId);
        ByteCodec.writeU8(dst, dstOff + 7, rwnd);
        ByteCodec.writeU32Le(dst, dstOff + 8, seq & 0xFFFFFFFFL);
        ByteCodec.writeU16Le(dst, dstOff + 12, payloadLen);

        int hdrCrc = CrcUtils.crc16CcittFalse(dst, dstOff, 14);
        ByteCodec.writeU16Le(dst, dstOff + 14, hdrCrc);

        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, dst, dstOff + ProtocolConstants.HEADER_SIZE, payloadLen);
            long payloadCrc = CrcUtils.crc32Ieee(payload, payloadOff, payloadLen);
            ByteCodec.writeU32Le(dst, dstOff + ProtocolConstants.HEADER_SIZE + payloadLen, payloadCrc);
        }
        return totalLen;
    }

    /**
     * 将 {@link Frame} 编码为完整线格式字节数组（小端序）。
     */
    public static byte[] encode(Frame frame) {
        Objects.requireNonNull(frame, "frame");
        byte[] payload = frame.unsafePayloadView();
        byte[] out = new byte[frame.encodedLength()];
        encodeInto(
                frame.version(),
                frame.type(),
                frame.flags(),
                frame.sessionId(),
                frame.channelId(),
                frame.rwnd(),
                frame.seq(),
                payload,
                0,
                payload.length,
                out,
                0);
        return out;
    }

    /**
     * 校验并解码单帧（用于单包校验或测试向量验证）。
     */
    public static Frame decodeSingle(byte[] data, int off, int length, int maxPayload) {
        Objects.requireNonNull(data, "data");
        if (length < ProtocolConstants.HEADER_SIZE) {
            throw new IllegalArgumentException("帧长度不足 16 字节: " + length);
        }
        if (data[off] != ProtocolConstants.MAGIC_0 || data[off + 1] != ProtocolConstants.MAGIC_1) {
            throw new IllegalArgumentException("魔数不匹配");
        }
        int expectedHdrCrc = CrcUtils.crc16CcittFalse(data, off, 14);
        int actualHdrCrc = ByteCodec.readU16Le(data, off + 14);
        if (expectedHdrCrc != actualHdrCrc) {
            throw new IllegalArgumentException("帧头 CRC16 校验失败");
        }

        int verType = ByteCodec.readU8(data, off + 2);
        int version = (verType >>> 4) & 0x0F;
        int typeCode = verType & 0x0F;
        if (version != ProtocolConstants.PROTOCOL_VERSION) {
            throw new IllegalArgumentException("不支持的协议版本: " + version);
        }
        FrameType type = FrameType.fromCode(typeCode);
        if (type == null) {
            throw new IllegalArgumentException("未知帧类型: " + typeCode);
        }
        int flags = ByteCodec.readU8(data, off + 3);
        if ((flags & ProtocolConstants.FLAGS_RESERVED_MASK) != 0) {
            throw new IllegalArgumentException("非法的保留标志位: 0x" + Integer.toHexString(flags));
        }
        int sessionId = ByteCodec.readU16Le(data, off + 4);
        int channelId = ByteCodec.readU8(data, off + 6);
        int rwnd = ByteCodec.readU8(data, off + 7);
        int seq = ByteCodec.readI32Le(data, off + 8);
        int payloadLen = ByteCodec.readU16Le(data, off + 12);
        if (payloadLen > maxPayload) {
            throw new IllegalArgumentException("负载超限: " + payloadLen + " > " + maxPayload);
        }

        int expectedFrameLen = ProtocolConstants.HEADER_SIZE
                + (payloadLen == 0 ? 0 : payloadLen + ProtocolConstants.TRAILER_CRC32_SIZE);
        if (length != expectedFrameLen) {
            throw new IllegalArgumentException("帧总长与 Payload Len 不匹配: " + length + " != " + expectedFrameLen);
        }

        byte[] payload;
        if (payloadLen == 0) {
            payload = Frame.EMPTY_PAYLOAD;
        } else {
            int payloadOff = off + ProtocolConstants.HEADER_SIZE;
            long expectedCrc = CrcUtils.crc32Ieee(data, payloadOff, payloadLen);
            long actualCrc = ByteCodec.readU32Le(data, payloadOff + payloadLen);
            if (expectedCrc != actualCrc) {
                throw new IllegalArgumentException("负载 CRC32 校验失败");
            }
            payload = Arrays.copyOfRange(data, payloadOff, payloadOff + payloadLen);
        }
        return new Frame(version, type, flags, sessionId, channelId, rwnd, seq, payload);
    }
}
