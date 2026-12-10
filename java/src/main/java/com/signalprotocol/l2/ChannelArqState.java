package com.signalprotocol.l2;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.Frame;
import com.signalprotocol.l1.FrameCodec;
import com.signalprotocol.l1.FrameType;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l3.MessageFragmenter;
import com.signalprotocol.l3.MessageReassembler;
import com.signalprotocol.log.ProtocolLogger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;

/**
 * 单逻辑通道的 L2 可靠传输（64 槽位定长环形窗口 / SACK / 流控）与 L3 重组状态机。
 * <p>
 * 发送与乱序接收缓冲均采用固定大小 {@code Slot[64]} 环形数组（按 {@code seq & 63} 寻址），
 * 零哈希表与临时集合分配，可直接 1:1 映射为 C/C++ 定长结构体数组。
 */
public final class ChannelArqState {

    /** 环形窗口大小（2 的幂，与 64-bit SACK 位图严格对齐） */
    public static final int RING_SIZE = 64;
    private static final int RING_MASK = RING_SIZE - 1;

    private static final class SendSlot {
        boolean active;
        int seq;
        int flags;
        byte[] payload;
        long firstSentAtMs;
        long rtoAtMs;
        int retries;
        boolean fastRetransmitted;
        boolean retxPending;

        void set(int seq, int flags, byte[] payload, long nowMs, long rtoMs) {
            this.active = true;
            this.seq = seq;
            this.flags = flags;
            this.payload = payload;
            this.firstSentAtMs = nowMs;
            this.rtoAtMs = nowMs + rtoMs;
            this.retries = 0;
            this.fastRetransmitted = false;
            this.retxPending = false;
        }

        void clear() {
            this.active = false;
            this.payload = null;
            this.retxPending = false;
        }
    }

    private static final class RecvSlot {
        boolean active;
        int seq;
        int flags;
        byte[] payload;

        void set(int seq, int flags, byte[] payload) {
            this.active = true;
            this.seq = seq;
            this.flags = flags;
            this.payload = payload;
        }

        void clear() {
            this.active = false;
            this.payload = null;
        }
    }

    private final int channelId;
    private final LinkProfile profile;
    private final RttEstimator rttEstimator;
    private final ProtocolLogger logger;
    private final MessageReassembler reassembler;

    private final SendSlot[] sendRing = new SendSlot[RING_SIZE];
    private final RecvSlot[] recvRing = new RecvSlot[RING_SIZE];
    private final Deque<MessageFragmenter.FragmentSlice> sendQueue = new ArrayDeque<>();
    private final Deque<MessageFragmenter.FragmentSlice> unreliableQueue = new ArrayDeque<>();
    private final byte[] ackScratch = new byte[8];

    private int nextSeq;
    private int sndUna;
    private int inFlightCount;

    private int rcvNxt;
    private int reorderCount;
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

    public ChannelArqState(
            int channelId,
            LinkProfile profile,
            RttEstimator rttEstimator,
            ProtocolLogger logger,
            int initialPeerRwnd) {
        this.channelId = channelId;
        this.profile = profile;
        this.rttEstimator = rttEstimator;
        this.logger = logger;
        this.reassembler = new MessageReassembler(channelId, logger);
        this.peerRwnd = initialPeerRwnd;
        for (int i = 0; i < RING_SIZE; i++) {
            this.sendRing[i] = new SendSlot();
            this.recvRing[i] = new RecvSlot();
        }
    }

    public void reset(int initialPeerRwnd) {
        sendQueue.clear();
        unreliableQueue.clear();
        for (int i = 0; i < RING_SIZE; i++) {
            sendRing[i].clear();
            recvRing[i].clear();
        }
        reassembler.reset();
        nextSeq = 0;
        sndUna = 0;
        inFlightCount = 0;
        rcvNxt = 0;
        reorderCount = 0;
        peerRwnd = initialPeerRwnd;
        receivePaused = false;
        ackImmediate = false;
        unackedInOrderCount = 0;
        firstUnackedTimeMs = 0;
        lastZeroWindowProbeMs = 0;
    }

