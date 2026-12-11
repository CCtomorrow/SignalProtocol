#ifndef SP_FRAME_H
#define SP_FRAME_H

#include "sp_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ==================== 集中式小端字节编解码与 32 位序号回绕比较 ==================== */
static inline uint8_t sp_read_u8(const uint8_t *buf, size_t off) {
    return buf[off];
}

static inline void sp_write_u8(uint8_t *buf, size_t off, uint8_t v) {
    buf[off] = v;
}

static inline uint16_t sp_read_u16_le(const uint8_t *buf, size_t off) {
    return (uint16_t)((uint16_t)buf[off] | ((uint16_t)buf[off + 1] << 8));
}

static inline void sp_write_u16_le(uint8_t *buf, size_t off, uint16_t v) {
    buf[off] = (uint8_t)(v & 0xFFu);
    buf[off + 1] = (uint8_t)((v >> 8) & 0xFFu);
}

static inline uint32_t sp_read_u32_le(const uint8_t *buf, size_t off) {
    return (uint32_t)buf[off]
         | ((uint32_t)buf[off + 1] << 8)
         | ((uint32_t)buf[off + 2] << 16)
         | ((uint32_t)buf[off + 3] << 24);
}

static inline void sp_write_u32_le(uint8_t *buf, size_t off, uint32_t v) {
    buf[off] = (uint8_t)(v & 0xFFu);
    buf[off + 1] = (uint8_t)((v >> 8) & 0xFFu);
    buf[off + 2] = (uint8_t)((v >> 16) & 0xFFu);
    buf[off + 3] = (uint8_t)((v >> 24) & 0xFFu);
}

static inline uint64_t sp_read_u64_le(const uint8_t *buf, size_t off) {
    uint64_t v = 0;
    for (size_t i = 0; i < 8; i++) {
        v |= ((uint64_t)buf[off + i]) << (i * 8u);
    }
    return v;
}

static inline void sp_write_u64_le(uint8_t *buf, size_t off, uint64_t v) {
    for (size_t i = 0; i < 8; i++) {
        buf[off + i] = (uint8_t)((v >> (i * 8u)) & 0xFFu);
    }
}

static inline int32_t sp_seq_diff(uint32_t a, uint32_t b) {
    return (int32_t)(a - b);
}

static inline bool sp_seq_lt(uint32_t a, uint32_t b) {
    return (int32_t)(a - b) < 0;
}

static inline bool sp_seq_le(uint32_t a, uint32_t b) {
    return (int32_t)(a - b) <= 0;
}

static inline bool sp_seq_gt(uint32_t a, uint32_t b) {
    return (int32_t)(a - b) > 0;
}

static inline bool sp_seq_ge(uint32_t a, uint32_t b) {
    return (int32_t)(a - b) >= 0;
}

/* ==================== 校验与摘要算法 ==================== */
uint16_t sp_crc16_ccitt_false(const uint8_t *data, size_t len);
uint32_t sp_crc32_update(uint32_t running_crc, const uint8_t *data, size_t len);
uint32_t sp_crc32_ieee(const uint8_t *data, size_t len);

typedef struct {
    uint32_t state[8];
    uint64_t bit_len;
    uint8_t  block[64];
    size_t   block_len;
} sp_sha256_ctx_t;

void sp_sha256_init(sp_sha256_ctx_t *ctx);
void sp_sha256_update(sp_sha256_ctx_t *ctx, const uint8_t *data, size_t len);
void sp_sha256_final(sp_sha256_ctx_t *ctx, uint8_t out_digest[32]);
void sp_sha256_compute(const uint8_t *data, size_t len, uint8_t out_digest[32]);
void sp_bytes_to_hex(const uint8_t *bytes, size_t len, char *out_hex);
int  sp_hex_to_bytes(const char *hex, uint8_t *out_bytes, size_t max_out_len, size_t *out_len);

/* ==================== L1 帧编解码与字节流重同步解析器 ==================== */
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
    size_t          dst_cap);

int sp_frame_decode_single(
    const uint8_t *data,
    size_t         len,
    uint16_t       max_payload,
    sp_frame_t    *out_frame);

typedef void (*sp_on_frame_fn)(const sp_frame_t *frame, void *user_ctx);

typedef struct {
    uint16_t max_frame_payload;
    uint8_t *buffer;
    size_t   cap;
    size_t   read_pos;
    size_t   write_pos;
    uint64_t frames_decoded;
    uint64_t header_crc_errors;
    uint64_t payload_crc_errors;
    uint64_t invalid_header_errors;
    uint64_t resync_bytes_dropped;
} sp_frame_parser_t;

int  sp_frame_parser_init(sp_frame_parser_t *parser, uint16_t max_frame_payload);
void sp_frame_parser_destroy(sp_frame_parser_t *parser);
void sp_frame_parser_reset(sp_frame_parser_t *parser);
int  sp_frame_parser_feed(
    sp_frame_parser_t *parser,
    const uint8_t     *chunk,
    size_t             len,
    sp_on_frame_fn     on_frame,
    void              *user_ctx);

/* 握手与 ACK 载荷辅助编解码 */
size_t sp_handshake_encode(const sp_handshake_payload_t *hs, uint8_t out_buf[SP_HANDSHAKE_PAYLOAD_SIZE]);
int    sp_handshake_decode(const uint8_t *buf, size_t len, sp_handshake_payload_t *out_hs);
size_t sp_ack_encode(const sp_ack_payload_t *ack, uint8_t out_buf[12]);
int    sp_ack_decode(const uint8_t *buf, size_t len, sp_ack_payload_t *out_ack);

#ifdef __cplusplus
}
#endif

#endif /* SP_FRAME_H */
