package com.signalprotocol.l2;

import com.signalprotocol.l1.ProtocolConstants;

import java.util.Objects;

/**
 * 链路运行参数配置（按不同物理介质提供推荐 Profile）。
 */
public final class LinkProfile {

    private final String name;
    private final int maxPayload;
    private final TransportMode transportMode;
    private final int maxWindow;
    private final long initialRtoMs;
    private final long minRtoMs;
    private final long maxRtoMs;
    private final int maxRetries;
    private final int delayedAckCount;
    private final long delayedAckMs;
    private final long zeroWindowProbeMs;
    private final long heartbeatIntervalMs;
    private final long heartbeatTimeoutMs;
    private final long handshakeRetryMs;
    private final long handshakeTimeoutMs;
    private final int maxMsgSize;

    private LinkProfile(Builder b) {
        this.name = b.name;
        this.maxPayload = b.maxPayload;
        this.transportMode = b.transportMode;
        this.maxWindow = b.maxWindow;
        this.initialRtoMs = b.initialRtoMs;
        this.minRtoMs = b.minRtoMs;
        this.maxRtoMs = b.maxRtoMs;
        this.maxRetries = b.maxRetries;
        this.delayedAckCount = b.delayedAckCount;
        this.delayedAckMs = b.delayedAckMs;
        this.zeroWindowProbeMs = b.zeroWindowProbeMs;
        this.heartbeatIntervalMs = b.heartbeatIntervalMs;
        this.heartbeatTimeoutMs = b.heartbeatTimeoutMs;
        this.handshakeRetryMs = b.handshakeRetryMs;
        this.handshakeTimeoutMs = b.handshakeTimeoutMs;
        this.maxMsgSize = b.maxMsgSize;
    }

    public static LinkProfile udp() {
        return new Builder("UDP")
                .maxPayload(ProtocolConstants.DEFAULT_UDP_MAX_PAYLOAD)
                .transportMode(TransportMode.FULL_ARQ)
                .maxWindow(64)
                .initialRtoMs(120)
                .minRtoMs(50)
                .maxRtoMs(3000)
                .maxRetries(12)
                .delayedAckCount(4)
                .delayedAckMs(15)
                .zeroWindowProbeMs(80)
                .heartbeatIntervalMs(3000)
                .heartbeatTimeoutMs(12000)
                .handshakeRetryMs(150)
                .handshakeTimeoutMs(5000)
                .maxMsgSize(16 * 1024 * 1024)
                .build();
    }

    public static LinkProfile tcp() {
        return new Builder("TCP")
                .maxPayload(ProtocolConstants.DEFAULT_TCP_MAX_PAYLOAD)
                .transportMode(TransportMode.TCP_LIGHT)
                .maxWindow(128)
                .initialRtoMs(200)
                .minRtoMs(50)
                .maxRtoMs(3000)
                .maxRetries(10)
                .delayedAckCount(1)
                .delayedAckMs(0)
                .zeroWindowProbeMs(100)
                .heartbeatIntervalMs(3000)
                .heartbeatTimeoutMs(12000)
                .handshakeRetryMs(200)
                .handshakeTimeoutMs(5000)
                .maxMsgSize(16 * 1024 * 1024)
                .build();
    }

    public static LinkProfile bluetooth() {
        return new Builder("Bluetooth-SPP")
                .maxPayload(ProtocolConstants.DEFAULT_BT_MAX_PAYLOAD)
                .transportMode(TransportMode.FULL_ARQ)
                .maxWindow(64)
                .initialRtoMs(180)
                .minRtoMs(80)
                .maxRtoMs(2000)
                .maxRetries(12)
                .delayedAckCount(6)
                .delayedAckMs(20)
                .zeroWindowProbeMs(120)
                .heartbeatIntervalMs(4000)
                .heartbeatTimeoutMs(15000)
                .handshakeRetryMs(200)
                .handshakeTimeoutMs(6000)
                .maxMsgSize(16 * 1024 * 1024)
                .build();
    }

    public static LinkProfile usbHid() {
        return new Builder("USB-HID")
                .maxPayload(ProtocolConstants.DEFAULT_HID_MAX_PAYLOAD)
                .transportMode(TransportMode.FULL_ARQ)
                .maxWindow(64)
                .initialRtoMs(60)
                .minRtoMs(30)
                .maxRtoMs(500)
                .maxRetries(12)
                .delayedAckCount(4)
                .delayedAckMs(10)
                .zeroWindowProbeMs(60)
                .heartbeatIntervalMs(3000)
                .heartbeatTimeoutMs(10000)
                .handshakeRetryMs(100)
                .handshakeTimeoutMs(4000)
                .maxMsgSize(16 * 1024 * 1024)
                .build();
    }

