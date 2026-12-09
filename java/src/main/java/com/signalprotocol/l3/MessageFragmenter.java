package com.signalprotocol.l3;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.ProtocolConstants;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * L3 长数据分片器。
 * <p>
 * 规则：
 * 1. 不可靠消息（QoS 0）限单帧发送，不允许跨帧拆分；
 * 2. 可靠单帧消息不携带任何分片额外头（0 开销）；
 * 3. 可靠多帧长消息仅首帧负载前 4 字节前置小端 {@code total_len (uint32)}。
 */
public final class MessageFragmenter {

    private MessageFragmenter() {
    }

    public record FragmentSlice(int flags, byte[] payload) {
    }

    public static List<FragmentSlice> fragment(
            byte[] message,
            boolean reliable,
            int maxFramePayload,
            boolean ackNow) {
        Objects.requireNonNull(message, "message");
        if (maxFramePayload <= 4) {
            throw new IllegalArgumentException("maxFramePayload 必须大于 4: " + maxFramePayload);
        }

        int ackFlag = ackNow ? ProtocolConstants.FLAG_ACK_NOW : 0;
        if (!reliable) {
            if (message.length > maxFramePayload) {
                throw new IllegalArgumentException(
                        "不可靠帧（QoS 0）不允许拆片，长度超出单帧上限: " + message.length + " > " + maxFramePayload);
            }
            int flags = ProtocolConstants.FLAG_FRAG_START | ProtocolConstants.FLAG_FRAG_END | ackFlag;
            return List.of(new FragmentSlice(flags, Arrays.copyOf(message, message.length)));
        }

        if (message.length <= maxFramePayload) {
            int flags = ProtocolConstants.FLAG_RELIABLE
                    | ProtocolConstants.FLAG_FRAG_START
                    | ProtocolConstants.FLAG_FRAG_END
                    | ackFlag;
            return List.of(new FragmentSlice(flags, Arrays.copyOf(message, message.length)));
        }

        List<FragmentSlice> slices = new ArrayList<>();
        int offset = 0;
        int firstDataCap = maxFramePayload - 4;
        int firstDataLen = Math.min(firstDataCap, message.length);
        byte[] firstPayload = new byte[4 + firstDataLen];
        ByteCodec.writeU32Le(firstPayload, 0, message.length & 0xFFFFFFFFL);
        System.arraycopy(message, 0, firstPayload, 4, firstDataLen);
        slices.add(new FragmentSlice(
                ProtocolConstants.FLAG_RELIABLE | ProtocolConstants.FLAG_FRAG_START,
                firstPayload));
        offset += firstDataLen;

        while (offset < message.length) {
            int chunkLen = Math.min(maxFramePayload, message.length - offset);
            boolean isLast = (offset + chunkLen) >= message.length;
            int flags = ProtocolConstants.FLAG_RELIABLE
                    | (isLast ? (ProtocolConstants.FLAG_FRAG_END | ackFlag) : 0);
            slices.add(new FragmentSlice(flags, Arrays.copyOfRange(message, offset, offset + chunkLen)));
            offset += chunkLen;
        }
        return slices;
    }
}
