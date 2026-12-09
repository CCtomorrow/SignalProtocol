package com.signalprotocol.l4;

import com.signalprotocol.l1.Frame;

import java.util.Arrays;
import java.util.Objects;

/**
 * L4 逻辑消息模型（8 字节固定小端消息头 + 可变 Body）。
 */
public record L4Message(L4MsgType msgType, int status, int cmdId, int reqId, byte[] body) {

    public L4Message {
        Objects.requireNonNull(msgType, "msgType");
        if (status < 0 || status > 0xFF) {
            throw new IllegalArgumentException("status 越界: " + status);
        }
        if (cmdId < 0 || cmdId > 0xFFFF) {
            throw new IllegalArgumentException("cmdId 越界: " + cmdId);
        }
        body = (body == null || body.length == 0) ? Frame.EMPTY_PAYLOAD : Arrays.copyOf(body, body.length);
    }

    public byte[] bodyCopy() {
        return body.length == 0 ? Frame.EMPTY_PAYLOAD : Arrays.copyOf(body, body.length);
    }
}
