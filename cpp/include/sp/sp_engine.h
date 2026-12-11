#ifndef SP_ENGINE_H
#define SP_ENGINE_H

#include "sp_frame.h"

#ifdef __cplusplus
extern "C" {
#endif

#define SP_RING_SIZE        64u
#define SP_RING_MASK        63u
#define SP_CTRL_QUEUE_CAP   128u

/* ==================== 动态 RTT 估算器 ==================== */
typedef struct {
    uint32_t initial_rto_ms;
    uint32_t min_rto_ms;
    uint32_t max_rto_ms;
    bool     initialized;
    double   srtt_ms;
    double   rttvar_ms;
    uint32_t rto_ms;
} sp_rtt_t;

void sp_rtt_init(sp_rtt_t *rtt, uint32_t initial_rto_ms, uint32_t min_rto_ms, uint32_t max_rto_ms);
void sp_rtt_reset(sp_rtt_t *rtt);
void sp_rtt_update(sp_rtt_t *rtt, uint64_t sample_ms);

/* ==================== L3 单通道长消息重组器 ==================== */
typedef struct {
    uint8_t       channel_id;
    bool          active;
    uint8_t      *buffer;
    uint32_t      expected_total_len;
    uint32_t      received_bytes;
    sp_logger_fn  logger;
    void         *logger_ctx;
} sp_reassembler_t;

/* ==================== L2 通道 64 槽位环形 ARQ 状态机 ==================== */
typedef struct {
    bool     active;
    uint32_t seq;
    uint8_t  flags;
    uint8_t *payload;
    uint16_t payload_len;
    uint64_t first_sent_ms;
    uint64_t rto_at_ms;
    uint16_t retries;
    bool     fast_retx_done;
    bool     retx_pending;
} sp_send_slot_t;

typedef struct {
    bool     active;
    uint32_t seq;
    uint8_t  flags;
    uint8_t *payload;
    uint16_t payload_len;
} sp_recv_slot_t;

typedef struct sp_slice_node {
    uint8_t               flags;
    uint16_t              len;
    uint8_t              *data;
    struct sp_slice_node *next;
} sp_slice_node_t;

typedef struct {
    sp_slice_node_t *head;
    sp_slice_node_t *tail;
    size_t           count;
} sp_slice_queue_t;

typedef struct {
    uint8_t                  channel_id;
    const sp_link_profile_t *profile;
    sp_rtt_t                *rtt;
    sp_logger_fn             logger;
    void                    *logger_ctx;
    sp_reassembler_t         reassembler;

    sp_send_slot_t           send_ring[SP_RING_SIZE];
    sp_recv_slot_t           recv_ring[SP_RING_SIZE];
    sp_slice_queue_t         send_queue;
    sp_slice_queue_t         unreliable_queue;

    uint32_t                 next_seq;
    uint32_t                 snd_una;
    uint32_t                 in_flight_count;

    uint32_t                 rcv_nxt;
    uint32_t                 reorder_count;
    uint8_t                  peer_rwnd;
    bool                     receive_paused;

    bool                     ack_immediate;
    uint16_t                 unacked_in_order;
    uint64_t                 first_unacked_ms;
    uint64_t                 last_zero_probe_ms;

    uint64_t                 frames_sent;
    uint64_t                 frames_retransmitted;
    uint64_t                 fast_retransmits;
    uint64_t                 duplicate_frames_received;
} sp_arq_channel_t;

/* ==================== Sans-I/O 协议核心引擎（拉式 poll_transmit） ==================== */
typedef void (*sp_on_message_fn)(uint8_t channel_id, const uint8_t *msg, size_t len, uint64_t now_ms, void *user_ctx);
typedef void (*sp_on_connected_fn)(uint16_t session_id, void *user_ctx);
typedef void (*sp_on_closed_fn)(const char *reason, void *user_ctx);

typedef struct {
    sp_frame_type_t type;
    uint8_t         flags;
    uint16_t        session_id;
    uint8_t         channel_id;
    uint8_t         rwnd;
    uint32_t        seq;
    uint16_t        payload_len;
    uint8_t         payload[SP_HANDSHAKE_PAYLOAD_SIZE];
} sp_ctrl_frame_t;

typedef struct sp_pending_msg_node {
    uint8_t                     channel_id;
    bool                        reliable;
    bool                        ack_now;
    uint8_t                    *data;
    size_t                      len;
    struct sp_pending_msg_node *next;
} sp_pending_msg_node_t;

typedef struct {
    sp_link_profile_t      profile;
    sp_logger_fn           logger;
    void                  *logger_ctx;
    sp_frame_parser_t      parser;
    sp_rtt_t               rtt;
    sp_arq_channel_t       channels[SP_CHANNEL_COUNT];

    sp_ctrl_frame_t        ctrl_queue[SP_CTRL_QUEUE_CAP];
    size_t                 ctrl_head;
    size_t                 ctrl_tail;
    size_t                 ctrl_count;

    sp_pending_msg_node_t *pre_connect_head;
    sp_pending_msg_node_t *pre_connect_tail;

    sp_on_message_fn       on_message;
    sp_on_connected_fn     on_connected;
    sp_on_closed_fn        on_closed;
    void                  *callback_ctx;

    sp_session_state_t     state;
    uint16_t               session_id;
    uint16_t               negotiated_max_payload;
    sp_transport_mode_t    negotiated_mode;
    uint8_t                negotiated_max_wnd;

    uint64_t               handshake_start_ms;
    uint64_t               last_syn_sent_ms;
    uint64_t               last_rx_ms;
    uint64_t               last_ping_sent_ms;
    uint64_t               last_peer_activity_ms;
    uint32_t               ping_seq;
} sp_engine_t;

int  sp_engine_init(sp_engine_t *engine, const sp_link_profile_t *profile, sp_logger_fn logger, void *logger_ctx);
void sp_engine_destroy(sp_engine_t *engine);
void sp_engine_set_callbacks(
    sp_engine_t       *engine,
    sp_on_message_fn   on_message,
    sp_on_connected_fn on_connected,
    sp_on_closed_fn    on_closed,
    void              *user_ctx);

int  sp_engine_connect(sp_engine_t *engine, uint64_t now_ms);
int  sp_engine_connect_with_sid(sp_engine_t *engine, uint16_t session_id, uint64_t now_ms);
int  sp_engine_send_message(
    sp_engine_t   *engine,
    uint8_t        channel_id,
    const uint8_t *msg,
    size_t         len,
    bool           reliable,
    bool           ack_now,
    uint64_t       now_ms);
int  sp_engine_feed_bytes(sp_engine_t *engine, const uint8_t *bytes, size_t len, uint64_t now_ms);
void sp_engine_tick(sp_engine_t *engine, uint64_t now_ms);
void sp_engine_close(sp_engine_t *engine, uint64_t now_ms);

/**
 * 拉式发送出口：按 控制帧 > ACK > Ch0 > Ch1 > Ch2 优先级直接编码写入 out_buf，无帧可发返回 0。
 */
size_t sp_engine_poll_transmit(sp_engine_t *engine, uint8_t *out_buf, size_t out_cap, uint64_t now_ms);

void sp_engine_set_receive_paused(sp_engine_t *engine, uint8_t channel_id, bool paused);

#ifdef __cplusplus
}
#endif

#endif /* SP_ENGINE_H */
