package com.signalprotocol.l4;

/**
 * 单向推送事件（PUSH）接收回调接口。
 */
@FunctionalInterface
public interface PushListener {

    void onPush(int cmdId, byte[] body);
}
