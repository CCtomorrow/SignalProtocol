package com.signalprotocol.l1;

import java.util.zip.CRC32;

/**
 * 协议校验工具：集中提供 CRC-16/CCITT-FALSE 与 CRC-32/IEEE 802.3 实现。
 */
public final class CrcUtils {

    private static final int[] CRC16_TABLE = new int[256];

    static {
        // 预生成 CRC-16/CCITT-FALSE（poly=0x1021, init=0xFFFF, 非反转）查表
        for (int i = 0; i < 256; i++) {
            int crc = i << 8;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x8000) != 0) {
                    crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                } else {
                    crc = (crc << 1) & 0xFFFF;
                }
            }
            CRC16_TABLE[i] = crc;
        }
    }

    private CrcUtils() {
    }

    /**
     * 计算 CRC-16/CCITT-FALSE（标准测试向量 "123456789" -> 0x29B1）。
     */
    public static int crc16CcittFalse(byte[] data, int off, int len) {
        int crc = 0xFFFF;
        for (int i = 0; i < len; i++) {
            int idx = ((crc >>> 8) ^ (data[off + i] & 0xFF)) & 0xFF;
            crc = ((crc << 8) ^ CRC16_TABLE[idx]) & 0xFFFF;
        }
        return crc;
    }

    /**
     * 计算 CRC-32/IEEE 802.3（标准测试向量 "123456789" -> 0xCBF43926）。
     */
    public static long crc32Ieee(byte[] data, int off, int len) {
        CRC32 crc32 = new CRC32();
        crc32.update(data, off, len);
        return crc32.getValue();
    }
}
