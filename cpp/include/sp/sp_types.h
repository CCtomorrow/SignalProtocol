#ifndef SP_TYPES_H
#define SP_TYPES_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ==================== L1 线格式常量 ==================== */
#define SP_MAGIC_0                  ((uint8_t)0xAA)
#define SP_MAGIC_1                  ((uint8_t)0x55)
#define SP_PROTOCOL_VERSION         ((uint8_t)0x01)

#define SP_HEADER_SIZE              16u
#define SP_TRAILER_CRC32_SIZE       4u

#define SP_CH_CONTROL               0u
#define SP_CH_MESSAGE               1u
#define SP_CH_FILE                  2u
#define SP_CHANNEL_COUNT            3u

#define SP_FLAG_RELIABLE            ((uint8_t)0x01)
#define SP_FLAG_FRAG_START          ((uint8_t)0x02)
#define SP_FLAG_FRAG_END            ((uint8_t)0x04)
#define SP_FLAG_ACK_NOW             ((uint8_t)0x08)
#define SP_FLAGS_RESERVED_MASK      ((uint8_t)0xF0)

#define SP_DEFAULT_HID_MAX_FRAME    1024u
#define SP_DEFAULT_HID_MAX_PAYLOAD  1004u
#define SP_DEFAULT_BT_MAX_FRAME     990u
#define SP_DEFAULT_BT_MAX_PAYLOAD   970u
#define SP_DEFAULT_UDP_MAX_FRAME    1200u
#define SP_DEFAULT_UDP_MAX_PAYLOAD  1180u
#define SP_DEFAULT_TCP_MAX_PAYLOAD  4096u

#define SP_ABSOLUTE_MAX_PAYLOAD     16384u
#define SP_MAX_FRAME_SIZE           (SP_HEADER_SIZE + SP_ABSOLUTE_MAX_PAYLOAD + SP_TRAILER_CRC32_SIZE)

#define SP_HANDSHAKE_PAYLOAD_SIZE   12u
#define SP_FEATURE_L4_RPC           0x01u
#define SP_FEATURE_L4_FILE          0x02u
#define SP_DEFAULT_FEATURES         (SP_FEATURE_L4_RPC | SP_FEATURE_L4_FILE)

#define SP_L4_HEADER_SIZE           8u

/* ==================== 统一日志回调 ==================== */
typedef enum {
    SP_LOG_TRACE = 0,
    SP_LOG_DEBUG = 1,
    SP_LOG_INFO  = 2,
    SP_LOG_WARN  = 3,
    SP_LOG_ERROR = 4,
    SP_LOG_OFF   = 5
} sp_log_level_t;

typedef void (*sp_logger_fn)(sp_log_level_t level, const char *tag, const char *message, void *user_ctx);

/* ==================== 帧与状态枚举 ==================== */
typedef enum {
    SP_FRAME_DATA    = 0x1,
    SP_FRAME_ACK     = 0x2,
    SP_FRAME_PING    = 0x3,
    SP_FRAME_PONG    = 0x4,
    SP_FRAME_SYN     = 0x5,
    SP_FRAME_SYN_ACK = 0x6,
    SP_FRAME_RST     = 0x7,
    SP_FRAME_FIN     = 0x8,
    SP_FRAME_FIN_ACK = 0x9
} sp_frame_type_t;

typedef enum {
    SP_MODE_FULL_ARQ  = 0,
    SP_MODE_TCP_LIGHT = 1
} sp_transport_mode_t;

typedef enum {
    SP_STATE_CLOSED       = 0,
    SP_STATE_SYN_SENT     = 1,
    SP_STATE_ESTABLISHED  = 2,
    SP_STATE_CLOSED_ERROR = 3
} sp_session_state_t;

typedef enum {
    SP_L4_REQ         = 0x01,
    SP_L4_RESP        = 0x02,
    SP_L4_PUSH        = 0x03,
    SP_L4_FILE_OFFER  = 0x10,
    SP_L4_FILE_RESUME = 0x11,
    SP_L4_CHUNK_CHECK = 0x12,
    SP_L4_CHUNK_ACK   = 0x13,
    SP_L4_FILE_FINISH = 0x14,
    SP_L4_FILE_DONE   = 0x15,
    SP_L4_FILE_DATA   = 0x16
} sp_l4_msg_type_t;

typedef enum {
    SP_L4_OK           = 0x00,
    SP_L4_UNKNOWN_CMD  = 0x01,
    SP_L4_INVALID_ARG  = 0x02,
    SP_L4_BUSY         = 0x03,
    SP_L4_TIMEOUT      = 0x04,
    SP_L4_INTERNAL_ERR = 0x05,
    SP_L4_RETRY        = 0x06,
    SP_L4_HASH_ERR     = 0x07,
    SP_L4_ABORT        = 0x08
} sp_l4_status_t;

/* ==================== 链路配置 Profile ==================== */
typedef struct {
    const char          *name;
    uint16_t             max_payload;
    sp_transport_mode_t  transport_mode;
    uint8_t              max_window;
    uint32_t             initial_rto_ms;
    uint32_t             min_rto_ms;
    uint32_t             max_rto_ms;
    uint16_t             max_retries;
    uint16_t             delayed_ack_count;
    uint32_t             delayed_ack_ms;
    uint32_t             zero_window_probe_ms;
    uint32_t             heartbeat_interval_ms;
    uint32_t             heartbeat_timeout_ms;
    uint32_t             handshake_retry_ms;
    uint32_t             handshake_timeout_ms;
    uint32_t             max_msg_size;
} sp_link_profile_t;

sp_link_profile_t sp_link_profile_udp(void);
sp_link_profile_t sp_link_profile_tcp(void);
sp_link_profile_t sp_link_profile_bluetooth(void);
sp_link_profile_t sp_link_profile_usb_hid(void);
sp_link_profile_t sp_link_profile_serial(void);

/* ==================== L1 帧只读视图 ==================== */
typedef struct {
    uint8_t         version;
    sp_frame_type_t type;
    uint8_t         flags;
    uint16_t        session_id;
    uint8_t         channel_id;
    uint8_t         rwnd;
    uint32_t        seq;
    uint16_t        payload_len;
    const uint8_t  *payload;
} sp_frame_t;

typedef struct {
    uint16_t            max_payload;
    sp_transport_mode_t transport_mode;
    uint8_t             max_wnd;
    uint32_t            features;
    uint32_t            echo_ts;
} sp_handshake_payload_t;

typedef struct {
    uint64_t sack_bitmap;
    bool     has_echo_ts;
    uint32_t echo_ts;
} sp_ack_payload_t;

#ifdef __cplusplus
}
#endif

#endif /* SP_TYPES_H */
