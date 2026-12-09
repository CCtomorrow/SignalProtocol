package com.signalprotocol.l4;

import java.nio.file.Path;

/**
 * 文件接收完成监听回调。
 */
@FunctionalInterface
public interface FileReceiveListener {

    void onFileReceived(int transferId, Path savedFile, long totalBytes, String sha256Hex);
}