    public static LinkProfile serial() {
        return new Builder("UART")
                .maxPayload(512)
                .transportMode(TransportMode.FULL_ARQ)
                .maxWindow(32)
                .initialRtoMs(80)
                .minRtoMs(30)
                .maxRtoMs(500)
                .maxRetries(12)
                .delayedAckCount(4)
                .delayedAckMs(12)
                .zeroWindowProbeMs(80)
                .heartbeatIntervalMs(3000)
                .heartbeatTimeoutMs(10000)
                .handshakeRetryMs(120)
                .handshakeTimeoutMs(5000)
                .maxMsgSize(16 * 1024 * 1024)
                .build();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public String name() {
        return name;
    }

    public int maxPayload() {
        return maxPayload;
    }

    public TransportMode transportMode() {
        return transportMode;
    }

    public int maxWindow() {
        return maxWindow;
    }

    public long initialRtoMs() {
        return initialRtoMs;
    }

    public long minRtoMs() {
        return minRtoMs;
    }

    public long maxRtoMs() {
        return maxRtoMs;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public int delayedAckCount() {
        return delayedAckCount;
    }

    public long delayedAckMs() {
        return delayedAckMs;
    }

    public long zeroWindowProbeMs() {
        return zeroWindowProbeMs;
    }

    public long heartbeatIntervalMs() {
        return heartbeatIntervalMs;
    }

    public long heartbeatTimeoutMs() {
        return heartbeatTimeoutMs;
    }

    public long handshakeRetryMs() {
        return handshakeRetryMs;
    }

    public long handshakeTimeoutMs() {
        return handshakeTimeoutMs;
    }

    public int maxMsgSize() {
        return maxMsgSize;
    }

    public static final class Builder {
        private final String name;
        private int maxPayload = ProtocolConstants.DEFAULT_UDP_MAX_PAYLOAD;
        private TransportMode transportMode = TransportMode.FULL_ARQ;
        private int maxWindow = 64;
        private long initialRtoMs = 120;
        private long minRtoMs = 50;
        private long maxRtoMs = 3000;
        private int maxRetries = 12;
        private int delayedAckCount = 4;
        private long delayedAckMs = 15;
        private long zeroWindowProbeMs = 80;
        private long heartbeatIntervalMs = 3000;
        private long heartbeatTimeoutMs = 12000;
        private long handshakeRetryMs = 150;
        private long handshakeTimeoutMs = 5000;
        private int maxMsgSize = 16 * 1024 * 1024;

        public Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        private Builder(LinkProfile src) {
            this.name = src.name;
            this.maxPayload = src.maxPayload;
            this.transportMode = src.transportMode;
            this.maxWindow = src.maxWindow;
            this.initialRtoMs = src.initialRtoMs;
            this.minRtoMs = src.minRtoMs;
            this.maxRtoMs = src.maxRtoMs;
            this.maxRetries = src.maxRetries;
            this.delayedAckCount = src.delayedAckCount;
            this.delayedAckMs = src.delayedAckMs;
            this.zeroWindowProbeMs = src.zeroWindowProbeMs;
            this.heartbeatIntervalMs = src.heartbeatIntervalMs;
            this.heartbeatTimeoutMs = src.heartbeatTimeoutMs;
            this.handshakeRetryMs = src.handshakeRetryMs;
            this.handshakeTimeoutMs = src.handshakeTimeoutMs;
            this.maxMsgSize = src.maxMsgSize;
        }

        public Builder maxPayload(int maxPayload) {
            if (maxPayload <= 4 || maxPayload > ProtocolConstants.ABSOLUTE_MAX_PAYLOAD) {
                throw new IllegalArgumentException("maxPayload 越界: " + maxPayload);
            }
            this.maxPayload = maxPayload;
            return this;
        }

        public Builder transportMode(TransportMode transportMode) {
            this.transportMode = Objects.requireNonNull(transportMode, "transportMode");
            return this;
        }

        public Builder maxWindow(int maxWindow) {
            if (maxWindow <= 0 || maxWindow > 255) {
                throw new IllegalArgumentException("maxWindow 必须在 1..255 之间: " + maxWindow);
            }
            this.maxWindow = maxWindow;
            return this;
        }

        public Builder initialRtoMs(long initialRtoMs) {
            this.initialRtoMs = initialRtoMs;
            return this;
        }

        public Builder minRtoMs(long minRtoMs) {
            this.minRtoMs = minRtoMs;
            return this;
        }

        public Builder maxRtoMs(long maxRtoMs) {
            this.maxRtoMs = maxRtoMs;
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder delayedAckCount(int delayedAckCount) {
            this.delayedAckCount = Math.max(1, delayedAckCount);
            return this;
        }

        public Builder delayedAckMs(long delayedAckMs) {
            this.delayedAckMs = Math.max(0, delayedAckMs);
            return this;
        }

        public Builder zeroWindowProbeMs(long zeroWindowProbeMs) {
            this.zeroWindowProbeMs = zeroWindowProbeMs;
            return this;
        }

        public Builder heartbeatIntervalMs(long heartbeatIntervalMs) {
            this.heartbeatIntervalMs = heartbeatIntervalMs;
            return this;
        }

        public Builder heartbeatTimeoutMs(long heartbeatTimeoutMs) {
            this.heartbeatTimeoutMs = heartbeatTimeoutMs;
            return this;
        }

        public Builder handshakeRetryMs(long handshakeRetryMs) {
            this.handshakeRetryMs = handshakeRetryMs;
            return this;
        }

        public Builder handshakeTimeoutMs(long handshakeTimeoutMs) {
            this.handshakeTimeoutMs = handshakeTimeoutMs;
            return this;
        }

        public Builder maxMsgSize(int maxMsgSize) {
            this.maxMsgSize = maxMsgSize;
            return this;
        }

        public LinkProfile build() {
            return new LinkProfile(this);
        }
    }
}
