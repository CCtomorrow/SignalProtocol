#include "sp/sp_frame.h"

#include <stdlib.h>
#include <string.h>

/* ==================== 内部辅助 ==================== */
static bool is_valid_frame_type(uint8_t code) {
    return code >= (uint8_t)SP_FRAME_DATA && code <= (uint8_t)SP_FRAME_FIN_ACK;
}

static uint32_t rotr32(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32u - n));
}

/* ==================== CRC-16/CCITT-FALSE ==================== */
uint16_t sp_crc16_ccitt_false(const uint8_t *data, size_t len) {
    uint16_t crc = 0xFFFFu;
    for (size_t i = 0; i < len; i++) {
        crc ^= (uint16_t)data[i] << 8;
        for (int bit = 0; bit < 8; bit++) {
            if ((crc & 0x8000u) != 0u) {
                crc = (uint16_t)((crc << 1) ^ 0x1021u);
            } else {
                crc = (uint16_t)(crc << 1);
            }
        }
    }
    return crc;
}

/* ==================== CRC-32/IEEE 802.3 ==================== */
uint32_t sp_crc32_update(uint32_t running_crc, const uint8_t *data, size_t len) {
    uint32_t crc = ~running_crc;
    for (size_t i = 0; i < len; i++) {
        crc ^= (uint32_t)data[i];
        for (int bit = 0; bit < 8; bit++) {
            if ((crc & 1u) != 0u) {
                crc = (crc >> 1) ^ 0xEDB88320u;
            } else {
                crc >>= 1;
            }
        }
    }
    return ~crc;
}

uint32_t sp_crc32_ieee(const uint8_t *data, size_t len) {
    return sp_crc32_update(0u, data, len);
}

/* ==================== SHA-256 (FIPS 180-4) ==================== */
static const uint32_t SHA256_K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

static void sha256_transform(sp_sha256_ctx_t *ctx, const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; i++) {
        w[i] = ((uint32_t)block[i * 4] << 24)
             | ((uint32_t)block[i * 4 + 1] << 16)
             | ((uint32_t)block[i * 4 + 2] << 8)
             | (uint32_t)block[i * 4 + 3];
    }
    for (int i = 16; i < 64; i++) {
        uint32_t s0 = rotr32(w[i - 15], 7u) ^ rotr32(w[i - 15], 18u) ^ (w[i - 15] >> 3);
        uint32_t s1 = rotr32(w[i - 2], 17u) ^ rotr32(w[i - 2], 19u) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = ctx->state[0];
    uint32_t b = ctx->state[1];
    uint32_t c = ctx->state[2];
    uint32_t d = ctx->state[3];
    uint32_t e = ctx->state[4];
    uint32_t f = ctx->state[5];
    uint32_t g = ctx->state[6];
    uint32_t h = ctx->state[7];

    for (int i = 0; i < 64; i++) {
        uint32_t S1 = rotr32(e, 6u) ^ rotr32(e, 11u) ^ rotr32(e, 25u);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t temp1 = h + S1 + ch + SHA256_K[i] + w[i];
        uint32_t S0 = rotr32(a, 2u) ^ rotr32(a, 13u) ^ rotr32(a, 22u);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t temp2 = S0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    ctx->state[0] += a;
    ctx->state[1] += b;
    ctx->state[2] += c;
    ctx->state[3] += d;
    ctx->state[4] += e;
    ctx->state[5] += f;
    ctx->state[6] += g;
    ctx->state[7] += h;
}

void sp_sha256_init(sp_sha256_ctx_t *ctx) {
    ctx->state[0] = 0x6a09e667u;
    ctx->state[1] = 0xbb67ae85u;
    ctx->state[2] = 0x3c6ef372u;
    ctx->state[3] = 0xa54ff53au;
    ctx->state[4] = 0x510e527fu;
    ctx->state[5] = 0x9b05688cu;
    ctx->state[6] = 0x1f83d9abu;
    ctx->state[7] = 0x5be0cd19u;
    ctx->bit_len = 0;
    ctx->block_len = 0;
}

void sp_sha256_update(sp_sha256_ctx_t *ctx, const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; i++) {
        ctx->block[ctx->block_len++] = data[i];
        if (ctx->block_len == 64u) {
            sha256_transform(ctx, ctx->block);
            ctx->bit_len += 512u;
            ctx->block_len = 0;
        }
    }
}

