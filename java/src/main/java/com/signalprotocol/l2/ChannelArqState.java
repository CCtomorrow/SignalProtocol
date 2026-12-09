package com.signalprotocol.l2;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.Frame;
import com.signalprotocol.l1.FrameType;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l3.MessageFragmenter;
import com.signalprotocol.l3.MessageReassembler;
import com.signalprotocol.log.ProtocolLogger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 单逻辑通道的 L2 可靠传输（ARQ / 滑动窗口 / SACK / 流控）与 L3 重组状态机。
 */
public final class ChannelArqState {

    private static final class InFlightEntry {
        final int seq;
        final Frame frame;
        final long firstSentAtMs;
        long lastSentAtMs;
        long rtoAtMs;
        int retries;
        boolean fastRetransmitted;

        InFlightEntry(int seq, Frame frame, long nowMs, long rtoMs) {
            this.seq = seq;
            this.frame = frame;
            this.firstSentAtMs = nowMs;
            this.lastSentAtMs = nowMs;
            this.rtoAtMs = nowMs + rtoMs;
        }
    }

    private final int channelId;
    private final ProtocolLogger logger;
    private final MessageReassembler reassembler;

    private final Deque<MessageFragmenter.FragmentSlice> sendQueue = new ArrayDeque<>();
    private final Deque<Frame> unreliableQueue = new ArrayDeque<>();
    private final LinkedHashMap<Integer, InFlightEntry> inFlight = new LinkedHashMap<>();
    private final Deque<Frame> retransmitQueue = new ArrayDeque<>();
    private final Map<Integer, Frame> reorderBuf = new HashMap<>();

    private int nextSeq;
    private int sndUna;
    private int rcvNxt;
    private int peerRwnd;
    private boolean receivePaused;

    private boolean ackImmediate;
    private int unackedInOrderCount;
    private long firstUnackedTimeMs;
    private long lastZeroWindowProbeMs;

    private long framesSent;
    private long framesRetransmitted;
    private long fastRetransmits;
    private long duplicateFramesReceived;

    public ChannelArqState(int channelId, ProtocolLogger logger, int initialPeerRwnd) {
        this.channelId = channelId;
        this.logger = logger;
        this.reassembler = new MessageReassembler(channelId, logger);
        this.peerRwnd = initialPeerRwnd;
    }

    public void reset(int initialPeerRwnd) {
        sendQueue.clear();
        unreliableQueue.clear();
        inFlight.clear();
        retransmitQueue.clear();
        reorderBuf.clear();
        reassembler.reset();
        nextSeq = 0;
        sndUna = 0;
        rcvNxt = 0;
        peerRwnd = initialPeerRwnd;
        receivePaused = false;
        ackImmediate = false;
        unackedInOrderCount = 0;
        firstUnackedTimeMs = 0;
        lastZeroWindowProbeMs = 0;
    }

    public void enqueueSlices(List<MessageFragmenter.FragmentSlice> slices, boolean reliable, int sessionId, int localRwnd) {
        if (!reliable) {
            for (MessageFragmenter.FragmentSlice slice : slices) {
                unreliableQueue.addLast(Frame.of(
                        FrameType.DATA,
                        slice.flags(),
                        sessionId,
                        channelId,
                        localRwnd,
                        nextSeq++,
                        slice.payload()));
            }
            return;
        }
        for (MessageFragmenter.FragmentSlice slice : slices) {
            sendQueue.addLast(slice);
        }
    }

    public void setReceivePaused(boolean paused) {
        this.receivePaused = paused;
    }

    public boolean isReceivePaused() {
        return receivePaused;
    }

    public int availableLocalRwnd(int localMaxWnd) {
        if (receivePaused) {
            return 0;
        }
        return Math.max(0, Math.min(255, localMaxWnd - reorderBuf.size()));
    }

    public void updatePeerRwnd(int rwnd) {
        this.peerRwnd = rwnd;
    }

    public int peerRwnd() {
        return peerRwnd;
    }