    public void enqueueSlices(java.util.List<MessageFragmenter.FragmentSlice> slices, boolean reliable) {
        Deque<MessageFragmenter.FragmentSlice> target = reliable ? sendQueue : unreliableQueue;
        for (MessageFragmenter.FragmentSlice slice : slices) {
            target.addLast(slice);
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
        return Math.max(0, Math.min(255, localMaxWnd - reorderCount));
    }

    public void updatePeerRwnd(int rwnd) {
        this.peerRwnd = rwnd;
    }

    public int peerRwnd() {
        return peerRwnd;
    }

    public boolean isBlockedByZeroWindow(TransportMode mode) {
        return mode == TransportMode.FULL_ARQ
                && peerRwnd == 0
                && (!sendQueue.isEmpty() || inFlightCount > 0);
    }

    /**
     * 拉取并直接将下一帧待发数据编码写入 {@code outBuf}；无数据可发时返回 0。
     */
    public int pollNextOutboundInto(
            int sessionId,
            int localMaxWnd,
            int effectiveMaxWnd,
            TransportMode mode,
            long nowMs,
            byte[] outBuf) {
        int localRwnd = availableLocalRwnd(localMaxWnd);

        // 1. 优先扫描环形窗口内待重传的帧（按序号从老到新）
        if (mode == TransportMode.FULL_ARQ && inFlightCount > 0) {
            int span = ByteCodec.seqDiff(nextSeq, sndUna);
            for (int offset = 0; offset < span; offset++) {
                int seq = sndUna + offset;
                SendSlot slot = sendRing[seq & RING_MASK];
                if (slot.active && slot.seq == seq && slot.retxPending) {
                    slot.retxPending = false;
                    framesRetransmitted++;
                    return FrameCodec.encodeInto(
                            ProtocolConstants.PROTOCOL_VERSION,
                            FrameType.DATA,
                            slot.flags | ProtocolConstants.FLAG_ACK_NOW,
                            sessionId,
                            channelId,
                            localRwnd,
                            slot.seq,
                            slot.payload,
                            0,
                            slot.payload.length,
                            outBuf,
                            0);
                }
            }
        }

        // 2. 不可靠 QoS 0 帧不占用可靠序号空间，也不受滑动窗口限制
        MessageFragmenter.FragmentSlice unreliable = unreliableQueue.pollFirst();
        if (unreliable != null) {
            framesSent++;
            byte[] payload = unreliable.payload();
            return FrameCodec.encodeInto(
                    ProtocolConstants.PROTOCOL_VERSION,
                    FrameType.DATA,
                    unreliable.flags(),
                    sessionId,
                    channelId,
                    localRwnd,
                    0,
                    payload,
                    0,
                    payload.length,
                    outBuf,
                    0);
        }

        // 3. 发送队列中的可靠帧
        if (sendQueue.isEmpty()) {
            return 0;
        }
        if (mode == TransportMode.TCP_LIGHT) {
            MessageFragmenter.FragmentSlice slice = sendQueue.pollFirst();
            int seq = nextSeq++;
            framesSent++;
            byte[] payload = slice.payload();
            return FrameCodec.encodeInto(
                    ProtocolConstants.PROTOCOL_VERSION,
                    FrameType.DATA,
                    slice.flags(),
                    sessionId,
                    channelId,
                    localRwnd,
                    seq,
                    payload,
                    0,
                    payload.length,
                    outBuf,
                    0);
        }

        int windowLimit = Math.min(RING_SIZE, Math.min(effectiveMaxWnd, peerRwnd));
        if (ByteCodec.seqDiff(nextSeq, sndUna) >= windowLimit) {
            return 0;
        }

        MessageFragmenter.FragmentSlice slice = sendQueue.pollFirst();
        int seq = nextSeq++;
        byte[] payload = slice.payload();
        SendSlot slot = sendRing[seq & RING_MASK];
        slot.set(seq, slice.flags(), payload, nowMs, rttEstimator.rtoMs());
        inFlightCount++;
        framesSent++;
        return FrameCodec.encodeInto(
                ProtocolConstants.PROTOCOL_VERSION,
                FrameType.DATA,
                slice.flags(),
                sessionId,
                channelId,
                localRwnd,
                seq,
                payload,
                0,
                payload.length,
                outBuf,
                0);
    }

    /**
     * 处理收到的 DATA 帧。
     */
    public void onDataReceived(
            Frame frame,
            TransportMode mode,
            int localMaxWnd,
            long nowMs,
            Consumer<byte[]> onMessage) {
        updatePeerRwnd(frame.rwnd());

        if (!frame.isReliable()) {
            byte[] msg = reassembler.accept(frame, profile.maxMsgSize());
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
            byte[] msg = reassembler.accept(frame, profile.maxMsgSize());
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
            deliverAndAdvance(
                    true,
                    frame.isFragStart(),
                    frame.isFragEnd(),
                    frame.unsafePayloadView(),
                    onMessage);
            while (true) {
                RecvSlot buffered = recvRing[rcvNxt & RING_MASK];
                if (!buffered.active || buffered.seq != rcvNxt) {
                    break;
                }
                byte[] bufferedPayload = buffered.payload;
                int bufferedFlags = buffered.flags;
                buffered.clear();
                reorderCount--;
                deliverAndAdvance(
                        true,
                        (bufferedFlags & ProtocolConstants.FLAG_FRAG_START) != 0,
                        (bufferedFlags & ProtocolConstants.FLAG_FRAG_END) != 0,
                        bufferedPayload,
                        onMessage);
            }

            int delayedThreshold = (channelId == ProtocolConstants.CH_FILE) ? profile.delayedAckCount() : 1;
            boolean mustImmediate = (channelId == ProtocolConstants.CH_CONTROL)
                    || frame.isAckNow()
                    || reorderCount > 0
                    || delayedThreshold <= 1;
            if (mustImmediate) {
                ackImmediate = true;
                unackedInOrderCount = 0;
            } else {
                if (unackedInOrderCount == 0) {
                    firstUnackedTimeMs = nowMs;
                }
                unackedInOrderCount++;
                if (unackedInOrderCount >= delayedThreshold) {
                    ackImmediate = true;
                    unackedInOrderCount = 0;
                }
            }
            return;
        }

        // 乱序帧：存入 64 槽位环形缓冲并立即触发携带 SACK 的 ACK
        int diff = ByteCodec.seqDiff(seq, rcvNxt);
        if (diff > 0 && diff <= localMaxWnd && diff < RING_SIZE) {
            RecvSlot slot = recvRing[seq & RING_MASK];
            if (slot.active && slot.seq == seq) {
                duplicateFramesReceived++;
            } else {
                slot.set(seq, frame.flags(), frame.payload());
                reorderCount++;
            }
            ackImmediate = true;
        } else {
            logger.warn("L2", "通道 " + channelId + " 收到超窗乱序帧 seq=" + seq + ", rcvNxt=" + rcvNxt);
            ackImmediate = true;
        }
    }

    private void deliverAndAdvance(
            boolean reliable,
            boolean start,
            boolean end,
            byte[] payload,
            Consumer<byte[]> onMessage) {
        rcvNxt++;
        byte[] msg = reassembler.accept(reliable, start, end, payload, profile.maxMsgSize());
        if (msg != null) {
            onMessage.accept(msg);
        }
    }

    /**
     * 处理收到的 ACK 帧（更新窗口、SACK 确认与单趟倒序快速重传、RTT 采样）。
     */
    public void onAckReceived(int ackSeq, int peerRwnd, AckPayload ackPayload, long nowMs) {
        updatePeerRwnd(peerRwnd);

        // 1. 累积确认：推进 sndUna 直到 ackSeq
        while (ByteCodec.seqLt(sndUna, ackSeq)) {
            SendSlot slot = sendRing[sndUna & RING_MASK];
            if (slot.active && slot.seq == sndUna) {
                // Karn 算法：仅首次发送无重传的样本用于更新 RTT
                if (slot.retries == 0) {
                    rttEstimator.update(nowMs - slot.firstSentAtMs);
                }
                slot.clear();
                inFlightCount--;
            }
            sndUna++;
        }

        long sackBitmap = ackPayload.sackBitmap();
        if (sackBitmap == 0L || inFlightCount == 0) {
            return;
        }

        // 2. 选择性确认：直接清除 SACK 位图中已到达的槽位
        for (int bit = 0; bit < 64; bit++) {
            if ((sackBitmap & (1L << bit)) != 0L) {
                int sackedSeq = ackSeq + 1 + bit;
                SendSlot slot = sendRing[sackedSeq & RING_MASK];
                if (slot.active && slot.seq == sackedSeq) {
                    slot.clear();
                    inFlightCount--;
                }
            }
        }
        if (inFlightCount == 0) {
            return;
        }

        // 3. 单趟倒序扫描：统计在途空洞后方已被 SACK 的数量，>= 2 立即标记原地重传
        int span = ByteCodec.seqDiff(nextSeq, sndUna);
        int sackedAbove = 0;
        for (int offset = span - 1; offset >= 0; offset--) {
            int seq = sndUna + offset;
            SendSlot slot = sendRing[seq & RING_MASK];
            if (!slot.active || slot.seq != seq) {
                sackedAbove++;
            } else if (sackedAbove >= 2 && !slot.fastRetransmitted) {
                slot.fastRetransmitted = true;
                slot.retxPending = true;
                slot.retries++;
                slot.rtoAtMs = nowMs + rttEstimator.rtoMs();
                fastRetransmits++;
            }
        }
    }

    /**
     * 检查重传超时；返回 null 表示正常，返回错误描述表示超出最大重传次数。
     */
    public String checkTimeouts(long nowMs) {
        if (profile.transportMode() == TransportMode.TCP_LIGHT) {
            return null;
        }
        if (unackedInOrderCount > 0 && (nowMs - firstUnackedTimeMs) >= profile.delayedAckMs()) {
            ackImmediate = true;
            unackedInOrderCount = 0;
        }

        if (inFlightCount == 0) {
            return null;
        }

        int span = ByteCodec.seqDiff(nextSeq, sndUna);
        // 当 peerRwnd == 0 时仅对队首最早未确认帧进行 RTO 探测重传，打破空洞占满缓冲死锁
        if (peerRwnd == 0) {
            for (int offset = 0; offset < span; offset++) {
                int seq = sndUna + offset;
                SendSlot oldest = sendRing[seq & RING_MASK];
                if (oldest.active && oldest.seq == seq) {
                    if (nowMs >= oldest.rtoAtMs) {
                        long backoff = Math.max(profile.zeroWindowProbeMs(),
                                Math.min(profile.maxRtoMs(), rttEstimator.rtoMs() << Math.min(oldest.retries, 4)));
                        oldest.rtoAtMs = nowMs + backoff;
                        oldest.retxPending = true;
                    }
                    break;
                }
            }
            return null;
        }

        for (int offset = 0; offset < span; offset++) {
            int seq = sndUna + offset;
            SendSlot slot = sendRing[seq & RING_MASK];
            if (slot.active && slot.seq == seq && nowMs >= slot.rtoAtMs) {
                slot.retries++;
                if (slot.retries > profile.maxRetries()) {
                    return "通道 " + channelId + " 帧 seq=" + slot.seq + " 重传超限(" + profile.maxRetries() + "次)";
                }
                long backoff = Math.min(profile.maxRtoMs(), rttEstimator.rtoMs() << Math.min(slot.retries - 1, 5));
                slot.rtoAtMs = nowMs + backoff;
                slot.retxPending = true;
            }
        }
        return null;
    }

    public boolean shouldEmitAck(long nowMs) {
        if (ackImmediate) {
            return true;
        }
        return unackedInOrderCount > 0 && (nowMs - firstUnackedTimeMs) >= profile.delayedAckMs();
    }

    public int buildAckFrameInto(int sessionId, int localMaxWnd, byte[] outBuf) {
        ackImmediate = false;
        unackedInOrderCount = 0;
        long sackBitmap = buildSackBitmap();
        int payloadLen = 0;
        if (sackBitmap != 0L) {
            ByteCodec.writeU64Le(ackScratch, 0, sackBitmap);
            payloadLen = 8;
        }
        return FrameCodec.encodeInto(
                ProtocolConstants.PROTOCOL_VERSION,
                FrameType.ACK,
                0,
                sessionId,
                channelId,
                availableLocalRwnd(localMaxWnd),
                rcvNxt,
                ackScratch,
                0,
                payloadLen,
                outBuf,
                0);
    }

    public boolean shouldSendZeroWindowProbe(long nowMs, TransportMode mode) {
        if (!isBlockedByZeroWindow(mode)) {
            return false;
        }
        if (nowMs - lastZeroWindowProbeMs >= profile.zeroWindowProbeMs()) {
            lastZeroWindowProbeMs = nowMs;
            return true;
        }
        return false;
    }

    private long buildSackBitmap() {
        if (reorderCount == 0) {
            return 0L;
        }
        long bitmap = 0L;
        for (int bit = 0; bit < 63; bit++) {
            int seq = rcvNxt + 1 + bit;
            RecvSlot slot = recvRing[seq & RING_MASK];
            if (slot.active && slot.seq == seq) {
                bitmap |= (1L << bit);
            }
        }
        return bitmap;
    }

    public int channelId() {
        return channelId;
    }

    public int inFlightCount() {
        return inFlightCount;
    }

    public int queuedCount() {
        return sendQueue.size() + unreliableQueue.size();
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
