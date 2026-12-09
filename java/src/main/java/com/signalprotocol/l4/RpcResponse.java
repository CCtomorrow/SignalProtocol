package com.signalprotocol.l4;

import com.signalprotocol.l1.Frame;

import java.util.Arrays;

/**
 * RPC 调用响应结果。
 */
public record RpcResponse(int status, int cmdId, int reqId, byte[] body) {

    public RpcResponse {
        body = (body == null || body.length == 0) ? Frame.EMPTY_PAYLOAD : Arrays.copyOf(body, body.length);
    }

    public boolean isOk() {
        return status == L4Status.OK;
    }

    public byte[] bodyCopy() {
        return body.length == 0 ? Frame.EMPTY_PAYLOAD : Arrays.copyOf(body, body.length);
    }
}
