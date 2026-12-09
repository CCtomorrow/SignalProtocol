package com.signalprotocol.log;

/**
 * Sans-I/O 协议核心层使用的日志回调接口。
 * <p>
 * 核心状态机不直接依赖任何平台原生日志或标准输出，统一通过此接口上抛日志。
 */
@FunctionalInterface
public interface ProtocolLogger {

    /**
     * 空日志实现，用于静默模式或纯基准测试。
     */
    ProtocolLogger NOOP = (level, tag, message, error) -> {
    };

    /**
     * 输出一条日志。
     *
     * @param level   日志级别
     * @param tag     模块或实例标签
     * @param message 日志文本
     * @param error   可选异常对象，无异常时为 null
     */
    void log(LogLevel level, String tag, String message, Throwable error);

    default void trace(String tag, String message) {
        log(LogLevel.TRACE, tag, message, null);
    }

    default void debug(String tag, String message) {
        log(LogLevel.DEBUG, tag, message, null);
    }

    default void info(String tag, String message) {
        log(LogLevel.INFO, tag, message, null);
    }

    default void warn(String tag, String message) {
        log(LogLevel.WARN, tag, message, null);
    }

    default void error(String tag, String message, Throwable error) {
        log(LogLevel.ERROR, tag, message, error);
    }
}
