package com.signalprotocol.log;

/**
 * 协议栈统一日志级别。
 */
public enum LogLevel {
    TRACE(0),
    DEBUG(1),
    INFO(2),
    WARN(3),
    ERROR(4),
    OFF(5);

    private final int severity;

    LogLevel(int severity) {
        this.severity = severity;
    }

    public boolean isEnabled(LogLevel threshold) {
        return this.severity >= threshold.severity && threshold != OFF;
    }
}
