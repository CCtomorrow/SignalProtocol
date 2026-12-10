package com.signalprotocol.l1;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * L1 校验、编解码与字节流重同步单元测试。
 */
public class L1FrameTest {

    @Test
    public void testStandardCrcVectors() {
        byte[] sample = "123456789".getBytes(StandardCharsets.US_ASCII);
        Assert.assertEquals(0x29B1, CrcUtils.crc16CcittFalse(sample, 0, sample.length));
        Assert.assertEquals(0xCBF43926L, CrcUtils.crc32Ieee(sample, 0, sample.length));
    }

    @Test
    public void testCompactAndPayloadFrameCodec() {
        Frame ackFrame = Frame.of(FrameType.ACK, ProtocolConstants.FLAG_ACK_NOW, 0x1234, 1, 64, 99, Frame.EMPTY_PAYLOAD);
        byte[] encodedAck = FrameCodec.encode(ackFrame);
        Assert.assertEquals(16, encodedAck.length);

        Frame decodedAck = FrameCodec.decodeSingle(encodedAck, 0, encodedAck.length, ProtocolConstants.DEFAULT_UDP_MAX_PAYLOAD);
        Assert.assertEquals(FrameType.ACK, decodedAck.type());
        Assert.assertEquals(0x1234, decodedAck.sessionId());
        Assert.assertEquals(1, decodedAck.channelId());
        Assert.assertEquals(64, decodedAck.rwnd());
        Assert.assertEquals(99, decodedAck.seq());
        Assert.assertEquals(0, decodedAck.payloadLength());

        byte[] body = "hello-signal-protocol".getBytes(StandardCharsets.UTF_8);
        Frame dataFrame = Frame.of(
                FrameType.DATA,
                ProtocolConstants.FLAG_RELIABLE | ProtocolConstants.FLAG_FRAG_START | ProtocolConstants.FLAG_FRAG_END,
                0xABCD,
                ProtocolConstants.CH_MESSAGE,
                128,
                0x8000_0001,
                body);
        byte[] encodedData = FrameCodec.encode(dataFrame);
        Assert.assertEquals(16 + body.length + 4, encodedData.length);

        Frame decodedData = FrameCodec.decodeSingle(encodedData, 0, encodedData.length, ProtocolConstants.DEFAULT_UDP_MAX_PAYLOAD);
        Assert.assertEquals(FrameType.DATA, decodedData.type());
        Assert.assertEquals(0xABCD, decodedData.sessionId());
        Assert.assertEquals(0x8000_0001, decodedData.seq());
        Assert.assertArrayEquals(body, decodedData.payload());

        // 原地偏移编码复用缓冲区测试
        byte[] txBuf = new byte[128];
        int written = FrameCodec.encodeInto(
                ProtocolConstants.PROTOCOL_VERSION,
                FrameType.DATA,
                dataFrame.flags(),
                0xABCD,
                ProtocolConstants.CH_MESSAGE,
                128,
                0x8000_0001,
                body,
                0,
                body.length,
                txBuf,
                10);
        Assert.assertEquals(encodedData.length, written);
        Frame decodedInPlace = FrameCodec.decodeSingle(txBuf, 10, written, ProtocolConstants.DEFAULT_UDP_MAX_PAYLOAD);
        Assert.assertArrayEquals(body, decodedInPlace.payload());
    }

    @Test
    public void testStickyHalfPacketsAndResyncOnCorruptedLength() {
        Frame f1 = Frame.of(FrameType.PING, 0, 0x0042, 0, 32, 1, Frame.EMPTY_PAYLOAD);
        Frame f2 = Frame.of(
                FrameType.DATA,
                ProtocolConstants.FLAG_RELIABLE | ProtocolConstants.FLAG_FRAG_START | ProtocolConstants.FLAG_FRAG_END,
                0x0042,
                1,
                32,
                2,
                "after-corrupted-len".getBytes(StandardCharsets.UTF_8));
        Frame f3 = Frame.of(
                FrameType.DATA,
                ProtocolConstants.FLAG_RELIABLE | ProtocolConstants.FLAG_FRAG_START | ProtocolConstants.FLAG_FRAG_END,
                0x0042,
                2,
                31,
                3,
                "after-bad-payload".getBytes(StandardCharsets.UTF_8));

        byte[] raw1 = FrameCodec.encode(f1);
        byte[] raw2 = FrameCodec.encode(f2);
        byte[] raw3 = FrameCodec.encode(f3);

        // 构造一个被噪声损坏且 Payload Len 变成 60000 的伪帧（头 CRC 必然失败，不能卡死解析器）
        byte[] badLenHeader = new byte[16];
        badLenHeader[0] = ProtocolConstants.MAGIC_0;
        badLenHeader[1] = ProtocolConstants.MAGIC_1;
        badLenHeader[2] = 0x11;
        ByteCodec.writeU16Le(badLenHeader, 12, 60000);
        // 故意不写正确的 Hdr CRC16

        // 构造一个头合法但负载发生 1bit 翻转的损坏帧
        byte[] badPayloadFrame = FrameCodec.encode(Frame.of(
                FrameType.DATA,
                ProtocolConstants.FLAG_RELIABLE,
                0x0042,
                1,
                32,
                99,
                "corrupt-me".getBytes(StandardCharsets.UTF_8)));
        badPayloadFrame[16] ^= 0x01;

        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        // 前导垃圾 + 伪造的 0xAA 0x55
        stream.writeBytes(new byte[]{0x11, 0x22, (byte) 0xAA, 0x55, 0x7F});
        stream.writeBytes(raw1);
        stream.writeBytes(badLenHeader);
        stream.writeBytes(raw2);
        stream.writeBytes(badPayloadFrame);
        stream.writeBytes(raw3);
        // HID 末尾补 0x00 模拟
        stream.writeBytes(new byte[128]);

        byte[] allBytes = stream.toByteArray();
        FrameStreamParser parser = new FrameStreamParser(ProtocolConstants.DEFAULT_UDP_MAX_PAYLOAD);
        List<Frame> decoded = new ArrayList<>();

        // 逐字节投喂，验证极致半包 + 粘包 + 重同步
        for (int i = 0; i < allBytes.length; i++) {
            parser.feed(allBytes, i, 1, decoded::add);
        }

        Assert.assertEquals(3, decoded.size());
        Assert.assertEquals(FrameType.PING, decoded.get(0).type());
        Assert.assertEquals(2, decoded.get(1).seq());
        Assert.assertArrayEquals("after-corrupted-len".getBytes(StandardCharsets.UTF_8), decoded.get(1).payload());
        Assert.assertEquals(3, decoded.get(2).seq());
        Assert.assertArrayEquals("after-bad-payload".getBytes(StandardCharsets.UTF_8), decoded.get(2).payload());
        Assert.assertTrue(parser.headerCrcErrors() >= 2);
        Assert.assertEquals(1, parser.payloadCrcErrors());
    }
}