void sp_sha256_final(sp_sha256_ctx_t *ctx, uint8_t out_digest[32]) {
    size_t i = ctx->block_len;
    if (ctx->block_len < 56u) {
        ctx->block[i++] = 0x80u;
        while (i < 56u) {
            ctx->block[i++] = 0x00u;
        }
    } else {
        ctx->block[i++] = 0x80u;
        while (i < 64u) {
            ctx->block[i++] = 0x00u;
        }
        sha256_transform(ctx, ctx->block);
        memset(ctx->block, 0, 56u);
    }

    ctx->bit_len += (uint64_t)ctx->block_len * 8u;
    for (int j = 0; j < 8; j++) {
        ctx->block[63 - j] = (uint8_t)((ctx->bit_len >> (j * 8)) & 0xFFu);
    }
    sha256_transform(ctx, ctx->block);

    for (int j = 0; j < 8; j++) {
        out_digest[j * 4]     = (uint8_t)((ctx->state[j] >> 24) & 0xFFu);
        out_digest[j * 4 + 1] = (uint8_t)((ctx->state[j] >> 16) & 0xFFu);
        out_digest[j * 4 + 2] = (uint8_t)((ctx->state[j] >> 8) & 0xFFu);
        out_digest[j * 4 + 3] = (uint8_t)(ctx->state[j] & 0xFFu);
    }
}

void sp_sha256_compute(const uint8_t *data, size_t len, uint8_t out_digest[32]) {
    sp_sha256_ctx_t ctx;
    sp_sha256_init(&ctx);
    if (len > 0 && data != NULL) {
        sp_sha256_update(&ctx, data, len);
    }
    sp_sha256_final(&ctx, out_digest);
}

void sp_bytes_to_hex(const uint8_t *bytes, size_t len, char *out_hex) {
    static const char HEX_DIGITS[] = "0123456789abcdef";
    for (size_t i = 0; i < len; i++) {
        uint8_t v = bytes[i];
        out_hex[i * 2]     = HEX_DIGITS[v >> 4];
        out_hex[i * 2 + 1] = HEX_DIGITS[v & 0x0Fu];
    }
    out_hex[len * 2] = '\0';
}

static int hex_nibble(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

int sp_hex_to_bytes(const char *hex, uint8_t *out_bytes, size_t max_out_len, size_t *out_len) {
    if (!hex || !out_bytes || !out_len) {
        return -1;
    }
    size_t n = 0;
    const char *p = hex;
    while (*p != '\0') {
        while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') {
            p++;
        }
        if (*p == '\0') {
            break;
        }
        int hi = hex_nibble(p[0]);
        int lo = (p[1] != '\0') ? hex_nibble(p[1]) : -1;
        if (hi < 0 || lo < 0 || n >= max_out_len) {
            return -1;
        }
        out_bytes[n++] = (uint8_t)((hi << 4) | lo);
        p += 2;
    }
    *out_len = n;
    return 0;
}

