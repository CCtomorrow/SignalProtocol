#ifndef SP_ENDPOINT_H
#define SP_ENDPOINT_H

#include "sp_engine.h"

#ifdef __cplusplus
extern "C" {
#endif

#define SP_MAX_PENDING_RPCS  64u
#define SP_MAX_RPC_HANDLERS  64u

/* ==================== L4 应用消息结构 ==================== */
typedef struct {
    sp_l4_msg_type_t msg_type;
    uint8_t          status;
    uint16_t         cmd_id;
    uint32_t         req_id;
    const uint8_t   *body;
    size_t           body_len;
} sp_l4_message_t;

int sp_l4_encode_into(const sp_l4_message_t *msg, uint8_t *out_buf, size_t out_cap, size_t *out_len);
int sp_l4_decode(const uint8_t *raw, size_t len, sp_l4_message_t *out_msg);

/* ==================== 文件存储接口（对应 C 函数指针表，彻底解耦磁盘/Flash） ==================== */
typedef struct sp_file_read_handle {
    void *ctx;
    const char *(*file_name)(void *ctx);
    uint64_t    (*total_size)(void *ctx);
    const uint8_t *(*sha256)(void *ctx);
    int         (*read_at)(void *ctx, uint64_t offset, uint8_t *dst, size_t len);
    void        (*close)(void *ctx);
} sp_file_read_handle_t;

typedef struct sp_file_write_store {
    void *ctx;
    int (*open_or_resume)(void *ctx, const char *file_name, const uint8_t sha256[32], uint64_t total_size, uint32_t chunk_size, uint32_t *out_resume_chunk);
    int (*write_at)(void *ctx, uint64_t offset, const uint8_t *data, size_t len);
    int (*flush_and_crc32)(void *ctx, uint64_t offset, uint32_t len, uint32_t *out_crc32);
    int (*commit_chunk)(void *ctx, uint32_t next_chunk_idx);
    int (*verify_and_finalize)(void *ctx, uint64_t expected_size, const uint8_t expected_sha256[32], bool *out_ok);
    uint32_t (*committed_next_chunk_idx)(void *ctx);
    void (*close_active)(void *ctx);
} sp_file_write_store_t;

/* ==================== 端点回调接口 ==================== */
typedef struct {
    uint32_t transfer_id;
    uint64_t total_bytes;
    uint32_t resumed_from_chunk;
    uint32_t retried_chunks;
    char     sha256_hex[65];
} sp_file_transfer_result_t;

typedef int (*sp_rpc_handler_fn)(
    uint16_t       cmd_id,
    const uint8_t *req_body,
    size_t         req_len,
    uint8_t       *out_status,
    uint8_t       *out_resp_buf,
    size_t         resp_cap,
    size_t        *out_resp_len,
    void          *user_ctx);

typedef struct {
    void (*on_connected)(uint16_t session_id, void *user_ctx);
    void (*on_closed)(const char *reason, void *user_ctx);
    void (*on_rpc_response)(uint32_t req_id, uint8_t status, uint16_t cmd_id, const uint8_t *body, size_t body_len, void *user_ctx);
    void (*on_push)(uint16_t cmd_id, const uint8_t *body, size_t body_len, void *user_ctx);
    void (*on_file_send_complete)(uint32_t transfer_id, int err_code, const sp_file_transfer_result_t *result, void *user_ctx);
    void (*on_file_receive_complete)(uint32_t transfer_id, const char *file_name, uint64_t total_bytes, const char *sha256_hex, void *user_ctx);
} sp_endpoint_listener_t;

typedef struct {
    bool     active;
    uint32_t req_id;
    uint16_t cmd_id;
    uint64_t deadline_ms;
} sp_pending_rpc_t;

typedef struct {
    bool              active;
    uint16_t          cmd_id;
    sp_rpc_handler_fn handler;
    void             *user_ctx;
} sp_rpc_handler_entry_t;

typedef enum {
    SP_FSEND_IDLE        = 0,
    SP_FSEND_WAIT_RESUME = 1,
    SP_FSEND_SENDING     = 2,
    SP_FSEND_WAIT_DONE   = 3
} sp_file_send_state_t;

typedef struct {
    sp_file_send_state_t   state;
    uint32_t               transfer_id;
    sp_file_read_handle_t *read_handle;
    uint64_t               total_size;
    uint32_t               chunk_size;
    uint32_t               total_chunks;
    char                   sha256_hex[65];
    uint8_t               *read_buf;
    size_t                 read_buf_cap;

    uint32_t               current_chunk_idx;
    uint32_t               current_chunk_offset;
    uint32_t               current_chunk_crc;
    uint64_t               awaiting_ack_mask;
    uint32_t               awaiting_ack_base;
    uint32_t               awaiting_ack_count;

    uint32_t               resumed_from_chunk;
    uint32_t               retried_chunks;
} sp_file_sender_t;

typedef struct {
    sp_file_write_store_t *write_store;
    bool                   active;
    uint32_t               transfer_id;
    uint64_t               total_size;
    uint32_t               chunk_size;
    uint8_t                expected_sha256[32];
    char                   expected_sha256_hex[65];
    char                   file_name[260];
} sp_file_receiver_t;

typedef struct {
    sp_engine_t            engine;
    sp_logger_fn           logger;
    void                  *logger_ctx;
    sp_endpoint_listener_t listener;
    void                  *listener_ctx;

    sp_pending_rpc_t       pending_rpcs[SP_MAX_PENDING_RPCS];
    sp_rpc_handler_entry_t handlers[SP_MAX_RPC_HANDLERS];

    sp_file_sender_t       file_sender;
    sp_file_receiver_t     file_receiver;

    uint32_t               next_req_id;
    uint32_t               next_transfer_id;
} sp_endpoint_t;

int  sp_endpoint_init(sp_endpoint_t *ep, const sp_link_profile_t *profile, sp_logger_fn logger, void *logger_ctx);
void sp_endpoint_destroy(sp_endpoint_t *ep);
void sp_endpoint_set_listener(sp_endpoint_t *ep, const sp_endpoint_listener_t *listener, void *user_ctx);
void sp_endpoint_set_file_write_store(sp_endpoint_t *ep, sp_file_write_store_t *store);

int  sp_endpoint_connect(sp_endpoint_t *ep, uint64_t now_ms);
int  sp_endpoint_connect_with_sid(sp_endpoint_t *ep, uint16_t session_id, uint64_t now_ms);
int  sp_endpoint_feed_bytes(sp_endpoint_t *ep, const uint8_t *bytes, size_t len, uint64_t now_ms);
void sp_endpoint_tick(sp_endpoint_t *ep, uint64_t now_ms);
size_t sp_endpoint_poll_transmit(sp_endpoint_t *ep, uint8_t *out_buf, size_t out_cap, uint64_t now_ms);
void sp_endpoint_close(sp_endpoint_t *ep, uint64_t now_ms);

int  sp_endpoint_register_handler(sp_endpoint_t *ep, uint16_t cmd_id, sp_rpc_handler_fn handler, void *user_ctx);
int  sp_endpoint_send_request(
    sp_endpoint_t *ep,
    uint8_t        channel_id,
    uint16_t       cmd_id,
    const uint8_t *body,
    size_t         body_len,
    uint32_t       timeout_ms,
    uint64_t       now_ms,
    uint32_t      *out_req_id);
int  sp_endpoint_push(
    sp_endpoint_t *ep,
    uint8_t        channel_id,
    uint16_t       cmd_id,
    const uint8_t *body,
    size_t         body_len,
    bool           reliable,
    uint64_t       now_ms);
int  sp_endpoint_send_file(
    sp_endpoint_t         *ep,
    sp_file_read_handle_t *handle,
    uint32_t               chunk_size,
    uint64_t               now_ms,
    uint32_t              *out_transfer_id);

uint32_t sp_endpoint_committed_file_chunk(const sp_endpoint_t *ep);

#ifdef __cplusplus
}
#endif

#endif /* SP_ENDPOINT_H */
