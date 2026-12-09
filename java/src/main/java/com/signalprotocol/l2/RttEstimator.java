package com.signalprotocol.l2;

/**
 * 基于 Jacobson/Karels 平滑 RTT 算法的动态 RTO 计算器。
 */
public final class RttEstimator {

    private final long minRtoMs;
    private final long maxRtoMs;
    private final long initialRtoMs;

    private boolean initialized;
    private double srttMs;
    private double rttvarMs;
    private long rtoMs;

    public RttEstimator(long initialRtoMs, long minRtoMs, long maxRtoMs) {
        this.initialRtoMs = initialRtoMs;
        this.minRtoMs = minRtoMs;
        this.maxRtoMs = maxRtoMs;
        reset();
    }

    public void reset() {
        this.initialized = false;
        this.srttMs = 0;
        this.rttvarMs = 0;
        this.rtoMs = clamp(initialRtoMs);
    }

    public void update(long sampleMs) {
        long clampedSample = Math.max(1L, sampleMs);
        if (!initialized) {
            srttMs = clampedSample;
            rttvarMs = clampedSample / 2.0;
            initialized = true;
        } else {
            double err = clampedSample - srttMs;
            srttMs = srttMs + 0.125 * err;
            rttvarMs = rttvarMs + 0.25 * (Math.abs(err) - rttvarMs);
        }
        long computed = Math.round(srttMs + Math.max(minRtoMs / 2.0, 4.0 * rttvarMs));
        rtoMs = clamp(computed);
    }

    public long rtoMs() {
        return rtoMs;
    }

    public double srttMs() {
        return srttMs;
    }

    private long clamp(long val) {
        return Math.max(minRtoMs, Math.min(maxRtoMs, val));
    }
}
