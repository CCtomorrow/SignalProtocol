package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * L4 单向 Macro-Chunk 大文件控制与数据消息载荷编解码器。
 */
public final class FileTransferPayloads {

    private FileTransferPayloads() {
    }

    public record FileOffer(int transferId, long totalSize, int chunkSize, byte[] sha256, String fileName) {
    }

    public record FileResume(int transferId, int status, int nextChunkIdx, long acceptedOffset) {
    }

    public record ChunkCheck(int transferId, int chunkIdx, int chunkLen, long chunkCrc32) {
    }

    public record ChunkAck(int transferId, int chunkIdx, int result) {
    }

    public record FileDone(int transferId, int result) {
    }

    public record FileDataSlice(int chunkIdx, int chunkOffset, byte[] data) {
    }

    public static byte[] encodeFileOffer(FileOffer offer) {
        byte[] nameBytes = offer.fileName().getBytes(StandardCharsets.UTF_8);
        if (offer.sha256().length != 32) {
            throw new IllegalArgumentException("sha256 必须为 32 字节");
        }
        byte[] out = new byte[50 + nameBytes.length];
        ByteCodec.writeU32Le(out, 0, offer.transferId() & 0xFFFFFFFFL);
        ByteCodec.writeU64Le(out, 4, offer.totalSize());
        ByteCodec.writeU32Le(out, 12, offer.chunkSize() & 0xFFFFFFFFL);
        System.arraycopy(offer.sha256(), 0, out, 16, 32);
        ByteCodec.writeU16Le(out, 48, nameBytes.length);
        System.arraycopy(nameBytes, 0, out, 50, nameBytes.length);
        return out;
    }

    public static FileOffer decodeFileOffer(byte[] body) {
        if (body.length < 50) {
            throw new IllegalArgumentException("FILE_OFFER 长度不足: " + body.length);
        }
        int transferId = ByteCodec.readI32Le(body, 0);
        long totalSize = ByteCodec.readU64Le(body, 4);
        int chunkSize = ByteCodec.readI32Le(body, 12);
        byte[] sha256 = Arrays.copyOfRange(body, 16, 48);
        int nameLen = ByteCodec.readU16Le(body, 48);
        if (body.length != 50 + nameLen) {
            throw new IllegalArgumentException("FILE_OFFER 文件名长度不匹配");
        }
        String fileName = new String(body, 50, nameLen, StandardCharsets.UTF_8);
        return new FileOffer(transferId, totalSize, chunkSize, sha256, fileName);
    }

    public static byte[] encodeFileResume(FileResume resume) {
        byte[] out = new byte[17];
        ByteCodec.writeU32Le(out, 0, resume.transferId() & 0xFFFFFFFFL);
        ByteCodec.writeU8(out, 4, resume.status());
        ByteCodec.writeU32Le(out, 5, resume.nextChunkIdx() & 0xFFFFFFFFL);
        ByteCodec.writeU64Le(out, 9, resume.acceptedOffset());
        return out;
    }

    public static FileResume decodeFileResume(byte[] body) {
        if (body.length != 17) {
            throw new IllegalArgumentException("FILE_RESUME 长度必须为 17: " + body.length);
        }
        return new FileResume(
                ByteCodec.readI32Le(body, 0),
                ByteCodec.readU8(body, 4),
                ByteCodec.readI32Le(body, 5),
                ByteCodec.readU64Le(body, 9));
    }

    public static byte[] encodeChunkCheck(ChunkCheck check) {
        byte[] out = new byte[16];
        ByteCodec.writeU32Le(out, 0, check.transferId() & 0xFFFFFFFFL);
        ByteCodec.writeU32Le(out, 4, check.chunkIdx() & 0xFFFFFFFFL);
        ByteCodec.writeU32Le(out, 8, check.chunkLen() & 0xFFFFFFFFL);
        ByteCodec.writeU32Le(out, 12, check.chunkCrc32());
        return out;
    }

    public static ChunkCheck decodeChunkCheck(byte[] body) {
        if (body.length != 16) {
            throw new IllegalArgumentException("CHUNK_CHECK 长度必须为 16: " + body.length);
        }
        return new ChunkCheck(
                ByteCodec.readI32Le(body, 0),
                ByteCodec.readI32Le(body, 4),
                ByteCodec.readI32Le(body, 8),
                ByteCodec.readU32Le(body, 12));
    }

    public static byte[] encodeChunkAck(ChunkAck ack) {
        byte[] out = new byte[9];
        ByteCodec.writeU32Le(out, 0, ack.transferId() & 0xFFFFFFFFL);
        ByteCodec.writeU32Le(out, 4, ack.chunkIdx() & 0xFFFFFFFFL);
        ByteCodec.writeU8(out, 8, ack.result());
        return out;
    }

    public static ChunkAck decodeChunkAck(byte[] body) {
        if (body.length != 9) {
            throw new IllegalArgumentException("CHUNK_ACK 长度必须为 9: " + body.length);
        }
        return new ChunkAck(
                ByteCodec.readI32Le(body, 0),
                ByteCodec.readI32Le(body, 4),
                ByteCodec.readU8(body, 8));
    }

    public static byte[] encodeTransferIdOnly(int transferId) {
        byte[] out = new byte[4];
        ByteCodec.writeU32Le(out, 0, transferId & 0xFFFFFFFFL);
        return out;
    }

    public static int decodeTransferIdOnly(byte[] body) {
        if (body.length != 4) {
            throw new IllegalArgumentException("载荷长度必须为 4: " + body.length);
        }
        return ByteCodec.readI32Le(body, 0);
    }

    public static byte[] encodeFileDone(int transferId, int result) {
        byte[] out = new byte[5];
        ByteCodec.writeU32Le(out, 0, transferId & 0xFFFFFFFFL);
        ByteCodec.writeU8(out, 4, result);
        return out;
    }

    public static FileDone decodeFileDone(byte[] body) {
        if (body.length != 5) {
            throw new IllegalArgumentException("FILE_DONE 长度必须为 5: " + body.length);
        }
        return new FileDone(ByteCodec.readI32Le(body, 0), ByteCodec.readU8(body, 4));
    }

    public static byte[] encodeFileDataSlice(int chunkIdx, int chunkOffset, byte[] data, int off, int len) {
        byte[] out = new byte[8 + len];
        ByteCodec.writeU32Le(out, 0, chunkIdx & 0xFFFFFFFFL);
        ByteCodec.writeU32Le(out, 4, chunkOffset & 0xFFFFFFFFL);
        System.arraycopy(data, off, out, 8, len);
        return out;
    }

    public static FileDataSlice decodeFileDataSlice(byte[] body) {
        if (body.length < 8) {
            throw new IllegalArgumentException("FILE_DATA 长度不足 8 字节: " + body.length);
        }
        return new FileDataSlice(
                ByteCodec.readI32Le(body, 0),
                ByteCodec.readI32Le(body, 4),
                Arrays.copyOfRange(body, 8, body.length));
    }

    /**
     * 流式计算文件 SHA-256（固定 64KB 缓冲，避免大文件占用内存）。
     */
    public static byte[] sha256File(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            try (InputStream in = Files.newInputStream(path)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
        }
    }
}