    public boolean hasPendingOutbound(int effectiveMaxWnd, TransportMode mode) {
        if (!retransmitQueue.isEmpty() || !unreliableQueue.isEmpty()) {
            return true;
        }
        if (sendQueue.isEmpty()) {
            return false;
        }
        if (mode == TransportMode.TCP_LIGHT) {
            return true;
        }
        int windowLimit = Math.min(effectiveMaxWnd, peerRwnd);
        // 必须按 (nextSeq - sndUna) 限制序号跨度，防止 SACK 确认高序号帧后发端继续推高导致收端超窗丢帧
        return ByteCodec.seqDiff(nextSeq, sndUna) < windowLimit;
    }

    public boolean isBlockedByZeroWindow(TransportMode mode) {
        return mode == TransportMode.FULL_ARQ
                && peerRwnd == 0
                && (!sendQueue.isEmpty() || !inFlight.isEmpty());
    }

    public Frame pollNextOutbound(
            int sessionId,
            int localMaxWnd,
            int effectiveMaxWnd,
            TransportMode mode,
            long nowMs,
            long currentRtoMs) {
        int localRwnd = availableLocalRwnd(localMaxWnd);

        // 1. 优先发送超时重传或 SACK 快速重传帧
        Frame retx = retransmitQueue.pollFirst();
        if (retx != null) {
            framesRetransmitted++;
            return Frame.of(
                    retx.type(),
                    retx.flags(),
                    sessionId,
                    channelId,
                    localRwnd,
                    retx.seq(),
                    retx.unsafePayloadView());
        }

        // 2. 不可靠 QoS 0 帧不受滑动窗口限制
        Frame unreliable = unreliableQueue.pollFirst();
        if (unreliable != null) {
            framesSent++;
            return Frame.of(
                    unreliable.type(),
                    unreliable.flags(),
                    sessionId,
                    channelId,
                    localRwnd,
                    unreliable.seq(),
                    unreliable.unsafePayloadView());
        }

        // 3. 发送队列中的可靠帧
        if (sendQueue.isEmpty()) {
            return null;
        }
        if (mode == TransportMode.TCP_LIGHT) {
            MessageFragmenter.FragmentSlice slice = sendQueue.pollFirst();
            int seq = nextSeq++;
            framesSent++;
            return Frame.of(FrameType.DATA, slice.flags(), sessionId, channelId, localRwnd, seq, slice.payload());
        }

        int windowLimit = Math.min(effectiveMaxWnd, peerRwnd);
        if (ByteCodec.seqDiff(nextSeq, sndUna) >= windowLimit) {
            return null;
        }
        MessageFragmenter.FragmentSlice slice = sendQueue.pollFirst();
        int seq = nextSeq++;
        Frame frame = Frame.of(FrameType.DATA, slice.flags(), sessionId, channelId, localRwnd, seq, slice.payload());
        inFlight.put(seq, new InFlightEntry(seq, frame, nowMs, currentRtoMs));
        framesSent++;
        return frame;
    }

    /**
     * 处理收到的 DATA 帧。
     */
    public void onDataReceived(
            Frame frame,
            TransportMode mode,
            int localMaxWnd,
            int maxMsgSize,
            int delayedAckCount,
            long nowMs,
            Consumer<byte[]> onMessage) {
        updatePeerRwnd(frame.rwnd());

        if (!frame.isReliable()) {
            byte[] msg = reassembler.accept(frame, maxMsgSize);
            if (msg != null) {
                onMessage.accept(msg);
            }
            return;
        }

        int seq = frame.seq();
        if (mode == TransportMode.TCP_LIGHT) {
            if (ByteCodec.seqLt(seq, rcvNxt)) {
                duplicateFramesReceived++;
                return;
            }
            rcvNxt = seq + 1;
            byte[] msg = reassembler.accept(frame, maxMsgSize);
            if (msg != null) {
                onMessage.accept(msg);
            }
            return;
        }

        // FULL_ARQ 模式：接收暂停（零窗口反压）时不接收新帧并立刻通告 Rwnd=0
        if (receivePaused) {
            ackImmediate = true;
            return;
        }

        if (ByteCodec.seqLt(seq, rcvNxt)) {
            // 已确认过的重复帧：绝不再交付上层，但必须立即回执最新 ACK
            duplicateFramesReceived++;
            ackImmediate = true;
            return;
        }

        if (seq == rcvNxt) {
            deliverFrameAndAdvance(frame, maxMsgSize, onMessage);
            while (true) {
                Frame buffered = reorderBuf.remove(rcvNxt);
                if (buffered == null) {
                    break;
                }
                deliverFrameAndAdvance(buffered, maxMsgSize, onMessage);
            }

            boolean mustImmediate = (channelId == ProtocolConstants.CH_CONTROL)
                    || frame.isAckNow()
                    || !reorderBuf.isEmpty()
                    || delayedAckCount <= 1;
            if (mustImmediate) {
                ackImmediate = true;
                unackedInOrderCount = 0;
            } else {
                if (unackedInOrderCount == 0) {
                    firstUnackedTimeMs = nowMs;
                }
                unackedInOrderCount++;
                if (unackedInOrderCount >= delayedAckCount) {
                    ackImmediate = true;
                    unackedInOrderCount = 0;
                }
            }
            return;
        }

        // 乱序帧：存入乱序缓冲并立即触发携带 SACK 的 ACK
        int diff = ByteCodec.seqDiff(seq, rcvNxt);
        if (diff > 0 && diff <= localMaxWnd) {
            if (!reorderBuf.containsKey(seq)) {
                reorderBuf.put(seq, frame);
            } else {
                duplicateFramesReceived++;
            }
            ackImmediate = true;
        } else {
            logger.warn("L2", "通道 " + channelId + " 收到超窗乱序帧 seq=" + seq + ", rcvNxt=" + rcvNxt);
            ackImmediate = true;
        }
    }

