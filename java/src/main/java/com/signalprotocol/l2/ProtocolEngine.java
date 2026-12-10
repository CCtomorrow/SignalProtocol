package com.signalprotocol.l2;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.Frame;
import com.signalprotocol.l1.FrameCodec;
import com.signalprotocol.l1.FrameStreamParser;
import com.signalprotocol.l1.FrameType;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l3.MessageFragmenter;
import com.signalprotocol.log.ProtocolLogger;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Sans-I/O 协议核心引擎（拉式发送架构）。
 * <p>
 * 只依赖内存字节缓冲与单调时间戳；{@code feedBytes()}、{@code sendMessage()}、{@code tick()}
 * 仅推进状态机并排队，调用方通过循环拉取 {@link #pollTransmit(byte[], long)} 写出物理帧，
 * 彻底消除重入回调与多层拷贝。
 */
public final class ProtocolEngine {

    /**
     * L3 完整逻辑消息交付回调，显式携带当前单调时钟 {@code nowMs}。
     */
    @FunctionalInterface
    public interface MessageCallback {
        void onMessage(int channelId, byte[] message, long nowMs);
    }

    private record PendingMessage(int channelId, byte[] payload, boolean reliable, boolean ackNow) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final LinkProfile localProfile;
    private final ProtocolLogger logger;
    private final FrameStreamParser parser;
    private final RttEstimator rttEstimator;
    private final ChannelArqState[] channels;
    private final Deque<Frame> controlOutbound = new ArrayDeque<>();
    private final Deque<PendingMessage> preConnectQueue = new ArrayDeque<>();

    private MessageCallback onMessage = (ch, msg, nowMs) -> {
    };
    private IntConsumer onConnected = sid -> {
    };
    private Consumer<String> onClosed = reason -> {
    };

    private SessionState state = SessionState.CLOSED;
    private int sessionId;
    private int negotiatedMaxPayload;
    private TransportMode negotiatedMode;
    private int negotiatedMaxWnd;

    private long handshakeStartMs;
    private long lastSynSentMs;
    private long lastRxTimeMs;
    private long lastPingSentMs;
    private long lastPeerActivityMs;
    private int pingSeq;

    public ProtocolEngine(LinkProfile localProfile, ProtocolLogger logger) {
        this.localProfile = Objects.requireNonNull(localProfile, "localProfile");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.parser = new FrameStreamParser(ProtocolConstants.ABSOLUTE_MAX_PAYLOAD);
        this.rttEstimator = new RttEstimator(
                localProfile.initialRtoMs(),
                localProfile.minRtoMs(),
                localProfile.maxRtoMs());
        this.negotiatedMaxPayload = localProfile.maxPayload();
        this.negotiatedMode = localProfile.transportMode();
        this.negotiatedMaxWnd = capWindow(localProfile.maxWindow(), this.negotiatedMode);
        this.channels = new ChannelArqState[ProtocolConstants.CHANNEL_COUNT];
        for (int ch = 0; ch < channels.length; ch++) {
            this.channels[ch] = new ChannelArqState(ch, localProfile, rttEstimator, logger, this.negotiatedMaxWnd);
        }
    }

    public void setOnMessage(MessageCallback onMessage) {
        this.onMessage = Objects.requireNonNull(onMessage, "onMessage");
    }

    public void setOnConnected(IntConsumer onConnected) {
        this.onConnected = Objects.requireNonNull(onConnected, "onConnected");
    }

    public void setOnClosed(Consumer<String> onClosed) {
        this.onClosed = Objects.requireNonNull(onClosed, "onClosed");
    }

    /**
     * 发起连接握手（生成新的非零 16-bit Session ID 并排队 SYN）。
     */
    public void connect(long nowMs) {
        int newSessionId = 1 + RANDOM.nextInt(0xFFFF);
        connectWithSessionId(newSessionId, nowMs);
    }

    /**
     * 指定 Session ID 发起握手（主要用于确定性测试向量与回环测试）。
     */
    public void connectWithSessionId(int newSessionId, long nowMs) {
        if (newSessionId <= 0 || newSessionId > 0xFFFF) {
            throw new IllegalArgumentException("sessionId 必须在 1..65535 之间: " + newSessionId);
        }
        resetAllChannels();
        this.sessionId = newSessionId;
        this.state = SessionState.SYN_SENT;
        this.handshakeStartMs = nowMs;
        this.lastSynSentMs = nowMs;
        this.lastRxTimeMs = nowMs;
        this.lastPeerActivityMs = nowMs;
        enqueueSyn(nowMs);
    }

    public void sendMessage(int channelId, byte[] message, boolean reliable, long nowMs) {
        sendMessage(channelId, message, reliable, channelId == ProtocolConstants.CH_CONTROL, nowMs);
    }

    public void sendMessage(int channelId, byte[] message, boolean reliable, boolean ackNow, long nowMs) {
        validateChannel(channelId);
        Objects.requireNonNull(message, "message");
        if (message.length > localProfile.maxMsgSize()) {
            throw new IllegalArgumentException("消息长度超过 maxMsgSize: " + message.length);
        }
        if (state == SessionState.CLOSED || state == SessionState.CLOSED_ERROR) {
            throw new IllegalStateException("会话未连接，无法发送消息: state=" + state);
        }
        if (state == SessionState.SYN_SENT) {
            preConnectQueue.addLast(new PendingMessage(channelId, message, reliable, ackNow));
            return;
        }
        enqueueFragmented(channelId, message, reliable, ackNow);
    }

    public void feedBytes(byte[] bytes, long nowMs) {
        Objects.requireNonNull(bytes, "bytes");
        feedBytes(bytes, 0, bytes.length, nowMs);
    }

    public void feedBytes(byte[] bytes, int off, int len, long nowMs) {
        parser.feed(bytes, off, len, frame -> handleFrame(frame, nowMs));
    }

    public void tick(long nowMs) {
        if (state == SessionState.SYN_SENT) {
            if (nowMs - handshakeStartMs >= localProfile.handshakeTimeoutMs()) {
                failSession("握手超时");
                return;
            }
            if (nowMs - lastSynSentMs >= localProfile.handshakeRetryMs()) {
                lastSynSentMs = nowMs;
                enqueueSyn(nowMs);
            }
            return;
        }

        if (state != SessionState.ESTABLISHED) {
            return;
        }

        // 1. 各通道超时重传与零窗口探测检查
        for (ChannelArqState ch : channels) {
            String err = ch.checkTimeouts(nowMs);
            if (err != null) {
                failSession(err);
                return;
            }
            if (ch.shouldSendZeroWindowProbe(nowMs, negotiatedMode)) {
                controlOutbound.addLast(buildProbePing(ch.channelId(), nowMs));
            }
        }

        // 2. 心跳探测与超时判定
        if (localProfile.heartbeatIntervalMs() > 0
                && nowMs - lastPingSentMs >= localProfile.heartbeatIntervalMs()
                && nowMs - lastPeerActivityMs >= localProfile.heartbeatIntervalMs()) {
            lastPingSentMs = nowMs;
            controlOutbound.addLast(buildProbePing(ProtocolConstants.CH_CONTROL, nowMs));
        }
        if (localProfile.heartbeatTimeoutMs() > 0
                && nowMs - lastRxTimeMs >= localProfile.heartbeatTimeoutMs()) {
            failSession("心跳超时未收到对端响应");
        }
    }

    public void close(long nowMs) {
        if (state == SessionState.ESTABLISHED || state == SessionState.SYN_SENT) {
            controlOutbound.addLast(Frame.of(
                    FrameType.FIN,
                    ProtocolConstants.FLAG_ACK_NOW,
                    sessionId,
                    ProtocolConstants.CH_CONTROL,
                    channels[0].availableLocalRwnd(negotiatedMaxWnd),
                    0,
                    Frame.EMPTY_PAYLOAD));
            state = SessionState.CLOSED;
            onClosed.accept("本地主动关闭会话");
        }
    }

    /**
     * 拉式发送出口：按严格优先级（控制帧 &gt; ACK &gt; Ch0 &gt; Ch1 &gt; Ch2）将下一帧直接编码写入 {@code outBuf}。
     *
     * @return 写入字节数；若当前无可发帧返回 0
     */
    public int pollTransmit(byte[] outBuf, long nowMs) {
        Objects.requireNonNull(outBuf, "outBuf");

        Frame ctrl = controlOutbound.pollFirst();
        if (ctrl != null) {
            byte[] p = ctrl.unsafePayloadView();
            return FrameCodec.encodeInto(
                    ctrl.version(),
                    ctrl.type(),
                    ctrl.flags(),
                    ctrl.sessionId(),
                    ctrl.channelId(),
                    ctrl.rwnd(),
                    ctrl.seq(),
                    p,
                    0,
                    p.length,
                    outBuf,
                    0);
        }

        if (state != SessionState.ESTABLISHED) {
            return 0;
        }

        // 检查待发 ACK（延迟 ACK 到期或立即 ACK）
        if (negotiatedMode == TransportMode.FULL_ARQ) {
            for (ChannelArqState ch : channels) {
                if (ch.shouldEmitAck(nowMs)) {
                    return ch.buildAckFrameInto(sessionId, negotiatedMaxWnd, outBuf);
                }
            }
        }

        // 按严格通道优先级 Ch0 > Ch1 > Ch2 拉取数据帧（含重传与新发）
        for (ChannelArqState ch : channels) {
            int n = ch.pollNextOutboundInto(
                    sessionId,
                    negotiatedMaxWnd,
                    negotiatedMaxWnd,
                    negotiatedMode,
                    nowMs,
                    outBuf);
            if (n > 0) {
                return n;
            }
        }
        return 0;
    }

    private void handleFrame(Frame frame, long nowMs) {
        lastRxTimeMs = nowMs;
        lastPeerActivityMs = nowMs;

        if (frame.type() == FrameType.SYN) {
            handleSyn(frame, nowMs);
            return;
        }

        if (state == SessionState.SYN_SENT && frame.type() == FrameType.SYN_ACK) {
            handleSynAck(frame, nowMs);
            return;
        }

        if (frame.type() == FrameType.RST) {
            if (state != SessionState.CLOSED && (frame.sessionId() == sessionId || frame.sessionId() == 0)) {
                failSession("收到对端 RST 会话复位");
            }
            return;
        }

        // 会话状态与 Session ID 隔离校验
        if (state != SessionState.ESTABLISHED || frame.sessionId() != sessionId) {
            logger.warn("L2", "忽略未建连或旧会话帧: type=" + frame.type()
                    + ", incomingSid=" + frame.sessionId() + ", localSid=" + sessionId);
            controlOutbound.addLast(Frame.of(
                    FrameType.RST,
                    0,
                    frame.sessionId(),
                    ProtocolConstants.CH_CONTROL,
                    0,
                    0,
                    Frame.EMPTY_PAYLOAD));
            return;
        }

        int chId = frame.channelId();
        if (chId < 0 || chId >= channels.length) {
            logger.warn("L2", "收到未知通道号: " + chId);
            return;
        }

        switch (frame.type()) {
            case DATA -> channels[chId].onDataReceived(
                    frame,
                    negotiatedMode,
                    negotiatedMaxWnd,
                    nowMs,
                    msg -> onMessage.onMessage(chId, msg, nowMs));
            case ACK -> {
                AckPayload ackPayload = AckPayload.decode(frame.unsafePayloadView());
                channels[chId].onAckReceived(frame.seq(), frame.rwnd(), ackPayload, nowMs);
            }
            case PING -> {
                channels[chId].updatePeerRwnd(frame.rwnd());
                controlOutbound.addLast(Frame.of(
                        FrameType.PONG,
                        0,
                        sessionId,
                        chId,
                        channels[chId].availableLocalRwnd(negotiatedMaxWnd),
                        frame.seq(),
                        frame.unsafePayloadView()));
            }
            case PONG -> {
                channels[chId].updatePeerRwnd(frame.rwnd());
                if (frame.payloadLength() == 4) {
                    long sentTs = ByteCodec.readU32Le(frame.unsafePayloadView(), 0);
                    long rtt = (nowMs & 0xFFFFFFFFL) - sentTs;
                    if (rtt >= 0 && rtt < 60_000) {
                        rttEstimator.update(rtt);
                    }
                }
            }
            case FIN -> {
                controlOutbound.addLast(Frame.of(
                        FrameType.FIN_ACK,
                        0,
                        sessionId,
                        ProtocolConstants.CH_CONTROL,
                        0,
                        0,
                        Frame.EMPTY_PAYLOAD));
                state = SessionState.CLOSED;
                onClosed.accept("对端请求断开会话");
            }
            case FIN_ACK -> state = SessionState.CLOSED;
            default -> logger.warn("L2", "当前状态未处理的帧类型: " + frame.type());
        }
    }

    private void handleSyn(Frame frame, long nowMs) {
        if (frame.sessionId() == 0) {
            logger.warn("L2", "收到非法 Session ID=0 的 SYN");
            return;
        }
        HandshakePayload remote = HandshakePayload.decode(frame.unsafePayloadView());
        // 若同 Session ID 重复收到 SYN（因 SYN_ACK 丢失重发），幂等回复 SYN_ACK 不重置已收序号
        boolean sameSession = (state == SessionState.ESTABLISHED && this.sessionId == frame.sessionId());
        if (!sameSession) {
            applyNegotiated(remote);
            this.sessionId = frame.sessionId();
            resetAllChannels();
            this.state = SessionState.ESTABLISHED;
            this.lastRxTimeMs = nowMs;
            this.lastPeerActivityMs = nowMs;
            this.lastPingSentMs = nowMs;
            logger.info("L2", "接受会话握手: sid=" + sessionId
                    + ", mode=" + negotiatedMode
                    + ", maxPayload=" + negotiatedMaxPayload
                    + ", maxWnd=" + negotiatedMaxWnd);
            onConnected.accept(sessionId);
        }

        byte[] ackPayload = new HandshakePayload(
                negotiatedMaxPayload,
                negotiatedMode,
                negotiatedMaxWnd,
                HandshakePayload.DEFAULT_FEATURES,
                remote.echoTs()).encode();
        controlOutbound.addLast(Frame.of(
                FrameType.SYN_ACK,
                ProtocolConstants.FLAG_ACK_NOW,
                sessionId,
                ProtocolConstants.CH_CONTROL,
                channels[0].availableLocalRwnd(negotiatedMaxWnd),
                0,
                ackPayload));
    }

    private void handleSynAck(Frame frame, long nowMs) {
        if (frame.sessionId() != sessionId) {
            return;
        }
        HandshakePayload remote = HandshakePayload.decode(frame.unsafePayloadView());
        applyNegotiated(remote);
        long rtt = (nowMs & 0xFFFFFFFFL) - remote.echoTs();
        if (rtt >= 0 && rtt < 60_000) {
            rttEstimator.update(rtt);
        }
        this.state = SessionState.ESTABLISHED;
        this.lastRxTimeMs = nowMs;
        this.lastPeerActivityMs = nowMs;
        this.lastPingSentMs = nowMs;
        for (ChannelArqState ch : channels) {
            ch.updatePeerRwnd(negotiatedMaxWnd);
        }

        while (!preConnectQueue.isEmpty()) {
            PendingMessage pending = preConnectQueue.pollFirst();
            enqueueFragmented(pending.channelId(), pending.payload(), pending.reliable(), pending.ackNow());
        }
        logger.info("L2", "会话握手成功: sid=" + sessionId
                + ", mode=" + negotiatedMode
                + ", maxPayload=" + negotiatedMaxPayload
                + ", maxWnd=" + negotiatedMaxWnd);
        onConnected.accept(sessionId);
    }

    private void applyNegotiated(HandshakePayload remote) {
        this.negotiatedMaxPayload = Math.max(64, Math.min(localProfile.maxPayload(), remote.maxPayload()));
        this.negotiatedMode = (localProfile.transportMode() == TransportMode.FULL_ARQ
                || remote.transportMode() == TransportMode.FULL_ARQ)
                ? TransportMode.FULL_ARQ
                : TransportMode.TCP_LIGHT;
        int rawMin = Math.min(localProfile.maxWindow(), remote.maxWnd());
        this.negotiatedMaxWnd = capWindow(rawMin, this.negotiatedMode);
    }

    private static int capWindow(int wnd, TransportMode mode) {
        int cap = (mode == TransportMode.FULL_ARQ) ? ChannelArqState.RING_SIZE : 255;
        return Math.max(1, Math.min(cap, wnd));
    }

    private void enqueueSyn(long nowMs) {
        byte[] synPayload = new HandshakePayload(
                localProfile.maxPayload(),
                localProfile.transportMode(),
                localProfile.maxWindow(),
                HandshakePayload.DEFAULT_FEATURES,
                nowMs & 0xFFFFFFFFL).encode();
        controlOutbound.addLast(Frame.of(
                FrameType.SYN,
                ProtocolConstants.FLAG_ACK_NOW,
                sessionId,
                ProtocolConstants.CH_CONTROL,
                localProfile.maxWindow(),
                0,
                synPayload));
    }

    private Frame buildProbePing(int channelId, long nowMs) {
        byte[] ts = new byte[4];
        ByteCodec.writeU32Le(ts, 0, nowMs & 0xFFFFFFFFL);
        return Frame.of(
                FrameType.PING,
                ProtocolConstants.FLAG_ACK_NOW,
                sessionId,
                channelId,
                channels[channelId].availableLocalRwnd(negotiatedMaxWnd),
                pingSeq++,
                ts);
    }

    private void enqueueFragmented(int channelId, byte[] message, boolean reliable, boolean ackNow) {
        var slices = MessageFragmenter.fragment(message, reliable, negotiatedMaxPayload, ackNow);
        channels[channelId].enqueueSlices(slices, reliable);
    }

    private void failSession(String reason) {
        if (state == SessionState.CLOSED_ERROR || state == SessionState.CLOSED) {
            return;
        }
        state = SessionState.CLOSED_ERROR;
        preConnectQueue.clear();
        logger.warn("L2", "会话异常断开: " + reason);
        onClosed.accept(reason);
    }

    private void resetAllChannels() {
        controlOutbound.clear();
        rttEstimator.reset();
        for (ChannelArqState ch : channels) {
            ch.reset(negotiatedMaxWnd);
        }
    }

    private void validateChannel(int chId) {
        if (chId < 0 || chId >= channels.length) {
            throw new IllegalArgumentException("非法通道号: " + chId);
        }
    }

    public SessionState state() {
        return state;
    }

    public int sessionId() {
        return sessionId;
    }

    public int negotiatedMaxPayload() {
        return negotiatedMaxPayload;
    }

    public TransportMode negotiatedMode() {
        return negotiatedMode;
    }

    public int negotiatedMaxWnd() {
        return negotiatedMaxWnd;
    }

    public ChannelArqState channelState(int channelId) {
        validateChannel(channelId);
        return channels[channelId];
    }

    public FrameStreamParser parser() {
        return parser;
    }
}
