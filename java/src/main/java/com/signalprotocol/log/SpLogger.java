package com.signalprotocol.log;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * 项目统一日志工具封装（基于 JDK {@link Logger}）。
 * <p>
 * 外层 Transport Adapter 与测试代码统一使用此类输出日志，禁止散落直调原生裸输出接口。
 */
public final class SpLogger implements ProtocolLogger {

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static volatile LogLevel globalLevel = LogLevel.INFO;

    private final Logger delegate;
    private final String defaultTag;

    private SpLogger(String name, String defaultTag) {
        this.defaultTag = defaultTag;
        this.delegate = Logger.getLogger("com.signalprotocol." + name);
        this.delegate.setUseParentHandlers(false);
        this.delegate.setLevel(Level.ALL);
        synchronized (SpLogger.class) {
            if (this.delegate.getHandlers().length == 0) {
                ConsoleHandler handler = new ConsoleHandler();
                handler.setLevel(Level.ALL);
                handler.setFormatter(new CompactFormatter());
                this.delegate.addHandler(handler);
            }
        }
    }

    public static SpLogger getLogger(Class<?> owner) {
        return new SpLogger(owner.getSimpleName(), owner.getSimpleName());
    }

    public static SpLogger getLogger(String name) {
        return new SpLogger(name, name);
    }

    public static void setGlobalLevel(LogLevel level) {
        if (level != null) {
            globalLevel = level;
        }
    }

    public static LogLevel getGlobalLevel() {
        return globalLevel;
    }

    @Override
    public void log(LogLevel level, String tag, String message, Throwable error) {
        if (level == null || !level.isEnabled(globalLevel)) {
            return;
        }
        String effectiveTag = (tag == null || tag.isEmpty()) ? defaultTag : tag;
        LogRecord record = new LogRecord(toJulLevel(level), "[" + level.name() + "] [" + effectiveTag + "] " + message);
        record.setThrown(error);
        delegate.log(record);
    }

    public void trace(String message) {
        trace(defaultTag, message);
    }

    public void debug(String message) {
        debug(defaultTag, message);
    }

    public void info(String message) {
        info(defaultTag, message);
    }

    public void warn(String message) {
        warn(defaultTag, message);
    }

    public void error(String message, Throwable error) {
        error(defaultTag, message, error);
    }

    private static Level toJulLevel(LogLevel level) {
        return switch (level) {
            case TRACE -> Level.FINEST;
            case DEBUG -> Level.FINE;
            case INFO -> Level.INFO;
            case WARN -> Level.WARNING;
            case ERROR -> Level.SEVERE;
            case OFF -> Level.OFF;
        };
    }

    private static final class CompactFormatter extends Formatter {
        @Override
        public String format(LogRecord record) {
            StringBuilder sb = new StringBuilder(128);
            sb.append(TIME_FORMATTER.format(Instant.ofEpochMilli(record.getMillis())))
                    .append(' ')
                    .append(formatMessage(record))
                    .append(System.lineSeparator());
            if (record.getThrown() != null) {
                StringWriter sw = new StringWriter();
                record.getThrown().printStackTrace(new PrintWriter(sw));
                sb.append(sw);
            }
            return sb.toString();
        }
    }
}
