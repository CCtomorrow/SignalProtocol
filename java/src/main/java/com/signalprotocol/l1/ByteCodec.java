package com.signalprotocol.l1;

import java.util.Objects;

/**
 * 集中式小端序（Little-Endian）字节编解码与 32 位序号回绕比较工具。
 */
public final class ByteCodec {

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private ByteCodec() {
    }

    public static int readU8(byte[] buf, int off) {
        return buf[off] & 0xFF;
    }

    public static void writeU8(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
    }

    public static int readU16Le(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    public static void writeU16Le(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    public static int readI32Le(byte[] buf, int off) {
        return (buf[off] & 0xFF)
                | ((buf[off + 1] & 0xFF) << 8)
                | ((buf[off + 2] & 0xFF) << 16)
                | ((buf[off + 3] & 0xFF) << 24);
    }

    public static long readU32Le(byte[] buf, int off) {
        return readI32Le(buf, off) & 0xFFFFFFFFL;
    }

    public static void writeU32Le(byte[] buf, int off, long value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((value >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    public static long readU64Le(byte[] buf, int off) {
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v |= ((long) (buf[off + i] & 0xFF)) << (i * 8);
        }
        return v;
    }

    public static void writeU64Le(byte[] buf, int off, long value) {
        for (int i = 0; i < 8; i++) {
            buf[off + i] = (byte) ((value >>> (i * 8)) & 0xFF);
        }
    }

    /**
     * 32 位无符号序号差值（a - b），按模 2^32 有符号语义判定前后关系。
     */
    public static int seqDiff(int a, int b) {
        return a - b;
    }

    public static boolean seqLt(int a, int b) {
        return (a - b) < 0;
    }

    public static boolean seqLe(int a, int b) {
        return (a - b) <= 0;
    }

    public static boolean seqGt(int a, int b) {
        return (a - b) > 0;
    }

    public static boolean seqGe(int a, int b) {
        return (a - b) >= 0;
    }

    public static String toHex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return toHex(bytes, 0, bytes.length);
    }

    public static String toHex(byte[] bytes, int off, int len) {
        char[] out = new char[len * 2];
        for (int i = 0; i < len; i++) {
            int v = bytes[off + i] & 0xFF;
            out[i * 2] = HEX_DIGITS[v >>> 4];
            out[i * 2 + 1] = HEX_DIGITS[v & 0x0F];
        }
        return new String(out);
    }

    public static byte[] fromHex(String hex) {
        Objects.requireNonNull(hex, "hex");
        String cleaned = hex.replaceAll("\\s+", "");
        if ((cleaned.length() & 1) != 0) {
            throw new IllegalArgumentException("十六进制字符串长度必须为偶数");
        }
        byte[] out = new byte[cleaned.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(cleaned.charAt(i * 2), 16);
            int lo = Character.digit(cleaned.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("包含非法十六进制字符");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
