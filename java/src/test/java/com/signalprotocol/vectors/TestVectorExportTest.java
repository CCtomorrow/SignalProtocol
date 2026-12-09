package com.signalprotocol.vectors;

import com.signalprotocol.l1.ByteCodec;
import com.signalprotocol.l1.CrcUtils;
import com.signalprotocol.l1.Frame;
import com.signalprotocol.l1.FrameCodec;
import com.signalprotocol.l1.FrameType;
import com.signalprotocol.l1.ProtocolConstants;
import com.signalprotocol.l2.AckPayload;
import com.signalprotocol.l2.HandshakePayload;
import com.signalprotocol.l2.TransportMode;
import com.signalprotocol.l3.MessageFragmenter;
import com.signalprotocol.l4.FileTransferPayloads;
import com.signalprotocol.l4.L4Codec;
import com.signalprotocol.l4.L4Message;
import com.signalprotocol.l4.L4MsgType;
import com.signalprotocol.l4.L4Status;
import org.junit.Assert;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 校验并导出跨端标准二进制测试向量（供后续 C/C++ 实现 1:1 字节级对测）。
 */
public class TestVectorExportTest {

    @Test
    public void testGenerateAndVerifyProtocolVectors() throws Exception {
        Map<String, String> vectors = new LinkedHashMap<>();

        // 1. CRC 标准向量
        byte[] crcSample = "123456789".getBytes(StandardCharsets.US_ASCII);
        int crc16 = CrcUtils.crc16CcittFalse(crcSample, 0, crcSample.length);
        long crc32 = CrcUtils.crc32Ieee(crcSample, 0, crcSample.length);
        Assert.assertEquals(0x29B1, crc16);
        Assert.assertEquals(0xCBF43926L, crc32);
        vectors.put("crc16_ccitt_false_123456789", String.format("0x%04x", crc16));
        vectors.put("crc32_ieee_123456789", String.format("0x%08x", crc32));

        // 2. L1 紧凑 16B ACK 帧
        Frame compactAck = Frame.of(FrameType.ACK, 0, 0x1234, ProtocolConstants.CH_MESSAGE, 64, 42, Frame.EMPTY_PAYLOAD);
        byte[] compactAckBytes = FrameCodec.encode(compactAck);
        Assert.assertEquals(16, compactAckBytes.length);
        Assert.assertEquals(42, FrameCodec.decodeSingle(compactAckBytes, 0, 16, 1200).seq());
        vectors.put("l1_compact_ack_frame_hex", ByteCodec.toHex(compactAckBytes));

        // 3. L1 携带 8B SACK 位图的 ACK 帧
        byte[] sackPayload = new AckPayload(0x00000000_00000005L, null).encode();
        Frame sackAck = Frame.of(FrameType.ACK, 0, 0x1234, ProtocolConstants.CH_FILE, 32, 100, sackPayload);
        byte[] sackAckBytes = FrameCodec.encode(sackAck);
        Assert.assertEquals(0x05L, AckPayload.decode(FrameCodec.decodeSingle(sackAckBytes, 0, sackAckBytes.length, 1200).payload()).sackBitmap());
        vectors.put("l2_sack_ack_frame_hex", ByteCodec.toHex(sackAckBytes));

        // 4. L2 握手 SYN 帧
        byte[] synPayload = new HandshakePayload(1180, TransportMode.FULL_ARQ, 64, HandshakePayload.DEFAULT_FEATURES, 0x0001E240L).encode();
        Frame synFrame = Frame.of(FrameType.SYN, ProtocolConstants.FLAG_ACK_NOW, 0xCAFE, ProtocolConstants.CH_CONTROL, 64, 0, synPayload);
        byte[] synBytes = FrameCodec.encode(synFrame);
        HandshakePayload decodedSyn = HandshakePayload.decode(FrameCodec.decodeSingle(synBytes, 0, synBytes.length, 1200).payload());
        Assert.assertEquals(1180, decodedSyn.maxPayload());
        vectors.put("l2_syn_frame_hex", ByteCodec.toHex(synBytes));

        // 5. L3 多帧长消息分片（含首帧 4B total_len：40B 在 maxPayload=20 下拆成 3 片：16+20+4）
        byte[] longMsg = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcd".getBytes(StandardCharsets.US_ASCII);
        List<MessageFragmenter.FragmentSlice> frags = MessageFragmenter.fragment(longMsg, true, 20, true);
        Assert.assertEquals(3, frags.size());
        byte[] frag0Bytes = FrameCodec.encode(Frame.of(FrameType.DATA, frags.get(0).flags(), 0x1234, 1, 64, 0, frags.get(0).payload()));
        byte[] frag1Bytes = FrameCodec.encode(Frame.of(FrameType.DATA, frags.get(1).flags(), 0x1234, 1, 64, 1, frags.get(1).payload()));
        byte[] frag2Bytes = FrameCodec.encode(Frame.of(FrameType.DATA, frags.get(2).flags(), 0x1234, 1, 64, 2, frags.get(2).payload()));
        vectors.put("l3_frag0_frame_hex", ByteCodec.toHex(frag0Bytes));
        vectors.put("l3_frag1_frame_hex", ByteCodec.toHex(frag1Bytes));
        vectors.put("l3_frag2_frame_hex", ByteCodec.toHex(frag2Bytes));

        // 6. L4 RPC REQ / RESP 与文件控制载荷
        byte[] rpcReqRaw = L4Codec.encode(new L4Message(L4MsgType.REQ, L4Status.OK, 0x0102, 7, "ping".getBytes(StandardCharsets.US_ASCII)));
        Frame rpcReqFrame = Frame.of(
                FrameType.DATA,
                ProtocolConstants.FLAG_RELIABLE | ProtocolConstants.FLAG_FRAG_START | ProtocolConstants.FLAG_FRAG_END | ProtocolConstants.FLAG_ACK_NOW,
                0x1234,
                ProtocolConstants.CH_CONTROL,
                64,
                1,
                rpcReqRaw);
        vectors.put("l4_rpc_req_msg_hex", ByteCodec.toHex(rpcReqRaw));
        vectors.put("l4_rpc_req_frame_hex", ByteCodec.toHex(FrameCodec.encode(rpcReqFrame)));

        byte[] chunkCheckMsg = L4Codec.encode(new L4Message(
                L4MsgType.CHUNK_CHECK,
                L4Status.OK,
                0,
                9,
                FileTransferPayloads.encodeChunkCheck(new FileTransferPayloads.ChunkCheck(9, 0, 65536, 0x1234ABCDL))));
        vectors.put("l4_chunk_check_msg_hex", ByteCodec.toHex(chunkCheckMsg));

        // 写入仓库根目录 vectors/protocol-vectors.json
        Path cwd = Path.of("").toAbsolutePath();
        Path repoRoot = cwd.getFileName().toString().equals("java") ? cwd.getParent() : cwd;
        Path outFile = repoRoot.resolve("vectors").resolve("protocol-vectors.json");
        Files.createDirectories(outFile.getParent());

        StringBuilder json = new StringBuilder();
        json.append("{\n");
        int idx = 0;
        for (var entry : vectors.entrySet()) {
            json.append("  \"").append(entry.getKey()).append("\": \"").append(entry.getValue()).append("\"");
            if (++idx < vectors.size()) {
                json.append(",");
            }
            json.append("\n");
        }
        json.append("}\n");
        Files.writeString(outFile, json.toString(), StandardCharsets.UTF_8);

        Assert.assertTrue(Files.isRegularFile(outFile));
    }
}
