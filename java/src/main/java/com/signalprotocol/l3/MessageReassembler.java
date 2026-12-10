package com.signalprotocol.l3;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.Frame;
import com.signalprotocol.log.ProtocolLogger;

import java.util.Objects;

/**
 * L3 单通道长消息重组器。
 * <p>
 * 依赖 L2 保证通道内可靠帧严格按序、无丢包、无重复到达；
 * 收到首帧前置的 {@code total_len} 后一次性预分配缓冲，尾帧核对总字节数形成双保险。
 */
public final class MessageReassembler {

    private final int channelId;
    private final ProtocolLogger logger;

    private boolean active;
    private byte[] buffer;
    private int expectedTotalLen;
    private int receivedBytes;

    public MessageReassembler(int channelId, ProtocolLogger logger) {
        this.channelId = channelId;
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    public void reset() {
        active = false;
        buffer = null;
        expectedTotalLen = 0;
        receivedBytes = 0;
    }

    /**
     * 处理按序到达的一帧 {@code DATA}，若已拼成完整逻辑消息则返回字节数组，否则返回 {@code null}。
     */
    public byte[] accept(Frame frame, int maxMsgSize) {
        return accept(
                frame.isReliable(),
                frame.isFragStart(),
                frame.isFragEnd(),
                frame.unsafePayloadView(),
                maxMsgSize);
    }

    /**
     * 无 {@link Frame} 包装的底层重组入口，供环形接收槽位直接投递。
     */
    public byte[] accept(boolean reliable, boolean start, boolean end, byte[] payload, int maxMsgSize) {
        // QoS 0 不可靠帧独立交付，不干扰本通道正在进行的可靠分片重组
        if (!reliable) {
            if (!start || !end) {
                logger.warn("L3", "通道 " + channelId + " 收到非法的不可靠分片帧，已丢弃");
                return null;
            }
            return java.util.Arrays.copyOf(payload, payload.length);
        }

        if (start && end) {
            if (active) {
                logger.warn("L3", "通道 " + channelId + " 尚未收到前一条长消息尾帧即出现单帧消息，重置旧缓冲");
                reset();
            }
            return java.util.Arrays.copyOf(payload, payload.length);
        }

        if (start) {
            if (active) {
                logger.warn("L3", "通道 " + channelId + " 尚未结束前一条长消息即收到新首帧，丢弃未完成缓冲");
                reset();
            }
            if (payload.length < 4) {
                logger.warn("L3", "通道 " + channelId + " 多帧首帧长度不足 4 字节");
                return null;
            }
            long totalLen = ByteCodec.readU32Le(payload, 0);
            if (totalLen <= 0 || totalLen > maxMsgSize) {
                logger.warn("L3", "通道 " + channelId + " total_len 非法或超限: " + totalLen + " (max=" + maxMsgSize + ")");
                return null;
            }
            int dataLen = payload.length - 4;
            if (dataLen > totalLen) {
                logger.warn("L3", "通道 " + channelId + " 首帧数据长度超过 total_len");
                return null;
            }
            this.expectedTotalLen = (int) totalLen;
            this.buffer = new byte[this.expectedTotalLen];
            System.arraycopy(payload, 4, this.buffer, 0, dataLen);
            this.receivedBytes = dataLen;
            this.active = true;
            return null;
        }

        // 中间帧或尾帧
        if (!active) {
            logger.warn("L3", "通道 " + channelId + " 收到孤立的非首分片帧，已丢弃");
            return null;
        }
        if (receivedBytes + payload.length > expectedTotalLen) {
            logger.warn("L3", "通道 " + channelId + " 分片总长度超出声明 total_len，重置重组");
            reset();
            return null;
        }
        System.arraycopy(payload, 0, buffer, receivedBytes, payload.length);
        receivedBytes += payload.length;

        if (end) {
            byte[] completed = buffer;
            int total = expectedTotalLen;
            int got = receivedBytes;
            reset();
            if (got != total) {
                logger.warn("L3", "通道 " + channelId + " 尾帧校验长度不匹配: got=" + got + ", expected=" + total);
                return null;
            }
            return completed;
        }
        return null;
    }
}