/* ==================== L1 帧编解码 ==================== */
size_t sp_frame_encode_into(
    uint8_t         version,
    sp_frame_type_t type,
    uint8_t         flags,
    uint16_t        session_id,
    uint8_t         channel_id,
    uint8_t         rwnd,
    uint32_t        seq,
    const uint8_t  *payload,
    uint16_t        payload_len,
    uint8_t        *dst,
    size_t          dst_cap) {
    size_t total_len = SP_HEADER_SIZE + (payload_len == 0 ? 0u : (size_t)payload_len + SP_TRAILER_CRC32_SIZE);
    if (!dst || dst_cap < total_len) {
        return 0;
    }
    if (payload_len > 0 && !payload) {
        return 0;
    }

    dst[0] = SP_MAGIC_0;
    dst[1] = SP_MAGIC_1;
    sp_write_u8(dst, 2, (uint8_t)(((version & 0x0Fu) << 4) | ((uint8_t)type & 0x0Fu)));
    sp_write_u8(dst, 3, flags);
    sp_write_u16_le(dst, 4, session_id);
    sp_write_u8(dst, 6, channel_id);
    sp_write_u8(dst, 7, rwnd);
    sp_write_u32_le(dst, 8, seq);
    sp_write_u16_le(dst, 12, payload_len);

    uint16_t hdr_crc = sp_crc16_ccitt_false(dst, 14u);
    sp_write_u16_le(dst, 14, hdr_crc);

    if (payload_len > 0) {
        memcpy(dst + SP_HEADER_SIZE, payload, payload_len);
        uint32_t payload_crc = sp_crc32_ieee(payload, payload_len);
        sp_write_u32_le(dst, SP_HEADER_SIZE + payload_len, payload_crc);
    }
    return total_len;
}

int sp_frame_decode_single(
    const uint8_t *data,
    size_t         len,
    uint16_t       max_payload,
    sp_frame_t    *out_frame) {
    if (!data || !out_frame || len < SP_HEADER_SIZE) {
        return -1;
    }
    if (data[0] != SP_MAGIC_0 || data[1] != SP_MAGIC_1) {
        return -1;
    }
    uint16_t expected_hdr_crc = sp_crc16_ccitt_false(data, 14u);
    uint16_t actual_hdr_crc = sp_read_u16_le(data, 14);
    if (expected_hdr_crc != actual_hdr_crc) {
        return -1;
    }

    uint8_t ver_type = sp_read_u8(data, 2);
    uint8_t version = (uint8_t)((ver_type >> 4) & 0x0Fu);
    uint8_t type_code = (uint8_t)(ver_type & 0x0Fu);
    if (version != SP_PROTOCOL_VERSION || !is_valid_frame_type(type_code)) {
        return -1;
    }

    uint8_t flags = sp_read_u8(data, 3);
    if ((flags & SP_FLAGS_RESERVED_MASK) != 0u) {
        return -1;
    }
    uint16_t payload_len = sp_read_u16_le(data, 12);
    if (payload_len > max_payload) {
        return -1;
    }

    size_t expected_len = SP_HEADER_SIZE + (payload_len == 0 ? 0u : (size_t)payload_len + SP_TRAILER_CRC32_SIZE);
    if (len != expected_len) {
        return -1;
    }

    if (payload_len > 0) {
        const uint8_t *payload_ptr = data + SP_HEADER_SIZE;
        uint32_t expected_crc32 = sp_crc32_ieee(payload_ptr, payload_len);
        uint32_t actual_crc32 = sp_read_u32_le(data, SP_HEADER_SIZE + payload_len);
        if (expected_crc32 != actual_crc32) {
            return -1;
        }
        out_frame->payload = payload_ptr;
    } else {
        out_frame->payload = NULL;
    }

    out_frame->version = version;
    out_frame->type = (sp_frame_type_t)type_code;
    out_frame->flags = flags;
    out_frame->session_id = sp_read_u16_le(data, 4);
    out_frame->channel_id = sp_read_u8(data, 6);
    out_frame->rwnd = sp_read_u8(data, 7);
    out_frame->seq = sp_read_u32_le(data, 8);
    out_frame->payload_len = payload_len;
    return 0;
}

/* ==================== L1 字节流重同步解析器 ==================== */
int sp_frame_parser_init(sp_frame_parser_t *parser, uint16_t max_frame_payload) {
    if (!parser || max_frame_payload == 0) {
        return -1;
    }
    memset(parser, 0, sizeof(*parser));
    parser->max_frame_payload = max_frame_payload;
    parser->cap = (size_t)max_frame_payload + 256u;
    if (parser->cap < 4096u) {
        parser->cap = 4096u;
    }
    parser->buffer = (uint8_t *)malloc(parser->cap);
    if (!parser->buffer) {
        return -1;
    }
    return 0;
}

