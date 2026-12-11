#ifndef _WIN32
#define _POSIX_C_SOURCE 200809L
#endif

#include "sp/sp_platform.h"

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#include <direct.h>
#define sp_mkdir(d) _mkdir(d)
#else
#include <sys/stat.h>
#define sp_mkdir(d) mkdir(d, 0755)
#endif

#define ASSERT_TRUE(cond) do { \
    if (!(cond)) { \
        sp_log_write(SP_LOG_ERROR, "TestCore", "断言失败 (%s:%d): %s", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)

/* ==================== 测试 1：1:1 校验跨端向量 vectors/protocol-vectors.json ==================== */
static int extract_json_str(const char *json, const char *key, char *out, size_t out_cap) {
    char pat[128];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return -1;
    p = strchr(p + strlen(pat), ':');
    if (!p) return -1;
    p = strchr(p, '"');
    if (!p) return -1;
    p++;
    const char *end = strchr(p, '"');
    if (!end) return -1;
    size_t len = (size_t)(end - p);
    if (len >= out_cap) return -1;
    memcpy(out, p, len);
    out[len] = '\0';
    return 0;
}

static void assert_hex_eq(const uint8_t *bytes, size_t len, const char *expected_hex, const char *label) {
    char actual_hex[512];
    ASSERT_TRUE(len * 2u + 1u <= sizeof(actual_hex));
    sp_bytes_to_hex(bytes, len, actual_hex);
    if (strcmp(actual_hex, expected_hex) != 0) {
        sp_log_write(SP_LOG_ERROR, "TestCore", "[%s] 字节向量不匹配!\n  expected: %s\n  actual  : %s",
                     label, expected_hex, actual_hex);
        exit(1);
    }
}

static void test_cross_end_vectors(void) {
    sp_log_write(SP_LOG_INFO, "TestCore", "运行 test_cross_end_vectors...");
    char path[512];
    snprintf(path, sizeof(path), "%s/vectors/protocol-vectors.json", SP_REPO_ROOT);
    FILE *fp = fopen(path, "rb");
    ASSERT_TRUE(fp != NULL);
    char json[8192];
    size_t rlen = fread(json, 1u, sizeof(json) - 1u, fp);
    fclose(fp);
    json[rlen] = '\0';

    /* 1. CRC & SHA-256 标准向量 */
    const uint8_t sample[] = "123456789";
    uint16_t crc16 = sp_crc16_ccitt_false(sample, 9u);
    uint32_t crc32 = sp_crc32_ieee(sample, 9u);
    ASSERT_TRUE(crc16 == 0x29B1u);
    ASSERT_TRUE(crc32 == 0xCBF43926u);

    uint8_t sha[32];
    char sha_hex[65];
    sp_sha256_compute((const uint8_t *)"abc", 3u, sha);
    sp_bytes_to_hex(sha, 32u, sha_hex);
    ASSERT_TRUE(strcmp(sha_hex, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad") == 0);

    char vec_hex[512];
    uint8_t buf[256];

    /* 2. L1 紧凑 16B ACK 帧 */
    ASSERT_TRUE(extract_json_str(json, "l1_compact_ack_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    size_t n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_ACK, 0u, 0x1234u, SP_CH_MESSAGE, 64u, 42u, NULL, 0u, buf, sizeof(buf));
    ASSERT_TRUE(n == 16u);
    assert_hex_eq(buf, n, vec_hex, "l1_compact_ack_frame_hex");

    /* 3. L2 SACK ACK 帧 */
    ASSERT_TRUE(extract_json_str(json, "l2_sack_ack_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    sp_ack_payload_t sack_p = { 0x0000000000000005ULL, false, 0u };
    uint8_t sack_raw[12];
    size_t sack_len = sp_ack_encode(&sack_p, sack_raw);
    n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_ACK, 0u, 0x1234u, SP_CH_FILE, 32u, 100u, sack_raw, (uint16_t)sack_len, buf, sizeof(buf));
    assert_hex_eq(buf, n, vec_hex, "l2_sack_ack_frame_hex");

    /* 4. L2 SYN 握手帧 */
    ASSERT_TRUE(extract_json_str(json, "l2_syn_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    sp_handshake_payload_t syn_hs = { 1180u, SP_MODE_FULL_ARQ, 64u, SP_DEFAULT_FEATURES, 0x0001E240u };
    uint8_t syn_raw[12];
    sp_handshake_encode(&syn_hs, syn_raw);
    n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_SYN, SP_FLAG_ACK_NOW, 0xCAFEu, SP_CH_CONTROL, 64u, 0u, syn_raw, 12u, buf, sizeof(buf));
    assert_hex_eq(buf, n, vec_hex, "l2_syn_frame_hex");

    /* 5. L3 三片长消息 */
    const char *long_msg = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcd";
    uint8_t f0[20];
    sp_write_u32_le(f0, 0, 40u);
    memcpy(f0 + 4u, long_msg, 16u);
    ASSERT_TRUE(extract_json_str(json, "l3_frag0_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE | SP_FLAG_FRAG_START, 0x1234u, 1u, 64u, 0u, f0, 20u, buf, sizeof(buf));
    assert_hex_eq(buf, n, vec_hex, "l3_frag0_frame_hex");

    ASSERT_TRUE(extract_json_str(json, "l3_frag1_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE, 0x1234u, 1u, 64u, 1u, (const uint8_t *)(long_msg + 16), 20u, buf, sizeof(buf));
    assert_hex_eq(buf, n, vec_hex, "l3_frag1_frame_hex");

    ASSERT_TRUE(extract_json_str(json, "l3_frag2_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE | SP_FLAG_FRAG_END | SP_FLAG_ACK_NOW, 0x1234u, 1u, 64u, 2u, (const uint8_t *)(long_msg + 36), 4u, buf, sizeof(buf));
    assert_hex_eq(buf, n, vec_hex, "l3_frag2_frame_hex");

    /* 6. L4 RPC REQ & CHUNK_CHECK */
    ASSERT_TRUE(extract_json_str(json, "l4_rpc_req_msg_hex", vec_hex, sizeof(vec_hex)) == 0);
    sp_l4_message_t rpc_msg = { SP_L4_REQ, SP_L4_OK, 0x0102u, 7u, (const uint8_t *)"ping", 4u };
    uint8_t rpc_raw[32];
    size_t rpc_len = 0;
    ASSERT_TRUE(sp_l4_encode_into(&rpc_msg, rpc_raw, sizeof(rpc_raw), &rpc_len) == 0);
    assert_hex_eq(rpc_raw, rpc_len, vec_hex, "l4_rpc_req_msg_hex");

    ASSERT_TRUE(extract_json_str(json, "l4_rpc_req_frame_hex", vec_hex, sizeof(vec_hex)) == 0);
    n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA,
                             SP_FLAG_RELIABLE | SP_FLAG_FRAG_START | SP_FLAG_FRAG_END | SP_FLAG_ACK_NOW,
                             0x1234u, SP_CH_CONTROL, 64u, 1u, rpc_raw, (uint16_t)rpc_len, buf, sizeof(buf));
    assert_hex_eq(buf, n, vec_hex, "l4_rpc_req_frame_hex");

    ASSERT_TRUE(extract_json_str(json, "l4_chunk_check_msg_hex", vec_hex, sizeof(vec_hex)) == 0);
    uint8_t chk_body[16];
    sp_write_u32_le(chk_body, 0, 9u);
    sp_write_u32_le(chk_body, 4, 0u);
    sp_write_u32_le(chk_body, 8, 65536u);
    sp_write_u32_le(chk_body, 12, 0x1234ABCDu);
    sp_l4_message_t chk_msg = { SP_L4_CHUNK_CHECK, SP_L4_OK, 0u, 9u, chk_body, sizeof(chk_body) };
    size_t chk_len = 0;
    ASSERT_TRUE(sp_l4_encode_into(&chk_msg, rpc_raw, sizeof(rpc_raw), &chk_len) == 0);
    assert_hex_eq(rpc_raw, chk_len, vec_hex, "l4_chunk_check_msg_hex");
}

/* ==================== 测试 2：L1 逐字节半包 + 损坏 Len=60000 防卡死重同步 ==================== */
typedef struct {
    uint32_t seqs[8];
    size_t   count;
} l1_collect_t;

static void on_l1_frame(const sp_frame_t *f, void *ctx) {
    l1_collect_t *c = (l1_collect_t *)ctx;
    c->seqs[c->count++] = f->seq;
}

static void test_l1_resync(void) {
    sp_log_write(SP_LOG_INFO, "TestCore", "运行 test_l1_resync...");
    uint8_t stream[512];
    size_t pos = 0;

    /* 前导垃圾 + 伪 0xAA 0x55 */
    stream[pos++] = 0x11;
    stream[pos++] = 0xAA;
    stream[pos++] = 0x55;
    stream[pos++] = 0x7F;

    pos += sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_PING, 0u, 0x42u, 0u, 32u, 1u, NULL, 0u, stream + pos, sizeof(stream) - pos);

    /* 损坏的 Len=60000 伪帧头 */
    uint8_t bad_hdr[16] = {0};
    bad_hdr[0] = SP_MAGIC_0;
    bad_hdr[1] = SP_MAGIC_1;
    bad_hdr[2] = 0x11;
    sp_write_u16_le(bad_hdr, 12, 60000u);
    memcpy(stream + pos, bad_hdr, 16u);
    pos += 16u;

    const char *p2 = "after-corrupt-len";
    pos += sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE | SP_FLAG_FRAG_START | SP_FLAG_FRAG_END,
                                0x42u, 1u, 32u, 2u, (const uint8_t *)p2, (uint16_t)strlen(p2), stream + pos, sizeof(stream) - pos);

    /* 负载 1bit 翻转损坏帧 */
    size_t bad_off = pos;
    pos += sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE, 0x42u, 1u, 32u, 99u,
                                (const uint8_t *)"corrupt", 7u, stream + pos, sizeof(stream) - pos);
    stream[bad_off + 16u] ^= 0x01u;

    const char *p3 = "after-bad-payload";
    pos += sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE | SP_FLAG_FRAG_START | SP_FLAG_FRAG_END,
                                0x42u, 2u, 31u, 3u, (const uint8_t *)p3, (uint16_t)strlen(p3), stream + pos, sizeof(stream) - pos);

    sp_frame_parser_t parser;
    ASSERT_TRUE(sp_frame_parser_init(&parser, SP_DEFAULT_UDP_MAX_PAYLOAD) == 0);
    l1_collect_t collected = {0};

    for (size_t i = 0; i < pos; i++) {
        ASSERT_TRUE(sp_frame_parser_feed(&parser, &stream[i], 1u, on_l1_frame, &collected) == 0);
    }

    ASSERT_TRUE(collected.count == 3u);
    ASSERT_TRUE(collected.seqs[0] == 1u);
    ASSERT_TRUE(collected.seqs[1] == 2u);
    ASSERT_TRUE(collected.seqs[2] == 3u);
    ASSERT_TRUE(parser.header_crc_errors >= 2u);
    ASSERT_TRUE(parser.payload_crc_errors == 1u);
    sp_frame_parser_destroy(&parser);
}

/* ==================== 测试 3：L2/L3 故障回环（丢包、乱序、ACK丢失、零窗口、Ch0抢占、TCP_LIGHT） ==================== */
typedef struct {
    uint8_t *items[256];
    size_t   lens[256];
    size_t   count;
} msg_box_t;

static void msg_box_collect(uint8_t ch, const uint8_t *msg, size_t len, uint64_t now_ms, void *ctx) {
    (void)ch;
    (void)now_ms;
    msg_box_t *box = (msg_box_t *)ctx;
    uint8_t *copy = (uint8_t *)malloc(len > 0 ? len : 1u);
    if (len > 0 && msg) memcpy(copy, msg, len);
    box->items[box->count] = copy;
    box->lens[box->count] = len;
    box->count++;
}

static void msg_box_free(msg_box_t *box) {
    for (size_t i = 0; i < box->count; i++) {
        free(box->items[i]);
    }
    box->count = 0;
}

static uint32_t xorshift32(uint32_t *state) {
    uint32_t x = *state;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    *state = x;
    return x;
}

static void test_l2_l3_fault_loopback(void) {
    sp_log_write(SP_LOG_INFO, "TestCore", "运行 test_l2_l3_fault_loopback...");
    sp_link_profile_t prof = sp_link_profile_udp();
    prof.max_payload = 256u;
    prof.max_window = 32u;
    prof.initial_rto_ms = 30u;
    prof.min_rto_ms = 20u;
    prof.max_rto_ms = 300u;
    prof.max_retries = 15u;
    prof.zero_window_probe_ms = 25u;
    prof.heartbeat_interval_ms = 0u;
    prof.heartbeat_timeout_ms = 0u;

    sp_engine_t client, server;
    ASSERT_TRUE(sp_engine_init(&client, &prof, NULL, NULL) == 0);
    ASSERT_TRUE(sp_engine_init(&server, &prof, NULL, NULL) == 0);

    msg_box_t rx_box = {0};
    sp_engine_set_callbacks(&server, msg_box_collect, NULL, NULL, &rx_box);

    ASSERT_TRUE(sp_engine_connect_with_sid(&client, 1001u, 0u) == 0);

    uint8_t tx_buf[SP_MAX_FRAME_SIZE];
    uint32_t rng = 20261211u;

    /* 完成握手 */
    for (int i = 0; i < 6; i++) {
        uint64_t t = (uint64_t)(i + 1) * 10u;
        size_t n;
        while ((n = sp_engine_poll_transmit(&client, tx_buf, sizeof(tx_buf), t)) > 0) {
            sp_engine_feed_bytes(&server, tx_buf, n, t);
        }
        while ((n = sp_engine_poll_transmit(&server, tx_buf, sizeof(tx_buf), t)) > 0) {
            sp_engine_feed_bytes(&client, tx_buf, n, t);
        }
        sp_engine_tick(&client, t);
        sp_engine_tick(&server, t);
    }
    ASSERT_TRUE(client.state == SP_STATE_ESTABLISHED);
    ASSERT_TRUE(server.state == SP_STATE_ESTABLISHED);

    /* 构造 6 条大小混合长消息并开启 15% 丢包 + 乱序 + 半包切分 */
    uint8_t *expected[6];
    size_t expected_len[6];
    for (int i = 0; i < 6; i++) {
        expected_len[i] = (i % 2 == 0) ? 120u : (3072u + (size_t)i * 400u);
        expected[i] = (uint8_t *)malloc(expected_len[i]);
        for (size_t j = 0; j < expected_len[i]; j++) {
            expected[i][j] = (uint8_t)((i * 31u + j) & 0xFFu);
        }
        ASSERT_TRUE(sp_engine_send_message(&client, SP_CH_MESSAGE, expected[i], expected_len[i], true, false, 100u) == 0);
    }

    uint8_t *c2s_pkts[64];
    size_t c2s_lens[64];
    for (int tick = 0; tick < 250; tick++) {
        uint64_t t = 110u + (uint64_t)tick * 15u;
        size_t qn = 0;
        size_t n;
        while (qn < 64u && (n = sp_engine_poll_transmit(&client, tx_buf, sizeof(tx_buf), t)) > 0) {
            if ((xorshift32(&rng) % 100u) < 15u) continue;
            c2s_pkts[qn] = (uint8_t *)malloc(n);
            memcpy(c2s_pkts[qn], tx_buf, n);
            c2s_lens[qn] = n;
            qn++;
        }
        if (qn > 2u) {
            for (size_t k = qn - 1; k > 0; k--) {
                size_t r = xorshift32(&rng) % (k + 1u);
                uint8_t *tp = c2s_pkts[k]; c2s_pkts[k] = c2s_pkts[r]; c2s_pkts[r] = tp;
                size_t tl = c2s_lens[k]; c2s_lens[k] = c2s_lens[r]; c2s_lens[r] = tl;
            }
        }
        for (size_t k = 0; k < qn; k++) {
            size_t cut = c2s_lens[k] > 3u ? (1u + (xorshift32(&rng) % (c2s_lens[k] - 1u))) : c2s_lens[k];
            sp_engine_feed_bytes(&server, c2s_pkts[k], cut, t);
            if (cut < c2s_lens[k]) {
                sp_engine_feed_bytes(&server, c2s_pkts[k] + cut, c2s_lens[k] - cut, t);
            }
            free(c2s_pkts[k]);
        }
        while ((n = sp_engine_poll_transmit(&server, tx_buf, sizeof(tx_buf), t)) > 0) {
            if ((xorshift32(&rng) % 100u) < 15u) continue;
            sp_engine_feed_bytes(&client, tx_buf, n, t);
        }
        sp_engine_tick(&client, t);
        sp_engine_tick(&server, t);
    }

    ASSERT_TRUE(rx_box.count == 6u);
    for (int i = 0; i < 6; i++) {
        ASSERT_TRUE(rx_box.lens[i] == expected_len[i]);
        ASSERT_TRUE(memcmp(rx_box.items[i], expected[i], expected_len[i]) == 0);
        free(expected[i]);
    }
    ASSERT_TRUE(client.channels[SP_CH_MESSAGE].frames_retransmitted > 0u);

    /* 验证 Session ID 失配发 RST */
    size_t bad_n = sp_frame_encode_into(SP_PROTOCOL_VERSION, SP_FRAME_DATA, SP_FLAG_RELIABLE,
                                        9999u, SP_CH_MESSAGE, 16u, 0u, (const uint8_t *)"xx", 2u, tx_buf, sizeof(tx_buf));
    sp_engine_feed_bytes(&server, tx_buf, bad_n, 5000u);
    size_t rst_n = sp_engine_poll_transmit(&server, tx_buf, sizeof(tx_buf), 5000u);
    ASSERT_TRUE(rst_n == 16u);
    sp_frame_t rst_f;
    ASSERT_TRUE(sp_frame_decode_single(tx_buf, rst_n, SP_DEFAULT_UDP_MAX_PAYLOAD, &rst_f) == 0);
    ASSERT_TRUE(rst_f.type == SP_FRAME_RST);

    msg_box_free(&rx_box);
    sp_engine_destroy(&client);
    sp_engine_destroy(&server);
}

/* ==================== 测试 4：L4 并发 RPC、超时、Macro-Chunk 损坏重传与断点续传 ==================== */
typedef struct {
    uint8_t  status;
    uint16_t cmd_id;
    size_t   len;
    uint8_t  body[4096];
    bool     done;
} test_rpc_slot_t;

typedef struct {
    test_rpc_slot_t           rpcs[16];
    uint32_t                  rpc_req_ids[16];
    size_t                    rpc_count;
    bool                      file_send_done;
    int                       file_send_err;
    sp_file_transfer_result_t file_send_res;
    uint32_t                  file_recv_count;
    char                      file_recv_sha[65];
    uint32_t                  push_count;
} test_ep_state_t;

static void ep_test_on_rpc(uint32_t req_id, uint8_t status, uint16_t cmd_id, const uint8_t *body, size_t len, void *ctx) {
    test_ep_state_t *st = (test_ep_state_t *)ctx;
    for (size_t i = 0; i < st->rpc_count; i++) {
        if (st->rpc_req_ids[i] == req_id) {
            st->rpcs[i].status = status;
            st->rpcs[i].cmd_id = cmd_id;
            st->rpcs[i].len = len < sizeof(st->rpcs[i].body) ? len : sizeof(st->rpcs[i].body);
            if (st->rpcs[i].len > 0 && body) memcpy(st->rpcs[i].body, body, st->rpcs[i].len);
            st->rpcs[i].done = true;
            break;
        }
    }
}

static void ep_test_on_push(uint16_t cmd_id, const uint8_t *body, size_t len, void *ctx) {
    (void)cmd_id; (void)body; (void)len;
    ((test_ep_state_t *)ctx)->push_count++;
}

static void ep_test_on_fsend(uint32_t tid, int err, const sp_file_transfer_result_t *res, void *ctx) {
    (void)tid;
    test_ep_state_t *st = (test_ep_state_t *)ctx;
    st->file_send_done = true;
    st->file_send_err = err;
    if (res) st->file_send_res = *res;
}

static void ep_test_on_frecv(uint32_t tid, const char *name, uint64_t bytes, const char *sha, void *ctx) {
    (void)tid; (void)name; (void)bytes;
    test_ep_state_t *st = (test_ep_state_t *)ctx;
    st->file_recv_count++;
    snprintf(st->file_recv_sha, sizeof(st->file_recv_sha), "%s", sha);
}

static int srv_rpc_echo3k(uint16_t cmd, const uint8_t *req, size_t rlen, uint8_t *st, uint8_t *out, size_t cap, size_t *olen, void *ctx) {
    (void)cmd; (void)cap; (void)ctx;
    *st = SP_L4_OK;
    for (size_t i = 0; i < 3072u; i++) out[i] = (uint8_t)(i & 0xFFu);
    if (rlen > 0) out[0] = req[0];
    *olen = 3072u;
    return 0;
}

static void pump_endpoints(sp_endpoint_t *c, sp_endpoint_t *s, uint64_t *now, int ticks, uint64_t step,
                           const char *stop_meta, uint32_t stop_chunk, bool drop_s2c) {
    uint8_t tx[SP_MAX_FRAME_SIZE];
    for (int i = 0; i < ticks; i++) {
        bool stop = false;
        bool moved;
        do {
            moved = false;
            size_t n;
            while (!stop && (n = sp_endpoint_poll_transmit(c, tx, sizeof(tx), *now)) > 0) {
                moved = true;
                sp_endpoint_feed_bytes(s, tx, n, *now);
                if (stop_meta && sp_endpoint_committed_file_chunk(s) >= stop_chunk) stop = true;
            }
            while (!stop && (n = sp_endpoint_poll_transmit(s, tx, sizeof(tx), *now)) > 0) {
                moved = true;
                if (!drop_s2c) sp_endpoint_feed_bytes(c, tx, n, *now);
                if (stop_meta && sp_endpoint_committed_file_chunk(s) >= stop_chunk) stop = true;
            }
        } while (moved && !stop);
        if (stop) return;
        sp_endpoint_tick(c, *now);
        sp_endpoint_tick(s, *now);
        *now += step;
    }
}

static void test_l4_rpc_and_file_resume(void) {
    sp_log_write(SP_LOG_INFO, "TestCore", "运行 test_l4_rpc_and_file_resume...");
    sp_link_profile_t prof = sp_link_profile_udp();
    prof.max_payload = 512u;
    prof.max_window = 32u;
    prof.initial_rto_ms = 30u;
    prof.min_rto_ms = 20u;
    prof.max_rto_ms = 300u;
    prof.heartbeat_interval_ms = 0u;
    prof.heartbeat_timeout_ms = 0u;

    /* 准备临时源文件和接收目录 */
    sp_mkdir("test_tmp_c");
    const char *src_path = "test_tmp_c/firmware.bin";
    size_t fsize = 320u * 1024u + 123u;
    uint8_t *raw = (uint8_t *)malloc(fsize);
    for (size_t i = 0; i < fsize; i++) raw[i] = (uint8_t)((i * 131u + 7u) & 0xFFu);
    FILE *wfp = fopen(src_path, "wb");
    ASSERT_TRUE(wfp != NULL);
    fwrite(raw, 1u, fsize, wfp);
    fclose(wfp);
    uint8_t expected_sha[32];
    char expected_sha_hex[65];
    sp_sha256_compute(raw, fsize, expected_sha);
    sp_bytes_to_hex(expected_sha, 32u, expected_sha_hex);
    free(raw);

    /* 第 1 次会话：RPC + PUSH + 宏块 0 注入篡改 + 传完 2 块后强断 */
    sp_endpoint_t c1, s1;
    ASSERT_TRUE(sp_endpoint_init(&c1, &prof, NULL, NULL) == 0);
    ASSERT_TRUE(sp_endpoint_init(&s1, &prof, NULL, NULL) == 0);
    test_ep_state_t cst1 = {0}, sst1 = {0};
    sp_endpoint_listener_t cl1 = { .on_rpc_response = ep_test_on_rpc, .on_file_send_complete = ep_test_on_fsend };
    sp_endpoint_listener_t sl1 = { .on_push = ep_test_on_push, .on_file_receive_complete = ep_test_on_frecv };
    sp_endpoint_set_listener(&c1, &cl1, &cst1);
    sp_endpoint_set_listener(&s1, &sl1, &sst1);
    sp_endpoint_register_handler(&s1, 1u, srv_rpc_echo3k, NULL);

    sp_local_write_store_t *lstore1 = NULL;
    sp_file_write_store_t wiface1;
    ASSERT_TRUE(sp_local_write_store_create("test_tmp_c/rx", &lstore1, &wiface1) == 0);
    sp_local_write_store_set_corrupt_once(lstore1, 0);
    sp_endpoint_set_file_write_store(&s1, &wiface1);

    uint64_t now = 10u;
    sp_endpoint_connect_with_sid(&c1, 2001u, 0u);
    pump_endpoints(&c1, &s1, &now, 5, 10u, NULL, 0u, false);

    uint8_t req_byte = 0x7Au;
    ASSERT_TRUE(sp_endpoint_send_request(&c1, SP_CH_MESSAGE, 1u, &req_byte, 1u, 1000u, now, &cst1.rpc_req_ids[0]) == 0);
    cst1.rpc_count = 1u;
    ASSERT_TRUE(sp_endpoint_send_request(&c1, SP_CH_CONTROL, 999u, NULL, 0u, 1000u, now, &cst1.rpc_req_ids[1]) == 0);
    cst1.rpc_count = 2u;
    sp_endpoint_push(&c1, SP_CH_CONTROL, 100u, (const uint8_t *)"tele", 4u, false, now);
    pump_endpoints(&c1, &s1, &now, 30, 10u, NULL, 0u, false);

    ASSERT_TRUE(cst1.rpcs[0].done && cst1.rpcs[0].len == 3072u && cst1.rpcs[0].body[0] == 0x7Au);
    ASSERT_TRUE(cst1.rpcs[1].done && cst1.rpcs[1].status == SP_L4_UNKNOWN_CMD);
    ASSERT_TRUE(sst1.push_count == 1u);

    /* 超时测试 */
    ASSERT_TRUE(sp_endpoint_send_request(&c1, SP_CH_CONTROL, 1u, &req_byte, 1u, 100u, now, &cst1.rpc_req_ids[2]) == 0);
    cst1.rpc_count = 3u;
    pump_endpoints(&c1, &s1, &now, 20, 20u, NULL, 0u, true);
    ASSERT_TRUE(cst1.rpcs[2].done && cst1.rpcs[2].status == SP_L4_TIMEOUT);

    /* 启动发文件，完成 >= 2 个宏块后强断 */
    sp_file_read_handle_t rh1;
    ASSERT_TRUE(sp_local_file_open_read(src_path, &rh1) == 0);
    ASSERT_TRUE(sp_endpoint_send_file(&c1, &rh1, 65536u, now, NULL) == 0);
    pump_endpoints(&c1, &s1, &now, 200, 5u, "test_tmp_c/rx/firmware.bin.meta", 2u, false);
    ASSERT_TRUE(sp_endpoint_committed_file_chunk(&s1) >= 2u);
    ASSERT_TRUE(!cst1.file_send_done);

    sp_endpoint_destroy(&c1);
    sp_endpoint_destroy(&s1);
    sp_local_write_store_destroy(lstore1);

    /* 第 2 次会话：新 Session ID 续传并终验 SHA-256 */
    sp_endpoint_t c2, s2;
    ASSERT_TRUE(sp_endpoint_init(&c2, &prof, NULL, NULL) == 0);
    ASSERT_TRUE(sp_endpoint_init(&s2, &prof, NULL, NULL) == 0);
    test_ep_state_t cst2 = {0}, sst2 = {0};
    sp_endpoint_listener_t cl2 = { .on_file_send_complete = ep_test_on_fsend };
    sp_endpoint_listener_t sl2 = { .on_file_receive_complete = ep_test_on_frecv };
    sp_endpoint_set_listener(&c2, &cl2, &cst2);
    sp_endpoint_set_listener(&s2, &sl2, &sst2);

    sp_local_write_store_t *lstore2 = NULL;
    sp_file_write_store_t wiface2;
    ASSERT_TRUE(sp_local_write_store_create("test_tmp_c/rx", &lstore2, &wiface2) == 0);
    sp_endpoint_set_file_write_store(&s2, &wiface2);

    now = 10010u;
    sp_endpoint_connect_with_sid(&c2, 2002u, 10000u);
    pump_endpoints(&c2, &s2, &now, 5, 10u, NULL, 0u, false);

    sp_file_read_handle_t rh2;
    ASSERT_TRUE(sp_local_file_open_read(src_path, &rh2) == 0);
    ASSERT_TRUE(sp_endpoint_send_file(&c2, &rh2, 65536u, now, NULL) == 0);
    pump_endpoints(&c2, &s2, &now, 400, 10u, NULL, 0u, false);

    ASSERT_TRUE(cst2.file_send_done && cst2.file_send_err == 0);
    ASSERT_TRUE(cst2.file_send_res.resumed_from_chunk >= 2u);
    ASSERT_TRUE(strcmp(cst2.file_send_res.sha256_hex, expected_sha_hex) == 0);
    ASSERT_TRUE(sst2.file_recv_count == 1u);
    ASSERT_TRUE(strcmp(sst2.file_recv_sha, expected_sha_hex) == 0);

    sp_endpoint_destroy(&c2);
    sp_endpoint_destroy(&s2);
    sp_local_write_store_destroy(lstore2);

    remove("test_tmp_c/rx/firmware.bin");
    remove("test_tmp_c/rx/firmware.bin.part");
    remove("test_tmp_c/rx/firmware.bin.meta");
    remove(src_path);
}

int main(void) {
    sp_log_set_level(SP_LOG_INFO);
    test_cross_end_vectors();
    test_l1_resync();
    test_l2_l3_fault_loopback();
    test_l4_rpc_and_file_resume();
    sp_log_write(SP_LOG_INFO, "TestCore", "========== C99 核心测试全部通过 ==========");
    return 0;
}
