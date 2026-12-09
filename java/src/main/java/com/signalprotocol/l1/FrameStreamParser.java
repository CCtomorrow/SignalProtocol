package com.signalprotocol.l1;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * L1 字节流帧同步解析器。
 * <p>
 * 强制先校验 16 字节帧头的 {@code Hdr CRC16} 与合法字段，再收取 {@code Payload Len} 负载并校验 {@code CRC32}；
 * 任一步失败立即向右滑动重同步，绝不被损坏的 {@code Payload Len} 卡死。
 */
public final class FrameStreamParser {

    private final int maxFramePayload;
    private byte[] buffer;
    private int readPos;
    private int writePos;

    private long framesDecoded;
    private long headerCrcErrors;
    private long payloadCrcErrors;
    private long invalidHeaderErrors;
    private long resyncBytesDropped;

    public FrameStreamParser() {
        this(ProtocolConstants.ABSOLUTE_MAX_PAYLOAD);
    }

    public FrameStreamParser(int maxFramePayload) {
        if (maxFramePayload <= 0 || maxFramePayload > 0xFFFF) {
            throw new IllegalArgumentException("maxFramePayload 越界: " + maxFramePayload);
        }
        this.maxFramePayload = maxFramePayload;
        this.buffer = new byte[Math.max(4096, maxFramePayload + 64)];
    }

    public void reset() {
        readPos = 0;
        writePos = 0;
    }

    public void feed(byte[] chunk, Consumer<Frame> onFrame) {
        Objects.requireNonNull(chunk, "chunk");
        feed(chunk, 0, chunk.length, onFrame);
    }

    public void feed(byte[] chunk, int off, int len, Consumer<Frame> onFrame) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(onFrame, "onFrame");
        if (len <= 0) {
            return;
        }
        appendBytes(chunk, off, len);

        while (true) {
            if (!seekMagic()) {
                break;
            }
            if (available() < ProtocolConstants.HEADER_SIZE) {
                break;
            }

            // 1. 优先校验 16 字节固定帧头的 Hdr CRC16
            int expectedHdrCrc = CrcUtils.crc16CcittFalse(buffer, readPos, 14);
            int actualHdrCrc = ByteCodec.readU16Le(buffer, readPos + 14);
            if (expectedHdrCrc != actualHdrCrc) {
                headerCrcErrors++;
                dropBytes(1);
                continue;
            }

            // 2. 校验版本、帧类型、预留标志位与 Payload Len 上限
            int verType = ByteCodec.readU8(buffer, readPos + 2);
            int version = (verType >>> 4) & 0x0F;
            FrameType type = FrameType.fromCode(verType & 0x0F);
            int flags = ByteCodec.readU8(buffer, readPos + 3);
            int payloadLen = ByteCodec.readU16Le(buffer, readPos + 12);

            if (version != ProtocolConstants.PROTOCOL_VERSION
                    || type == null
                    || (flags & ProtocolConstants.FLAGS_RESERVED_MASK) != 0
                    || payloadLen > maxFramePayload) {
                invalidHeaderErrors++;
                dropBytes(1);
                continue;
            }

            // 3. 根据已通过校验的 Payload Len 等待整帧到达
            int frameLen = ProtocolConstants.HEADER_SIZE
                    + (payloadLen == 0 ? 0 : payloadLen + ProtocolConstants.TRAILER_CRC32_SIZE);
            if (available() < frameLen) {
                break;
            }

            byte[] payload;
            if (payloadLen == 0) {
                payload = Frame.EMPTY_PAYLOAD;
            } else {
                int payloadOff = readPos + ProtocolConstants.HEADER_SIZE;
                long expectedCrc32 = CrcUtils.crc32Ieee(buffer, payloadOff, payloadLen);
                long actualCrc32 = ByteCodec.readU32Le(buffer, payloadOff + payloadLen);
                if (expectedCrc32 != actualCrc32) {
                    payloadCrcErrors++;
                    // 跳过当前魔数 2 字节继续查找下一帧
                    dropBytes(2);
                    continue;
                }
                payload = Arrays.copyOfRange(buffer, payloadOff, payloadOff + payloadLen);
            }

            int sessionId = ByteCodec.readU16Le(buffer, readPos + 4);
            int channelId = ByteCodec.readU8(buffer, readPos + 6);
            int rwnd = ByteCodec.readU8(buffer, readPos + 7);
            int seq = ByteCodec.readI32Le(buffer, readPos + 8);

            readPos += frameLen;
            framesDecoded++;
            onFrame.accept(new Frame(version, type, flags, sessionId, channelId, rwnd, seq, payload));
        }
        compactIfNeeded();
    }

    private int available() {
        return writePos - readPos;
    }

    private boolean seekMagic() {
        while (available() >= 2) {
            if (buffer[readPos] == ProtocolConstants.MAGIC_0
                    && buffer[readPos + 1] == ProtocolConstants.MAGIC_1) {
                return true;
            }
            dropBytes(1);
        }
        // 只剩 1 字节且不是 MAGIC_0 时，也可立即丢弃
        if (available() == 1 && buffer[readPos] != ProtocolConstants.MAGIC_0) {
            dropBytes(1);
        }
        return false;
    }

    private void dropBytes(int count) {
        readPos += count;
        resyncBytesDropped += count;
    }

    private void appendBytes(byte[] src, int off, int len) {
        if (writePos + len > buffer.length) {
            compact();
            if (writePos + len > buffer.length) {
                int newCap = Math.max(buffer.length * 2, writePos + len);
                buffer = Arrays.copyOf(buffer, newCap);
            }
        }
        System.arraycopy(src, off, buffer, writePos, len);
        writePos += len;
    }

    private void compactIfNeeded() {
        if (readPos == writePos) {
            readPos = 0;
            writePos = 0;
        } else if (readPos >= buffer.length / 2) {
            compact();
        }
    }

    private void compact() {
        int remaining = available();
        if (remaining > 0 && readPos > 0) {
            System.arraycopy(buffer, readPos, buffer, 0, remaining);
        }
        readPos = 0;
        writePos = remaining;
    }

    public long framesDecoded() {
        return framesDecoded;
    }

    public long headerCrcErrors() {
        return headerCrcErrors;
    }

    public long payloadCrcErrors() {
        return payloadCrcErrors;
    }

    public long invalidHeaderErrors() {
        return invalidHeaderErrors;
    }

    public long resyncBytesDropped() {
        return resyncBytesDropped;
    }
}
