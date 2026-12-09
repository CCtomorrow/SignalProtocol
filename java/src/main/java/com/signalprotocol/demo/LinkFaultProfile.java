package com.signalprotocol.demo;

import java.util.Objects;

/**
 * 真实网络层故障注入配置（用于通过代理模拟弱网 UDP、串口/蓝牙误码、USB HID 定长补零及 TCP 半包粘包）。
 */
public final class LinkFaultProfile {

    private final String name;
    private final double upDropRate;
    private final double downDropRate;
    private final double ackDropRate;
    private final double reorderRate;
    private final double corruptByteRate;
    private final boolean injectGarbagePrefix;
    private final int padToFixedReportSize;
    private final int minDelayMs;
    private final int maxDelayMs;
    private final int tcpSplitMinBytes;
    private final int tcpSplitMaxBytes;
    private final long seed;

    private LinkFaultProfile(Builder b) {
        this.name = b.name;
        this.upDropRate = b.upDropRate;
        this.downDropRate = b.downDropRate;
        this.ackDropRate = b.ackDropRate;
        this.reorderRate = b.reorderRate;
        this.corruptByteRate = b.corruptByteRate;
        this.injectGarbagePrefix = b.injectGarbagePrefix;
        this.padToFixedReportSize = b.padToFixedReportSize;
        this.minDelayMs = b.minDelayMs;
        this.maxDelayMs = b.maxDelayMs;
        this.tcpSplitMinBytes = b.tcpSplitMinBytes;
        this.tcpSplitMaxBytes = b.tcpSplitMaxBytes;
        this.seed = b.seed;
    }

    /** 场景 2：UDP 15% 丢包 + 25% 乱序 + 抖动延迟 */
    public static LinkFaultProfile lossyReorderUdp() {
        return new Builder("UDP-15%丢包-25%乱序")
                .upDropRate(0.15)
                .downDropRate(0.15)
                .reorderRate(0.25)
                .minDelayMs(1)
                .maxDelayMs(8)
                .seed(202601L)
                .build();
    }

    /** 场景 3：UDP 40% 定向丢 ACK（验证超时重传与接收端幂等去重） */
    public static LinkFaultProfile ackLossUdp() {
        return new Builder("UDP-40%定向丢ACK")
                .ackDropRate(0.40)
                .minDelayMs(1)
                .maxDelayMs(5)
                .seed(202602L)
                .build();
    }

    /** 场景 4：模拟串口/经典蓝牙（6% 比特翻转 + 注入伪 0xAA 0x55 错长垃圾前导） */
    public static LinkFaultProfile noisySerialBtUdp() {
        return new Builder("串口蓝牙-误码与垃圾重同步")
                .upDropRate(0.03)
                .downDropRate(0.03)
                .corruptByteRate(0.06)
                .injectGarbagePrefix(true)
                .minDelayMs(1)
                .maxDelayMs(6)
                .seed(202603L)
                .build();
    }

    /** 场景 5：模拟 USB HID 1024B 定长 Report 补零 + 8% 丢包 */
    public static LinkFaultProfile usbHid1024Udp() {
        return new Builder("USB-HID-1024B定长补零-8%丢包")
                .upDropRate(0.08)
                .downDropRate(0.08)
                .padToFixedReportSize(1024)
                .minDelayMs(1)
                .maxDelayMs(4)
                .seed(202604L)
                .build();
    }

    /** 场景 7：TCP 极端半包与粘包拆分代理（5~29B 小包切分，无睡眠延迟防 Windows 定时器精度放大） */
    public static LinkFaultProfile fragmentedTcp() {
        return new Builder("TCP-极端半包粘包")
                .tcpSplitMinBytes(5)
                .tcpSplitMaxBytes(29)
                .minDelayMs(0)
                .maxDelayMs(0)
                .seed(202605L)
                .build();
    }

    public String name() {
        return name;
    }

    public double upDropRate() {
        return upDropRate;
    }

    public double downDropRate() {
        return downDropRate;
    }

    public double ackDropRate() {
        return ackDropRate;
    }

    public double reorderRate() {
        return reorderRate;
    }

    public double corruptByteRate() {
        return corruptByteRate;
    }

    public boolean injectGarbagePrefix() {
        return injectGarbagePrefix;
    }

    public int padToFixedReportSize() {
        return padToFixedReportSize;
    }

    public int minDelayMs() {
        return minDelayMs;
    }

    public int maxDelayMs() {
        return maxDelayMs;
    }

    public int tcpSplitMinBytes() {
        return tcpSplitMinBytes;
    }

    public int tcpSplitMaxBytes() {
        return tcpSplitMaxBytes;
    }

    public long seed() {
        return seed;
    }

    public static final class Builder {
        private final String name;
        private double upDropRate;
        private double downDropRate;
        private double ackDropRate;
        private double reorderRate;
        private double corruptByteRate;
        private boolean injectGarbagePrefix;
        private int padToFixedReportSize;
        private int minDelayMs;
        private int maxDelayMs;
        private int tcpSplitMinBytes = 5;
        private int tcpSplitMaxBytes = 29;
        private long seed = 1L;

        public Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder upDropRate(double v) {
            this.upDropRate = v;
            return this;
        }

        public Builder downDropRate(double v) {
            this.downDropRate = v;
            return this;
        }

        public Builder ackDropRate(double v) {
            this.ackDropRate = v;
            return this;
        }

        public Builder reorderRate(double v) {
            this.reorderRate = v;
            return this;
        }

        public Builder corruptByteRate(double v) {
            this.corruptByteRate = v;
            return this;
        }

        public Builder injectGarbagePrefix(boolean v) {
            this.injectGarbagePrefix = v;
            return this;
        }

        public Builder padToFixedReportSize(int v) {
            this.padToFixedReportSize = v;
            return this;
        }

        public Builder minDelayMs(int v) {
            this.minDelayMs = v;
            return this;
        }

        public Builder maxDelayMs(int v) {
            this.maxDelayMs = v;
            return this;
        }

        public Builder tcpSplitMinBytes(int v) {
            this.tcpSplitMinBytes = v;
            return this;
        }

        public Builder tcpSplitMaxBytes(int v) {
            this.tcpSplitMaxBytes = v;
            return this;
        }

        public Builder seed(long v) {
            this.seed = v;
            return this;
        }

        public LinkFaultProfile build() {
            return new LinkFaultProfile(this);
        }
    }
}