void sp_frame_parser_destroy(sp_frame_parser_t *parser) {
    if (!parser) {
        return;
    }
    free(parser->buffer);
    parser->buffer = NULL;
    parser->cap = 0;
    parser->read_pos = 0;
    parser->write_pos = 0;
}

void sp_frame_parser_reset(sp_frame_parser_t *parser) {
    if (parser) {
        parser->read_pos = 0;
        parser->write_pos = 0;
    }
}

static size_t parser_available(const sp_frame_parser_t *p) {
    return p->write_pos - p->read_pos;
}

static void parser_compact(sp_frame_parser_t *p) {
    size_t rem = parser_available(p);
    if (rem > 0 && p->read_pos > 0) {
        memmove(p->buffer, p->buffer + p->read_pos, rem);
    }
    p->read_pos = 0;
    p->write_pos = rem;
}

static void parser_drop(sp_frame_parser_t *p, size_t n) {
    p->read_pos += n;
    p->resync_bytes_dropped += n;
}

static bool parser_seek_magic(sp_frame_parser_t *p) {
    while (parser_available(p) >= 2u) {
        if (p->buffer[p->read_pos] == SP_MAGIC_0 && p->buffer[p->read_pos + 1] == SP_MAGIC_1) {
            return true;
        }
        parser_drop(p, 1u);
    }
    if (parser_available(p) == 1u && p->buffer[p->read_pos] != SP_MAGIC_0) {
        parser_drop(p, 1u);
    }
    return false;
}

int sp_frame_parser_feed(
    sp_frame_parser_t *parser,
    const uint8_t     *chunk,
    size_t             len,
    sp_on_frame_fn     on_frame,
    void              *user_ctx) {
    if (!parser || !on_frame) {
        return -1;
    }
    if (len == 0 || !chunk) {
        return 0;
    }

    if (parser->write_pos + len > parser->cap) {
        parser_compact(parser);
        if (parser->write_pos + len > parser->cap) {
            size_t new_cap = parser->cap * 2u;
            if (new_cap < parser->write_pos + len) {
                new_cap = parser->write_pos + len;
            }
            uint8_t *nb = (uint8_t *)realloc(parser->buffer, new_cap);
            if (!nb) {
                return -1;
            }
            parser->buffer = nb;
            parser->cap = new_cap;
        }
    }
    memcpy(parser->buffer + parser->write_pos, chunk, len);
    parser->write_pos += len;

    while (parser_seek_magic(parser)) {
        if (parser_available(parser) < SP_HEADER_SIZE) {
            break;
        }
        const uint8_t *hdr = parser->buffer + parser->read_pos;

        /* 1. 优先校验 16B 帧头 CRC16 */
        uint16_t expected_hdr_crc = sp_crc16_ccitt_false(hdr, 14u);
        uint16_t actual_hdr_crc = sp_read_u16_le(hdr, 14);
        if (expected_hdr_crc != actual_hdr_crc) {
            parser->header_crc_errors++;
            parser_drop(parser, 1u);
            continue;
        }

        /* 2. 校验版本、类型、保留位与 Payload Len 上限 */
        uint8_t ver_type = sp_read_u8(hdr, 2);
        uint8_t version = (uint8_t)((ver_type >> 4) & 0x0Fu);
        uint8_t type_code = (uint8_t)(ver_type & 0x0Fu);
        uint8_t flags = sp_read_u8(hdr, 3);
        uint16_t payload_len = sp_read_u16_le(hdr, 12);

        if (version != SP_PROTOCOL_VERSION
                || !is_valid_frame_type(type_code)
                || (flags & SP_FLAGS_RESERVED_MASK) != 0u
                || payload_len > parser->max_frame_payload) {
            parser->invalid_header_errors++;
            parser_drop(parser, 1u);
            continue;
        }

        /* 3. 等待整帧到达 */
        size_t frame_len = SP_HEADER_SIZE + (payload_len == 0 ? 0u : (size_t)payload_len + SP_TRAILER_CRC32_SIZE);
        if (parser_available(parser) < frame_len) {
            break;
        }

        const uint8_t *payload_ptr = NULL;
        if (payload_len > 0) {
            payload_ptr = hdr + SP_HEADER_SIZE;
            uint32_t expected_crc32 = sp_crc32_ieee(payload_ptr, payload_len);
            uint32_t actual_crc32 = sp_read_u32_le(payload_ptr, payload_len);
            if (expected_crc32 != actual_crc32) {
                parser->payload_crc_errors++;
                parser_drop(parser, 2u);
                continue;
            }
        }

        sp_frame_t frame;
        frame.version = version;
        frame.type = (sp_frame_type_t)type_code;
        frame.flags = flags;
        frame.session_id = sp_read_u16_le(hdr, 4);
        frame.channel_id = sp_read_u8(hdr, 6);
        frame.rwnd = sp_read_u8(hdr, 7);
        frame.seq = sp_read_u32_le(hdr, 8);
        frame.payload_len = payload_len;
        frame.payload = payload_ptr;

        parser->read_pos += frame_len;
        parser->frames_decoded++;
        on_frame(&frame, user_ctx);
    }

    if (parser->read_pos == parser->write_pos) {
        parser->read_pos = 0;
        parser->write_pos = 0;
    } else if (parser->read_pos >= parser->cap / 2u) {
        parser_compact(parser);
    }
    return 0;
}

