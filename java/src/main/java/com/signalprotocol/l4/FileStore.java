package com.signalprotocol.l4;

import java.io.Closeable;
import java.io.IOException;

/**
 * L4 文件存储抽象接口。
 * <p>
 * 将大文件状态机与底层存储介质解耦，便于移植到 C/C++ 嵌入式 Flash 或自定义存储后端。
 */
public final class FileStore {

    private FileStore() {
    }

    /**
     * 只读文件句柄（供发送端流式分块读取）。
     */
    public interface FileReadHandle extends Closeable {
        String fileName();

        long totalSize();

        byte[] sha256();

        void readAt(long offset, byte[] dst, int dstOff, int len) throws IOException;
    }

    /**
     * 可写断点文件存储（供接收端写临时分片、校验 CRC32、持久化断点与终验提交）。
     */
    public interface FileWriteStore extends Closeable {
        /**
         * 打开或恢复断点传输，返回已落盘确认的下一宏块索引。
         */
        int openOrResume(String fileName, byte[] sha256, long totalSize, int chunkSize) throws IOException;

        void writeAt(long offset, byte[] data, int off, int len) throws IOException;

        long flushAndCrc32(long offset, int len) throws IOException;

        void commitChunk(int nextChunkIdx) throws IOException;

        boolean verifyAndFinalize(long expectedSize, byte[] expectedSha256) throws IOException;

        int committedNextChunkIdx();

        void closeActive();
    }
}
