package com.signalprotocol.l4;

import java.nio.file.Path;

/**
 * 单向大文件传输完成结果。
 */
public record FileTransferResult(
        int transferId,
        Path filePath,
        long totalBytes,
        int resumedFromChunk,
        int retriedChunks,
        String sha256Hex) {
}