/* ==================== 握手与 ACK 载荷 ==================== */
size_t sp_handshake_encode(const sp_handshake_payload_t *hs, uint8_t out_buf[SP_HANDSHAKE_PAYLOAD_SIZE]) {
    sp_write_u16_le(out_buf, 0, hs->max_payload);
    sp_write_u8(out_buf, 2, (uint8_t)hs->transport_mode);
    sp_write_u8(out_buf, 3, hs->max_wnd);
    sp_write_u32_le(out_buf, 4, hs->features);
    sp_write_u32_le(out_buf, 8, hs->echo_ts);
    return SP_HANDSHAKE_PAYLOAD_SIZE;
}

int sp_handshake_decode(const uint8_t *buf, size_t len, sp_handshake_payload_t *out_hs) {
    if (!buf || !out_hs || len != SP_HANDSHAKE_PAYLOAD_SIZE) {
        return -1;
    }
    uint8_t mode_code = sp_read_u8(buf, 2);
    if (mode_code > (uint8_t)SP_MODE_TCP_LIGHT) {
        return -1;
    }
    out_hs->max_payload = sp_read_u16_le(buf, 0);
    out_hs->transport_mode = (sp_transport_mode_t)mode_code;
    out_hs->max_wnd = sp_read_u8(buf, 3);
    out_hs->features = sp_read_u32_le(buf, 4);
    out_hs->echo_ts = sp_read_u32_le(buf, 8);
    return 0;
}

size_t sp_ack_encode(const sp_ack_payload_t *ack, uint8_t out_buf[12]) {
    if (ack->sack_bitmap == 0ULL && !ack->has_echo_ts) {
        return 0;
    }
    sp_write_u64_le(out_buf, 0, ack->sack_bitmap);
    if (!ack->has_echo_ts) {
        return 8u;
    }
    sp_write_u32_le(out_buf, 8, ack->echo_ts);
    return 12u;
}

int sp_ack_decode(const uint8_t *buf, size_t len, sp_ack_payload_t *out_ack) {
    if (!out_ack) {
        return -1;
    }
    if (len == 0) {
        out_ack->sack_bitmap = 0ULL;
        out_ack->has_echo_ts = false;
        out_ack->echo_ts = 0;
        return 0;
    }
    if (!buf) {
        return -1;
    }
    if (len == 8u) {
        out_ack->sack_bitmap = sp_read_u64_le(buf, 0);
        out_ack->has_echo_ts = false;
        out_ack->echo_ts = 0;
        return 0;
    }
    if (len == 12u) {
        out_ack->sack_bitmap = sp_read_u64_le(buf, 0);
        out_ack->has_echo_ts = true;
        out_ack->echo_ts = sp_read_u32_le(buf, 8);
        return 0;
    }
    return -1;
}