    private void deliverFrameAndAdvance(Frame frame, int maxMsgSize, Consumer<byte[]> onMessage) {
        rcvNxt++;
        byte[] msg = reassembler.accept(frame, maxMsgSize);
        if (msg != null) {
            onMessage.accept(msg);
        }
    }

    /**
     * 处理收到的 ACK 帧（更新窗口、SACK 快速重传、RTT 采样）。
     */
    public void onAckReceived(
            int ackSeq,
            int peerRwnd,
            AckPayload ackPayload,
            long nowMs,
            RttEstimator rttEstimator) {
        updatePeerRwnd(peerRwnd);

        // 1. 累积确认：移除所有 seq < ackSeq 的在途帧
        Iterator<Map.Entry<Integer, InFlightEntry>> it = inFlight.entrySet().iterator();
        while (it.hasNext()) {
            InFlightEntry entry = it.next().getValue();
            if (ByteCodec.seqLt(entry.seq, ackSeq)) {
                // Karn 算法：仅首次发送无重传的样本用于更新 RTT
                if (entry.retries == 0) {
                    rttEstimator.update(nowMs - entry.firstSentAtMs);
                }
                it.remove();
            }
        }
        if (ByteCodec.seqGt(ackSeq, sndUna)) {
            sndUna = ackSeq;
        }

        long sackBitmap = ackPayload.sackBitmap();
        if (sackBitmap == 0L || inFlight.isEmpty()) {
            return;
        }

        // 2. 选择性确认：收集并移除 SACK 位图中已确认的帧
        List<Integer> sackedSeqs = new ArrayList<>();
        for (int bit = 0; bit < 64; bit++) {
            if ((sackBitmap & (1L << bit)) != 0L) {
                int sackedSeq = ackSeq + 1 + bit;
                sackedSeqs.add(sackedSeq);
                inFlight.remove(sackedSeq);
            }
        }
        if (sackedSeqs.isEmpty() || inFlight.isEmpty()) {
            return;
        }

        // 清理重传队列中已经被 SACK 确认的帧
        if (!retransmitQueue.isEmpty()) {
            retransmitQueue.removeIf(f -> !inFlight.containsKey(f.seq()));
        }

        // 3. 快速重传：若某个在途帧之后已有 >= 2 个更高序号的帧被 SACK，则立即精准补发
        for (InFlightEntry entry : inFlight.values()) {
            if (entry.fastRetransmitted) {
                continue;
            }
            int higherSacked = 0;
            for (int sackedSeq : sackedSeqs) {
                if (ByteCodec.seqGt(sackedSeq, entry.seq)) {
                    higherSacked++;
                    if (higherSacked >= 2) {
                        break;
                    }
                }
            }
            if (higherSacked >= 2) {
                entry.fastRetransmitted = true;
                entry.retries++;
                entry.lastSentAtMs = nowMs;
                entry.rtoAtMs = nowMs + rttEstimator.rtoMs();
                fastRetransmits++;
                retransmitQueue.addLast(withAckNow(entry.frame));
            }
        }
    }

