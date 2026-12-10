package com.signalprotocol.l4;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.CrcUtils;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * 基于本地标准文件系统的 {@link FileStore} 实现（.part 临时文件 + .meta 断点记录 + 原子重命名）。
 */
public final class LocalFileStore implements FileStore.FileWriteStore {

    private final Path receiveDir;

    private String safeName;
    private String expectedSha256Hex;
    private long expectedTotalSize;
    private int expectedChunkSize;
    private Path targetFile;
    private Path partFile;
    private Path metaFile;
    private RandomAccessFile partRaf;
    private int committedNextChunkIdx;
    private Path lastSavedFile;

    /** 仅用于测试：在校验指定宏块前注入一次落盘篡改，验证 CHUNK_ACK(RETRY) */
    private int corruptOnceChunkIdx = -1;

    public LocalFileStore(Path receiveDir) throws IOException {
        this.receiveDir = Objects.requireNonNull(receiveDir, "receiveDir");
        Files.createDirectories(receiveDir);
    }

    public static FileStore.FileReadHandle openReadHandle(Path sourceFile) throws IOException {
        Objects.requireNonNull(sourceFile, "sourceFile");
        if (!Files.isRegularFile(sourceFile)) {
            throw new IllegalArgumentException("文件不存在或不是普通文件: " + sourceFile);
        }
        long totalSize = Files.size(sourceFile);
        byte[] sha256 = FileTransferPayloads.sha256File(sourceFile);
        String name = sourceFile.getFileName().toString();
        RandomAccessFile raf = new RandomAccessFile(sourceFile.toFile(), "r");
        return new FileStore.FileReadHandle() {
            @Override
            public String fileName() {
                return name;
            }

            @Override
            public long totalSize() {
                return totalSize;
            }

            @Override
            public byte[] sha256() {
                return sha256;
            }

            @Override
            public void readAt(long offset, byte[] dst, int dstOff, int len) throws IOException {
                raf.seek(offset);
                raf.readFully(dst, dstOff, len);
            }

            @Override
            public void close() throws IOException {
                raf.close();
            }
        };
    }

    public void setCorruptOnceChunkIdx(int chunkIdx) {
        this.corruptOnceChunkIdx = chunkIdx;
    }

    public Path lastSavedFile() {
        return lastSavedFile;
    }

    @Override
    public int openOrResume(String fileName, byte[] sha256, long totalSize, int chunkSize) throws IOException {
        closeActive();
        String sanitized = sanitizeFileName(fileName);
        if (sanitized == null || chunkSize <= 0) {
            throw new IllegalArgumentException("非法文件名或分块大小: " + fileName);
        }
        this.safeName = sanitized;
        this.expectedSha256Hex = ByteCodec.toHex(sha256);
        this.expectedTotalSize = totalSize;
        this.expectedChunkSize = chunkSize;
        this.targetFile = receiveDir.resolve(sanitized);
        this.partFile = receiveDir.resolve(sanitized + ".part");
        this.metaFile = receiveDir.resolve(sanitized + ".meta");

        int resumeChunk = loadOrResetMeta();
        this.committedNextChunkIdx = resumeChunk;
        this.partRaf = new RandomAccessFile(partFile.toFile(), "rw");
        if (resumeChunk == 0) {
            this.partRaf.setLength(0);
        }
        return resumeChunk;
    }

    @Override
    public void writeAt(long offset, byte[] data, int off, int len) throws IOException {
        if (partRaf == null) {
            throw new IOException("当前无活跃接收文件");
        }
        partRaf.seek(offset);
        partRaf.write(data, off, len);
    }

    @Override
    public long flushAndCrc32(long offset, int len) throws IOException {
        if (partRaf == null) {
            throw new IOException("当前无活跃接收文件");
        }
        int chunkIdx = (expectedChunkSize > 0) ? (int) (offset / expectedChunkSize) : -1;
        if (corruptOnceChunkIdx >= 0 && corruptOnceChunkIdx == chunkIdx) {
            corruptOnceChunkIdx = -1;
            partRaf.seek(offset);
            int orig = partRaf.read();
            if (orig >= 0) {
                partRaf.seek(offset);
                partRaf.write(orig ^ 0xFF);
            }
        }
        partRaf.getChannel().force(false);
        if (partRaf.length() < offset + len) {
            return -1L;
        }
        byte[] buf = new byte[len];
        partRaf.seek(offset);
        partRaf.readFully(buf);
        return CrcUtils.crc32Ieee(buf, 0, len);
    }

    @Override
    public void commitChunk(int nextChunkIdx) throws IOException {
        this.committedNextChunkIdx = nextChunkIdx;
        saveMeta(nextChunkIdx);
    }

    @Override
    public boolean verifyAndFinalize(long expectedSize, byte[] expectedSha256) throws IOException {
        closePartQuietly();
        if (partFile == null || !Files.isRegularFile(partFile)) {
            return false;
        }
        long actualSize = Files.size(partFile);
        byte[] actualSha = FileTransferPayloads.sha256File(partFile);
        if (actualSize != expectedSize || !Arrays.equals(actualSha, expectedSha256)) {
            return false;
        }
        try {
            Files.move(partFile, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(partFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.deleteIfExists(metaFile);
        lastSavedFile = targetFile;
        return true;
    }

    @Override
    public int committedNextChunkIdx() {
        return committedNextChunkIdx;
    }

    @Override
    public void closeActive() {
        closePartQuietly();
    }

    @Override
    public void close() {
        closePartQuietly();
    }

    private int loadOrResetMeta() throws IOException {
        if (Files.isRegularFile(metaFile) && Files.isRegularFile(partFile)) {
            List<String> lines = Files.readAllLines(metaFile, StandardCharsets.UTF_8);
            if (lines.size() >= 4
                    && lines.get(0).equals(expectedSha256Hex)
                    && Long.parseLong(lines.get(1)) == expectedTotalSize
                    && Integer.parseInt(lines.get(2)) == expectedChunkSize) {
                int savedNextChunk = Integer.parseInt(lines.get(3));
                long expectedMinBytes = Math.min(expectedTotalSize, (long) savedNextChunk * expectedChunkSize);
                if (savedNextChunk >= 0 && Files.size(partFile) >= expectedMinBytes) {
                    return savedNextChunk;
                }
            }
        }
        saveMeta(0);
        return 0;
    }

    private void saveMeta(int nextChunkIdx) throws IOException {
        String content = expectedSha256Hex + "\n"
                + expectedTotalSize + "\n"
                + expectedChunkSize + "\n"
                + nextChunkIdx + "\n";
        Files.writeString(metaFile, content, StandardCharsets.UTF_8);
    }

    private static String sanitizeFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return null;
        }
        String normalized = rawName.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = (slash >= 0) ? normalized.substring(slash + 1) : normalized;
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        return base;
    }

    private void closePartQuietly() {
        if (partRaf != null) {
            try {
                partRaf.close();
            } catch (IOException ignored) {
            }
            partRaf = null;
        }
    }
}