    /**
     * 检查重传超时；返回 null 表示正常，返回错误描述表示超出最大重传次数。
     */
    public String checkTimeouts(long nowMs, RttEstimator rttEstimator, LinkProfile profile) {
        if (profile.transportMode() == TransportMode.TCP_LIGHT) {
            return null;
        }
        if (unackedInOrderCount > 0 && (nowMs - firstUnackedTimeMs) >= profile.delayedAckMs()) {
            ackImmediate = true;
            unackedInOrderCount = 0;
        }

        if (inFlight.isEmpty()) {
            return null;
        }
        // 当 peerRwnd == 0 时仍需对队首最早未确认帧进行 RTO 探测重传，打破因乱序空洞占满缓冲造成的死锁
        if (peerRwnd == 0) {
            InFlightEntry oldest = inFlight.values().iterator().next();
            if (nowMs >= oldest.rtoAtMs) {
                long backoff = Math.max(profile.zeroWindowProbeMs(),
                        Math.min(profile.maxRtoMs(), rttEstimator.rtoMs() << Math.min(oldest.retries, 4)));
                oldest.lastSentAtMs = nowMs;
                oldest.rtoAtMs = nowMs + backoff;
                retransmitQueue.addLast(withAckNow(oldest.frame));
            }
            return null;
        }
        for (InFlightEntry entry : inFlight.values()) {
            if (nowMs >= entry.rtoAtMs) {
                entry.retries++;
                if (entry.retries > profile.maxRetries()) {
                    return "通道 " + channelId + " 帧 seq=" + entry.seq + " 重传超限(" + profile.maxRetries() + "次)";
                }
                long backoff = Math.min(profile.maxRtoMs(), rttEstimator.rtoMs() << Math.min(entry.retries - 1, 5));
                entry.lastSentAtMs = nowMs;
                entry.rtoAtMs = nowMs + backoff;
                retransmitQueue.addLast(withAckNow(entry.frame));
            }
        }
        return null;
    }

    public boolean shouldEmitAck(long nowMs, long delayedAckMs) {
        if (ackImmediate) {
            return true;
        }
        return unackedInOrderCount > 0 && (nowMs - firstUnackedTimeMs) >= delayedAckMs;
    }

    public Frame buildAckFrame(int sessionId, int localMaxWnd) {
        ackImmediate = false;
        unackedInOrderCount = 0;
        long sackBitmap = buildSackBitmap();
        byte[] payload = new AckPayload(sackBitmap, null).encode();
        return Frame.of(
                FrameType.ACK,
                0,
                sessionId,
                channelId,
                availableLocalRwnd(localMaxWnd),
                rcvNxt,
                payload);
    }

    public boolean shouldSendZeroWindowProbe(long nowMs, long probeIntervalMs, TransportMode mode) {
        if (!isBlockedByZeroWindow(mode)) {
            return false;
        }
        if (nowMs - lastZeroWindowProbeMs >= probeIntervalMs) {
            lastZeroWindowProbeMs = nowMs;
            return true;
        }
        return false;
    }

    private long buildSackBitmap() {
        if (reorderBuf.isEmpty()) {
            return 0L;
        }
        long bitmap = 0L;
        for (int bit = 0; bit < 64; bit++) {
            if (reorderBuf.containsKey(rcvNxt + 1 + bit)) {
                bitmap |= (1L << bit);
            }
        }
        return bitmap;
    }

    private static Frame withAckNow(Frame frame) {
        return Frame.of(
                frame.type(),
                frame.flags() | ProtocolConstants.FLAG_ACK_NOW,
                frame.sessionId(),
                frame.channelId(),
                frame.rwnd(),
                frame.seq(),
                frame.unsafePayloadView());
    }

    public int channelId() {
        return channelId;
    }

    public int inFlightCount() {
        return inFlight.size();
    }

    public int queuedCount() {
        return sendQueue.size() + unreliableQueue.size() + retransmitQueue.size();
    }

    public long framesSent() {
        return framesSent;
    }

    public long framesRetransmitted() {
        return framesRetransmitted;
    }

    public long fastRetransmits() {
        return fastRetransmits;
    }

    public long duplicateFramesReceived() {
        return duplicateFramesReceived;
    }
}
