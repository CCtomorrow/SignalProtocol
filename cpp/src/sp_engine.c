#include "sp/sp_engine.h"

#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ==================== 日志辅助 ==================== */
static void engine_log(
    sp_logger_fn   logger,
    void          *ctx,
    sp_log_level_t level,
    const char    *tag,
    const char    *fmt,
    ...) {
    if (!logger) {
        return;
    }
    char msg[256];
    va_list args;
    va_start(args, fmt);
    vsnprintf(msg, sizeof(msg), fmt, args);
    va_end(args);
    logger(level, tag, msg, ctx);
}

/* ==================== 链路配置 Profile 预设 ==================== */
sp_link_profile_t sp_link_profile_udp(void) {
    sp_link_profile_t p = {
        "UDP",
        SP_DEFAULT_UDP_MAX_PAYLOAD,
        SP_MODE_FULL_ARQ,
        64u,
        120u,
        50u,
        3000u,
        12u,
        4u,
        15u,
        80u,
        3000u,
        12000u,
        150u,
        5000u,
        16u * 1024u * 1024u
    };
    return p;
}

sp_link_profile_t sp_link_profile_tcp(void) {
    sp_link_profile_t p = {
        "TCP",
        SP_DEFAULT_TCP_MAX_PAYLOAD,
        SP_MODE_TCP_LIGHT,
        128u,
        200u,
        50u,
        3000u,
        10u,
        1u,
        0u,
        100u,
        3000u,
        12000u,
        200u,
        5000u,
        16u * 1024u * 1024u
    };
    return p;
}

sp_link_profile_t sp_link_profile_bluetooth(void) {
    sp_link_profile_t p = {
        "Bluetooth-SPP",
        SP_DEFAULT_BT_MAX_PAYLOAD,
        SP_MODE_FULL_ARQ,
        64u,
        180u,
        80u,
        2000u,
        12u,
        6u,
        20u,
        120u,
        4000u,
        15000u,
        200u,
        6000u,
        16u * 1024u * 1024u
    };
    return p;
}

sp_link_profile_t sp_link_profile_usb_hid(void) {
    sp_link_profile_t p = {
        "USB-HID",
        SP_DEFAULT_HID_MAX_PAYLOAD,
        SP_MODE_FULL_ARQ,
        64u,
        60u,
        30u,
        500u,
        12u,
        4u,
        10u,
        60u,
        3000u,
        10000u,
        100u,
        4000u,
        16u * 1024u * 1024u
    };
    return p;
}

sp_link_profile_t sp_link_profile_serial(void) {
    sp_link_profile_t p = {
        "UART",
        512u,
        SP_MODE_FULL_ARQ,
        32u,
        80u,
        30u,
        500u,
        12u,
        4u,
        12u,
        80u,
        3000u,
        10000u,
        120u,
        5000u,
        16u * 1024u * 1024u
    };
    return p;
}

/* ==================== 动态 RTT 估算器 ==================== */
static uint32_t clamp_u32(uint32_t val, uint32_t lo, uint32_t hi) {
    if (val < lo) return lo;
    if (val > hi) return hi;
    return val;
}

void sp_rtt_init(sp_rtt_t *rtt, uint32_t initial_rto_ms, uint32_t min_rto_ms, uint32_t max_rto_ms) {
    rtt->initial_rto_ms = initial_rto_ms;
    rtt->min_rto_ms = min_rto_ms;
    rtt->max_rto_ms = max_rto_ms;
    sp_rtt_reset(rtt);
}

void sp_rtt_reset(sp_rtt_t *rtt) {
    rtt->initialized = false;
    rtt->srtt_ms = 0.0;
    rtt->rttvar_ms = 0.0;
    rtt->rto_ms = clamp_u32(rtt->initial_rto_ms, rtt->min_rto_ms, rtt->max_rto_ms);
}

void sp_rtt_update(sp_rtt_t *rtt, uint64_t sample_ms) {
    double s = (double)(sample_ms == 0 ? 1ULL : sample_ms);
    if (!rtt->initialized) {
        rtt->srtt_ms = s;
        rtt->rttvar_ms = s / 2.0;
        rtt->initialized = true;
    } else {
        double err = s - rtt->srtt_ms;
        rtt->srtt_ms += 0.125 * err;
        rtt->rttvar_ms += 0.25 * (fabs(err) - rtt->rttvar_ms);
    }
    double var_term = 4.0 * rtt->rttvar_ms;
    double half_min = (double)rtt->min_rto_ms / 2.0;
    double raw = rtt->srtt_ms + (var_term > half_min ? var_term : half_min);
    long computed = (long)(raw + 0.5);
    if (computed < 0) computed = 0;
    rtt->rto_ms = clamp_u32((uint32_t)computed, rtt->min_rto_ms, rtt->max_rto_ms);
}

/* ==================== L3 分片与重组 ==================== */
static void slice_queue_clear(sp_slice_queue_t *q) {
    sp_slice_node_t *cur = q->head;
    while (cur) {
        sp_slice_node_t *next = cur->next;
        free(cur->data);
        free(cur);
        cur = next;
    }
    q->head = NULL;
    q->tail = NULL;
    q->count = 0;
}

static int slice_queue_push(sp_slice_queue_t *q, uint8_t flags, const uint8_t *data, uint16_t len, const uint8_t *prefix4) {
    sp_slice_node_t *node = (sp_slice_node_t *)malloc(sizeof(sp_slice_node_t));
    if (!node) {
        return -1;
    }
    uint16_t total = (uint16_t)(len + (prefix4 ? 4u : 0u));
    uint8_t *buf = NULL;
    if (total > 0) {
        buf = (uint8_t *)malloc(total);
        if (!buf) {
            free(node);
            return -1;
        }
        if (prefix4) {
            memcpy(buf, prefix4, 4u);
            if (len > 0 && data) {
                memcpy(buf + 4u, data, len);
            }
        } else if (len > 0 && data) {
            memcpy(buf, data, len);
        }
    }
    node->flags = flags;
    node->len = total;
    node->data = buf;
    node->next = NULL;

    if (!q->tail) {
        q->head = node;
        q->tail = node;
    } else {
        q->tail->next = node;
        q->tail = node;
    }
    q->count++;
    return 0;
}

static sp_slice_node_t *slice_queue_pop(sp_slice_queue_t *q) {
    sp_slice_node_t *node = q->head;
    if (!node) {
        return NULL;
    }
    q->head = node->next;
    if (!q->head) {
        q->tail = NULL;
    }
    q->count--;
    node->next = NULL;
    return node;
}

static void reassembler_reset(sp_reassembler_t *r) {
    free(r->buffer);
    r->buffer = NULL;
    r->active = false;
    r->expected_total_len = 0;
    r->received_bytes = 0;
}

static void reassembler_accept(
    sp_reassembler_t *r,
    bool              reliable,
    bool              start,
    bool              end,
    const uint8_t    *payload,
    uint16_t          payload_len,
    uint32_t          max_msg_size,
    uint64_t          now_ms,
    sp_on_message_fn  on_message,
    void             *user_ctx) {
    if (!reliable) {
        if (!start || !end) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u 收到非法的不可靠分片帧，已丢弃", r->channel_id);
            return;
        }
        on_message(r->channel_id, payload, payload_len, now_ms, user_ctx);
        return;
    }

    if (start && end) {
        if (r->active) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u 未收完前条长消息即收到单帧消息，重置旧缓冲", r->channel_id);
            reassembler_reset(r);
        }
        on_message(r->channel_id, payload, payload_len, now_ms, user_ctx);
        return;
    }

    if (start) {
        if (r->active) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u 未结束前条长消息即收到新首帧，丢弃旧缓冲", r->channel_id);
            reassembler_reset(r);
        }
        if (payload_len < 4u || !payload) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u 多帧首帧长度不足 4 字节", r->channel_id);
            return;
        }
        uint32_t total_len = sp_read_u32_le(payload, 0);
        if (total_len == 0 || total_len > max_msg_size) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u total_len 非法或超限: %u", r->channel_id, total_len);
            return;
        }
        uint32_t data_len = (uint32_t)(payload_len - 4u);
        if (data_len > total_len) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u 首帧数据长度超过 total_len", r->channel_id);
            return;
        }
        r->buffer = (uint8_t *)malloc(total_len);
        if (!r->buffer) {
            return;
        }
        if (data_len > 0) {
            memcpy(r->buffer, payload + 4u, data_len);
        }
        r->expected_total_len = total_len;
        r->received_bytes = data_len;
        r->active = true;
        return;
    }

    if (!r->active) {
        engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                   "通道 %u 收到孤立非首分片帧，已丢弃", r->channel_id);
        return;
    }
    if (r->received_bytes + (uint32_t)payload_len > r->expected_total_len) {
        engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                   "通道 %u 分片总长度超出声明 total_len，重置重组", r->channel_id);
        reassembler_reset(r);
        return;
    }
    if (payload_len > 0 && payload) {
        memcpy(r->buffer + r->received_bytes, payload, payload_len);
    }
    r->received_bytes += payload_len;

    if (end) {
        if (r->received_bytes != r->expected_total_len) {
            engine_log(r->logger, r->logger_ctx, SP_LOG_WARN, "L3",
                       "通道 %u 尾帧校验长度不匹配: got=%u, expected=%u",
                       r->channel_id, r->received_bytes, r->expected_total_len);
            reassembler_reset(r);
            return;
        }
        uint8_t *completed = r->buffer;
        uint32_t total = r->expected_total_len;
        r->buffer = NULL;
        r->active = false;
        r->expected_total_len = 0;
        r->received_bytes = 0;

        on_message(r->channel_id, completed, total, now_ms, user_ctx);
        free(completed);
    }
}

/* ==================== L2 环形通道 ARQ 状态机 ==================== */
static void arq_channel_init(
    sp_arq_channel_t        *ch,
    uint8_t                  ch_id,
    const sp_link_profile_t *profile,
    sp_rtt_t                *rtt,
    sp_logger_fn             logger,
    void                    *logger_ctx,
    uint8_t                  initial_peer_rwnd) {
    memset(ch, 0, sizeof(*ch));
    ch->channel_id = ch_id;
    ch->profile = profile;
    ch->rtt = rtt;
    ch->logger = logger;
    ch->logger_ctx = logger_ctx;
    ch->peer_rwnd = initial_peer_rwnd;
    ch->reassembler.channel_id = ch_id;
    ch->reassembler.logger = logger;
    ch->reassembler.logger_ctx = logger_ctx;
}

static void arq_channel_reset(sp_arq_channel_t *ch, uint8_t initial_peer_rwnd) {
    slice_queue_clear(&ch->send_queue);
    slice_queue_clear(&ch->unreliable_queue);
    for (size_t i = 0; i < SP_RING_SIZE; i++) {
        free(ch->send_ring[i].payload);
        memset(&ch->send_ring[i], 0, sizeof(sp_send_slot_t));
        free(ch->recv_ring[i].payload);
        memset(&ch->recv_ring[i], 0, sizeof(sp_recv_slot_t));
    }
    reassembler_reset(&ch->reassembler);
    ch->next_seq = 0;
    ch->snd_una = 0;
    ch->in_flight_count = 0;
    ch->rcv_nxt = 0;
    ch->reorder_count = 0;
    ch->peer_rwnd = initial_peer_rwnd;
    ch->receive_paused = false;
    ch->ack_immediate = false;
    ch->unacked_in_order = 0;
    ch->first_unacked_ms = 0;
    ch->last_zero_probe_ms = 0;
}

static void arq_channel_destroy(sp_arq_channel_t *ch) {
    arq_channel_reset(ch, 0);
}

static uint8_t arq_available_local_rwnd(const sp_arq_channel_t *ch, uint8_t local_max_wnd) {
    if (ch->receive_paused || ch->reorder_count >= local_max_wnd) {
        return 0u;
    }
    uint32_t avail = (uint32_t)local_max_wnd - ch->reorder_count;
    return avail > 255u ? 255u : (uint8_t)avail;
}

static bool arq_is_blocked_zero_window(const sp_arq_channel_t *ch, sp_transport_mode_t mode) {
    return mode == SP_MODE_FULL_ARQ
        && ch->peer_rwnd == 0u
        && (ch->send_queue.count > 0 || ch->in_flight_count > 0);
}

static size_t arq_poll_next_outbound_into(
    sp_arq_channel_t    *ch,
    uint16_t             session_id,
    uint8_t              local_max_wnd,
    uint8_t              effective_max_wnd,
    sp_transport_mode_t  mode,
    uint64_t             now_ms,
    uint8_t             *out_buf,
    size_t               out_cap) {
    uint8_t local_rwnd = arq_available_local_rwnd(ch, local_max_wnd);

    /* 1. 优先扫描环形窗口内待重传的帧 */
    if (mode == SP_MODE_FULL_ARQ && ch->in_flight_count > 0) {
        int32_t span = sp_seq_diff(ch->next_seq, ch->snd_una);
        for (int32_t off = 0; off < span; off++) {
            uint32_t seq = ch->snd_una + (uint32_t)off;
            sp_send_slot_t *slot = &ch->send_ring[seq & SP_RING_MASK];
            if (slot->active && slot->seq == seq && slot->retx_pending) {
                slot->retx_pending = false;
                ch->frames_retransmitted++;
                return sp_frame_encode_into(
                    SP_PROTOCOL_VERSION,
                    SP_FRAME_DATA,
                    (uint8_t)(slot->flags | SP_FLAG_ACK_NOW),
                    session_id,
                    ch->channel_id,
                    local_rwnd,
                    slot->seq,
                    slot->payload,
                    slot->payload_len,
                    out_buf,
                    out_cap);
            }
        }
    }

    /* 2. 不可靠 QoS 0 帧不占用可靠序号空间，也不受滑动窗口限制 */
    sp_slice_node_t *unrel = slice_queue_pop(&ch->unreliable_queue);
    if (unrel) {
        ch->frames_sent++;
        size_t n = sp_frame_encode_into(
            SP_PROTOCOL_VERSION,
            SP_FRAME_DATA,
            unrel->flags,
            session_id,
            ch->channel_id,
            local_rwnd,
            0u,
            unrel->data,
            unrel->len,
            out_buf,
            out_cap);
        free(unrel->data);
        free(unrel);
        return n;
    }

    /* 3. 发送队列中的可靠帧 */
    if (ch->send_queue.count == 0) {
        return 0;
    }
    if (mode == SP_MODE_TCP_LIGHT) {
        sp_slice_node_t *slice = slice_queue_pop(&ch->send_queue);
        uint32_t seq = ch->next_seq++;
        ch->frames_sent++;
        size_t n = sp_frame_encode_into(
            SP_PROTOCOL_VERSION,
            SP_FRAME_DATA,
            slice->flags,
            session_id,
            ch->channel_id,
            local_rwnd,
            seq,
            slice->data,
            slice->len,
            out_buf,
            out_cap);
        free(slice->data);
        free(slice);
        return n;
    }

    uint32_t wnd_limit = effective_max_wnd < ch->peer_rwnd ? effective_max_wnd : ch->peer_rwnd;
    if (wnd_limit > SP_RING_SIZE) wnd_limit = SP_RING_SIZE;
    if (sp_seq_diff(ch->next_seq, ch->snd_una) >= (int32_t)wnd_limit) {
        return 0;
    }

    sp_slice_node_t *slice = slice_queue_pop(&ch->send_queue);
    uint32_t seq = ch->next_seq++;
    sp_send_slot_t *slot = &ch->send_ring[seq & SP_RING_MASK];
    free(slot->payload);
    slot->active = true;
    slot->seq = seq;
    slot->flags = slice->flags;
    slot->payload = slice->data; /* 转移所有权，零多余拷贝 */
    slot->payload_len = slice->len;
    slot->first_sent_ms = now_ms;
    slot->rto_at_ms = now_ms + ch->rtt->rto_ms;
    slot->retries = 0;
    slot->fast_retx_done = false;
    slot->retx_pending = false;
    free(slice);

    ch->in_flight_count++;
    ch->frames_sent++;
    return sp_frame_encode_into(
        SP_PROTOCOL_VERSION,
        SP_FRAME_DATA,
        slot->flags,
        session_id,
        ch->channel_id,
        local_rwnd,
        seq,
        slot->payload,
        slot->payload_len,
        out_buf,
        out_cap);
}

static void arq_deliver_and_advance(
    sp_arq_channel_t *ch,
    bool              reliable,
    bool              start,
    bool              end,
    const uint8_t    *payload,
    uint16_t          payload_len,
    uint64_t          now_ms,
    sp_on_message_fn  on_message,
    void             *user_ctx) {
    ch->rcv_nxt++;
    reassembler_accept(
        &ch->reassembler,
        reliable,
        start,
        end,
        payload,
        payload_len,
        ch->profile->max_msg_size,
        now_ms,
        on_message,
        user_ctx);
}

static void arq_on_data_received(
    sp_arq_channel_t    *ch,
    const sp_frame_t    *frame,
    sp_transport_mode_t  mode,
    uint8_t              local_max_wnd,
    uint64_t             now_ms,
    sp_on_message_fn     on_message,
    void                *user_ctx) {
    ch->peer_rwnd = frame->rwnd;

    bool reliable = (frame->flags & SP_FLAG_RELIABLE) != 0u;
    bool start = (frame->flags & SP_FLAG_FRAG_START) != 0u;
    bool end = (frame->flags & SP_FLAG_FRAG_END) != 0u;
    bool ack_now = (frame->flags & SP_FLAG_ACK_NOW) != 0u;

    if (!reliable) {
        reassembler_accept(
            &ch->reassembler,
            false,
            start,
            end,
            frame->payload,
            frame->payload_len,
            ch->profile->max_msg_size,
            now_ms,
            on_message,
            user_ctx);
        return;
    }

    uint32_t seq = frame->seq;
    if (mode == SP_MODE_TCP_LIGHT) {
        if (sp_seq_lt(seq, ch->rcv_nxt)) {
            ch->duplicate_frames_received++;
            return;
        }
        ch->rcv_nxt = seq + 1u;
        reassembler_accept(
            &ch->reassembler,
            true,
            start,
            end,
            frame->payload,
            frame->payload_len,
            ch->profile->max_msg_size,
            now_ms,
            on_message,
            user_ctx);
        return;
    }

    if (ch->receive_paused) {
        ch->ack_immediate = true;
        return;
    }

    if (sp_seq_lt(seq, ch->rcv_nxt)) {
        ch->duplicate_frames_received++;
        ch->ack_immediate = true;
        return;
    }

    if (seq == ch->rcv_nxt) {
        arq_deliver_and_advance(ch, true, start, end, frame->payload, frame->payload_len, now_ms, on_message, user_ctx);
        while (true) {
            sp_recv_slot_t *buf = &ch->recv_ring[ch->rcv_nxt & SP_RING_MASK];
            if (!buf->active || buf->seq != ch->rcv_nxt) {
                break;
            }
            uint8_t *p = buf->payload;
            uint16_t plen = buf->payload_len;
            uint8_t bflags = buf->flags;
            buf->active = false;
            buf->payload = NULL;
            buf->payload_len = 0;
            ch->reorder_count--;

            arq_deliver_and_advance(
                ch,
                true,
                (bflags & SP_FLAG_FRAG_START) != 0u,
                (bflags & SP_FLAG_FRAG_END) != 0u,
                p,
                plen,
                now_ms,
                on_message,
                user_ctx);
            free(p);
        }

        uint16_t delayed_thr = (ch->channel_id == SP_CH_FILE) ? ch->profile->delayed_ack_count : 1u;
        bool must_immediate = (ch->channel_id == SP_CH_CONTROL)
                           || ack_now
                           || (ch->reorder_count > 0)
                           || (delayed_thr <= 1u);
        if (must_immediate) {
            ch->ack_immediate = true;
            ch->unacked_in_order = 0;
        } else {
            if (ch->unacked_in_order == 0) {
                ch->first_unacked_ms = now_ms;
            }
            ch->unacked_in_order++;
            if (ch->unacked_in_order >= delayed_thr) {
                ch->ack_immediate = true;
                ch->unacked_in_order = 0;
            }
        }
        return;
    }

    int32_t diff = sp_seq_diff(seq, ch->rcv_nxt);
    if (diff > 0 && diff <= (int32_t)local_max_wnd && (uint32_t)diff < SP_RING_SIZE) {
        sp_recv_slot_t *slot = &ch->recv_ring[seq & SP_RING_MASK];
        if (slot->active && slot->seq == seq) {
            ch->duplicate_frames_received++;
        } else {
            free(slot->payload);
            slot->payload = NULL;
            if (frame->payload_len > 0) {
                slot->payload = (uint8_t *)malloc(frame->payload_len);
                if (!slot->payload) {
                    return;
                }
                memcpy(slot->payload, frame->payload, frame->payload_len);
            }
            slot->active = true;
            slot->seq = seq;
            slot->flags = frame->flags;
            slot->payload_len = frame->payload_len;
            ch->reorder_count++;
        }
        ch->ack_immediate = true;
    } else {
        engine_log(ch->logger, ch->logger_ctx, SP_LOG_WARN, "L2",
                   "通道 %u 收到超窗乱序帧 seq=%u, rcvNxt=%u", ch->channel_id, seq, ch->rcv_nxt);
        ch->ack_immediate = true;
    }
}

static void arq_on_ack_received(
    sp_arq_channel_t       *ch,
    uint32_t                ack_seq,
    uint8_t                 peer_rwnd,
    const sp_ack_payload_t *ack_payload,
    uint64_t                now_ms) {
    ch->peer_rwnd = peer_rwnd;

    /* 1. 累积确认：推进 snd_una 到 ack_seq */
    while (sp_seq_lt(ch->snd_una, ack_seq)) {
        sp_send_slot_t *slot = &ch->send_ring[ch->snd_una & SP_RING_MASK];
        if (slot->active && slot->seq == ch->snd_una) {
            if (slot->retries == 0) {
                sp_rtt_update(ch->rtt, now_ms - slot->first_sent_ms);
            }
            free(slot->payload);
            slot->payload = NULL;
            slot->active = false;
            slot->retx_pending = false;
            ch->in_flight_count--;
        }
        ch->snd_una++;
    }

    if (ack_payload->sack_bitmap == 0ULL || ch->in_flight_count == 0) {
        return;
    }

    /* 2. 选择性确认：清除 SACK 位图中已到达槽位 */
    for (uint32_t bit = 0; bit < 64u; bit++) {
        if ((ack_payload->sack_bitmap & (1ULL << bit)) != 0ULL) {
            uint32_t sacked_seq = ack_seq + 1u + bit;
            sp_send_slot_t *slot = &ch->send_ring[sacked_seq & SP_RING_MASK];
            if (slot->active && slot->seq == sacked_seq) {
                free(slot->payload);
                slot->payload = NULL;
                slot->active = false;
                slot->retx_pending = false;
                ch->in_flight_count--;
            }
        }
    }
    if (ch->in_flight_count == 0) {
        return;
    }

    /* 3. 单趟倒序扫描：在途空洞后方已有 >= 2 个更高序号已 SACK 则立即重传 */
    int32_t span = sp_seq_diff(ch->next_seq, ch->snd_una);
    uint32_t sacked_above = 0;
    for (int32_t off = span - 1; off >= 0; off--) {
        uint32_t seq = ch->snd_una + (uint32_t)off;
        sp_send_slot_t *slot = &ch->send_ring[seq & SP_RING_MASK];
        if (!slot->active || slot->seq != seq) {
            sacked_above++;
        } else if (sacked_above >= 2u && !slot->fast_retx_done) {
            slot->fast_retx_done = true;
            slot->retx_pending = true;
            slot->retries++;
            slot->rto_at_ms = now_ms + ch->rtt->rto_ms;
            ch->fast_retransmits++;
        }
    }
}

static bool arq_check_timeouts(sp_arq_channel_t *ch, uint64_t now_ms, char *err_buf, size_t err_cap) {
    if (ch->profile->transport_mode == SP_MODE_TCP_LIGHT) {
        return true;
    }
    if (ch->unacked_in_order > 0 && (now_ms - ch->first_unacked_ms) >= ch->profile->delayed_ack_ms) {
        ch->ack_immediate = true;
        ch->unacked_in_order = 0;
    }
    if (ch->in_flight_count == 0) {
        return true;
    }

    int32_t span = sp_seq_diff(ch->next_seq, ch->snd_una);
    if (ch->peer_rwnd == 0u) {
        for (int32_t off = 0; off < span; off++) {
            uint32_t seq = ch->snd_una + (uint32_t)off;
            sp_send_slot_t *oldest = &ch->send_ring[seq & SP_RING_MASK];
            if (oldest->active && oldest->seq == seq) {
                if (now_ms >= oldest->rto_at_ms) {
                    uint32_t shift = oldest->retries < 4u ? oldest->retries : 4u;
                    uint32_t backoff = ch->rtt->rto_ms << shift;
                    if (backoff > ch->profile->max_rto_ms) backoff = ch->profile->max_rto_ms;
                    if (backoff < ch->profile->zero_window_probe_ms) backoff = ch->profile->zero_window_probe_ms;
                    oldest->rto_at_ms = now_ms + backoff;
                    oldest->retx_pending = true;
                }
                break;
            }
        }
        return true;
    }

    for (int32_t off = 0; off < span; off++) {
        uint32_t seq = ch->snd_una + (uint32_t)off;
        sp_send_slot_t *slot = &ch->send_ring[seq & SP_RING_MASK];
        if (slot->active && slot->seq == seq && now_ms >= slot->rto_at_ms) {
            slot->retries++;
            if (slot->retries > ch->profile->max_retries) {
                snprintf(err_buf, err_cap, "通道 %u 帧 seq=%u 重传超限(%u次)",
                         ch->channel_id, slot->seq, ch->profile->max_retries);
                return false;
            }
            uint32_t shift = (slot->retries - 1u) < 5u ? (slot->retries - 1u) : 5u;
            uint32_t backoff = ch->rtt->rto_ms << shift;
            if (backoff > ch->profile->max_rto_ms) backoff = ch->profile->max_rto_ms;
            slot->rto_at_ms = now_ms + backoff;
            slot->retx_pending = true;
        }
    }
    return true;
}

static bool arq_should_emit_ack(const sp_arq_channel_t *ch, uint64_t now_ms) {
    if (ch->ack_immediate) {
        return true;
    }
    return ch->unacked_in_order > 0 && (now_ms - ch->first_unacked_ms) >= ch->profile->delayed_ack_ms;
}

static size_t arq_build_ack_into(
    sp_arq_channel_t *ch,
    uint16_t          session_id,
    uint8_t           local_max_wnd,
    uint8_t          *out_buf,
    size_t            out_cap) {
    ch->ack_immediate = false;
    ch->unacked_in_order = 0;

    uint64_t bitmap = 0ULL;
    if (ch->reorder_count > 0) {
        for (uint32_t bit = 0; bit < 63u; bit++) {
            uint32_t seq = ch->rcv_nxt + 1u + bit;
            const sp_recv_slot_t *slot = &ch->recv_ring[seq & SP_RING_MASK];
            if (slot->active && slot->seq == seq) {
                bitmap |= (1ULL << bit);
            }
        }
    }

    uint8_t ack_buf[8];
    uint16_t payload_len = 0u;
    if (bitmap != 0ULL) {
        sp_write_u64_le(ack_buf, 0, bitmap);
        payload_len = 8u;
    }
    return sp_frame_encode_into(
        SP_PROTOCOL_VERSION,
        SP_FRAME_ACK,
        0u,
        session_id,
        ch->channel_id,
        arq_available_local_rwnd(ch, local_max_wnd),
        ch->rcv_nxt,
        ack_buf,
        payload_len,
        out_buf,
        out_cap);
}

/* ==================== Sans-I/O 协议核心引擎 ==================== */
static uint8_t cap_window(uint8_t wnd, sp_transport_mode_t mode) {
    uint8_t cap = (mode == SP_MODE_FULL_ARQ) ? (uint8_t)SP_RING_SIZE : 255u;
    if (wnd < 1u) return 1u;
    return wnd > cap ? cap : wnd;
}

static void ctrl_push(sp_engine_t *e, const sp_ctrl_frame_t *cf) {
    if (e->ctrl_count >= SP_CTRL_QUEUE_CAP) {
        return;
    }
    e->ctrl_queue[e->ctrl_tail] = *cf;
    e->ctrl_tail = (e->ctrl_tail + 1u) % SP_CTRL_QUEUE_CAP;
    e->ctrl_count++;
}

static bool ctrl_pop(sp_engine_t *e, sp_ctrl_frame_t *out_cf) {
    if (e->ctrl_count == 0) {
        return false;
    }
    *out_cf = e->ctrl_queue[e->ctrl_head];
    e->ctrl_head = (e->ctrl_head + 1u) % SP_CTRL_QUEUE_CAP;
    e->ctrl_count--;
    return true;
}

static void pre_connect_clear(sp_engine_t *e) {
    sp_pending_msg_node_t *cur = e->pre_connect_head;
    while (cur) {
        sp_pending_msg_node_t *next = cur->next;
        free(cur->data);
        free(cur);
        cur = next;
    }
    e->pre_connect_head = NULL;
    e->pre_connect_tail = NULL;
}

static void engine_reset_all_channels(sp_engine_t *e) {
    e->ctrl_head = 0;
    e->ctrl_tail = 0;
    e->ctrl_count = 0;
    sp_rtt_reset(&e->rtt);
    for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
        arq_channel_reset(&e->channels[ch], e->negotiated_max_wnd);
    }
}

static void engine_fail_session(sp_engine_t *e, const char *reason) {
    if (e->state == SP_STATE_CLOSED_ERROR || e->state == SP_STATE_CLOSED) {
        return;
    }
    e->state = SP_STATE_CLOSED_ERROR;
    pre_connect_clear(e);
    engine_log(e->logger, e->logger_ctx, SP_LOG_WARN, "L2", "会话异常断开: %s", reason);
    if (e->on_closed) {
        e->on_closed(reason, e->callback_ctx);
    }
}

static int engine_enqueue_fragmented(sp_engine_t *e, uint8_t channel_id, const uint8_t *msg, size_t len, bool reliable, bool ack_now) {
    sp_arq_channel_t *ch = &e->channels[channel_id];
    uint16_t max_payload = e->negotiated_max_payload;
    uint8_t ack_flag = ack_now ? SP_FLAG_ACK_NOW : 0u;

    if (!reliable) {
        if (len > max_payload) {
            return -1;
        }
        uint8_t flags = (uint8_t)(SP_FLAG_FRAG_START | SP_FLAG_FRAG_END | ack_flag);
        return slice_queue_push(&ch->unreliable_queue, flags, msg, (uint16_t)len, NULL);
    }

    if (len <= max_payload) {
        uint8_t flags = (uint8_t)(SP_FLAG_RELIABLE | SP_FLAG_FRAG_START | SP_FLAG_FRAG_END | ack_flag);
        return slice_queue_push(&ch->send_queue, flags, msg, (uint16_t)len, NULL);
    }

    uint16_t first_cap = (uint16_t)(max_payload - 4u);
    uint16_t first_data = (len < first_cap) ? (uint16_t)len : first_cap;
    uint8_t total_le[4];
    sp_write_u32_le(total_le, 0, (uint32_t)len);
    if (slice_queue_push(&ch->send_queue, (uint8_t)(SP_FLAG_RELIABLE | SP_FLAG_FRAG_START), msg, first_data, total_le) != 0) {
        return -1;
    }

    size_t offset = first_data;
    while (offset < len) {
        size_t rem = len - offset;
        uint16_t chunk_len = (rem > max_payload) ? max_payload : (uint16_t)rem;
        bool is_last = (offset + chunk_len) >= len;
        uint8_t flags = (uint8_t)(SP_FLAG_RELIABLE | (is_last ? (SP_FLAG_FRAG_END | ack_flag) : 0u));
        if (slice_queue_push(&ch->send_queue, flags, msg + offset, chunk_len, NULL) != 0) {
            return -1;
        }
        offset += chunk_len;
    }
    return 0;
}

static void engine_enqueue_syn(sp_engine_t *e, uint64_t now_ms) {
    sp_handshake_payload_t hs;
    hs.max_payload = e->profile.max_payload;
    hs.transport_mode = e->profile.transport_mode;
    hs.max_wnd = e->profile.max_window;
    hs.features = SP_DEFAULT_FEATURES;
    hs.echo_ts = (uint32_t)(now_ms & 0xFFFFFFFFu);

    sp_ctrl_frame_t cf;
    memset(&cf, 0, sizeof(cf));
    cf.type = SP_FRAME_SYN;
    cf.flags = SP_FLAG_ACK_NOW;
    cf.session_id = e->session_id;
    cf.channel_id = SP_CH_CONTROL;
    cf.rwnd = e->profile.max_window;
    cf.seq = 0;
    cf.payload_len = (uint16_t)sp_handshake_encode(&hs, cf.payload);
    ctrl_push(e, &cf);
}

static void engine_enqueue_ping(sp_engine_t *e, uint8_t ch_id, uint64_t now_ms) {
    sp_ctrl_frame_t cf;
    memset(&cf, 0, sizeof(cf));
    cf.type = SP_FRAME_PING;
    cf.flags = SP_FLAG_ACK_NOW;
    cf.session_id = e->session_id;
    cf.channel_id = ch_id;
    cf.rwnd = arq_available_local_rwnd(&e->channels[ch_id], e->negotiated_max_wnd);
    cf.seq = e->ping_seq++;
    cf.payload_len = 4u;
    sp_write_u32_le(cf.payload, 0, (uint32_t)(now_ms & 0xFFFFFFFFu));
    ctrl_push(e, &cf);
}

static void engine_apply_negotiated(sp_engine_t *e, const sp_handshake_payload_t *remote) {
    uint16_t min_payload = e->profile.max_payload < remote->max_payload ? e->profile.max_payload : remote->max_payload;
    e->negotiated_max_payload = min_payload < 64u ? 64u : min_payload;
    e->negotiated_mode = (e->profile.transport_mode == SP_MODE_FULL_ARQ || remote->transport_mode == SP_MODE_FULL_ARQ)
        ? SP_MODE_FULL_ARQ
        : SP_MODE_TCP_LIGHT;
    uint8_t min_wnd = e->profile.max_window < remote->max_wnd ? e->profile.max_window : remote->max_wnd;
    e->negotiated_max_wnd = cap_window(min_wnd, e->negotiated_mode);
}

static void engine_handle_syn(sp_engine_t *e, const sp_frame_t *frame, uint64_t now_ms) {
    if (frame->session_id == 0) {
        engine_log(e->logger, e->logger_ctx, SP_LOG_WARN, "L2", "收到非法 Session ID=0 的 SYN");
        return;
    }
    sp_handshake_payload_t remote;
    if (sp_handshake_decode(frame->payload, frame->payload_len, &remote) != 0) {
        return;
    }
    bool same_session = (e->state == SP_STATE_ESTABLISHED && e->session_id == frame->session_id);
    if (!same_session) {
        engine_apply_negotiated(e, &remote);
        e->session_id = frame->session_id;
        engine_reset_all_channels(e);
        e->state = SP_STATE_ESTABLISHED;
        e->last_rx_ms = now_ms;
        e->last_peer_activity_ms = now_ms;
        e->last_ping_sent_ms = now_ms;
        engine_log(e->logger, e->logger_ctx, SP_LOG_INFO, "L2",
                   "接受会话握手: sid=%u, mode=%u, maxPayload=%u, maxWnd=%u",
                   e->session_id, (unsigned)e->negotiated_mode, e->negotiated_max_payload, e->negotiated_max_wnd);
        if (e->on_connected) {
            e->on_connected(e->session_id, e->callback_ctx);
        }
    }

    sp_handshake_payload_t ack_hs;
    ack_hs.max_payload = e->negotiated_max_payload;
    ack_hs.transport_mode = e->negotiated_mode;
    ack_hs.max_wnd = e->negotiated_max_wnd;
    ack_hs.features = SP_DEFAULT_FEATURES;
    ack_hs.echo_ts = remote.echo_ts;

    sp_ctrl_frame_t cf;
    memset(&cf, 0, sizeof(cf));
    cf.type = SP_FRAME_SYN_ACK;
    cf.flags = SP_FLAG_ACK_NOW;
    cf.session_id = e->session_id;
    cf.channel_id = SP_CH_CONTROL;
    cf.rwnd = arq_available_local_rwnd(&e->channels[0], e->negotiated_max_wnd);
    cf.seq = 0;
    cf.payload_len = (uint16_t)sp_handshake_encode(&ack_hs, cf.payload);
    ctrl_push(e, &cf);
}

static void engine_handle_syn_ack(sp_engine_t *e, const sp_frame_t *frame, uint64_t now_ms) {
    if (frame->session_id != e->session_id) {
        return;
    }
    sp_handshake_payload_t remote;
    if (sp_handshake_decode(frame->payload, frame->payload_len, &remote) != 0) {
        return;
    }
    engine_apply_negotiated(e, &remote);
    uint32_t now32 = (uint32_t)(now_ms & 0xFFFFFFFFu);
    uint32_t rtt = now32 - remote.echo_ts;
    if (rtt < 60000u) {
        sp_rtt_update(&e->rtt, rtt);
    }
    e->state = SP_STATE_ESTABLISHED;
    e->last_rx_ms = now_ms;
    e->last_peer_activity_ms = now_ms;
    e->last_ping_sent_ms = now_ms;
    for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
        e->channels[ch].peer_rwnd = e->negotiated_max_wnd;
    }

    while (e->pre_connect_head) {
        sp_pending_msg_node_t *p = e->pre_connect_head;
        e->pre_connect_head = p->next;
        if (!e->pre_connect_head) e->pre_connect_tail = NULL;
        engine_enqueue_fragmented(e, p->channel_id, p->data, p->len, p->reliable, p->ack_now);
        free(p->data);
        free(p);
    }

    engine_log(e->logger, e->logger_ctx, SP_LOG_INFO, "L2",
               "会话握手成功: sid=%u, mode=%u, maxPayload=%u, maxWnd=%u",
               e->session_id, (unsigned)e->negotiated_mode, e->negotiated_max_payload, e->negotiated_max_wnd);
    if (e->on_connected) {
        e->on_connected(e->session_id, e->callback_ctx);
    }
}

typedef struct {
    sp_engine_t *engine;
    uint64_t     now_ms;
} frame_feed_ctx_t;

static void engine_on_frame(const sp_frame_t *frame, void *user_ctx) {
    frame_feed_ctx_t *fctx = (frame_feed_ctx_t *)user_ctx;
    sp_engine_t *e = fctx->engine;
    uint64_t now_ms = fctx->now_ms;

    e->last_rx_ms = now_ms;
    e->last_peer_activity_ms = now_ms;

    if (frame->type == SP_FRAME_SYN) {
        engine_handle_syn(e, frame, now_ms);
        return;
    }
    if (e->state == SP_STATE_SYN_SENT && frame->type == SP_FRAME_SYN_ACK) {
        engine_handle_syn_ack(e, frame, now_ms);
        return;
    }
    if (frame->type == SP_FRAME_RST) {
        if (e->state != SP_STATE_CLOSED && (frame->session_id == e->session_id || frame->session_id == 0)) {
            engine_fail_session(e, "收到对端 RST 会话复位");
        }
        return;
    }

    if (e->state != SP_STATE_ESTABLISHED || frame->session_id != e->session_id) {
        engine_log(e->logger, e->logger_ctx, SP_LOG_WARN, "L2",
                   "忽略未建连或旧会话帧: type=%u, incomingSid=%u, localSid=%u",
                   (unsigned)frame->type, frame->session_id, e->session_id);
        sp_ctrl_frame_t rst;
        memset(&rst, 0, sizeof(rst));
        rst.type = SP_FRAME_RST;
        rst.session_id = frame->session_id;
        rst.channel_id = SP_CH_CONTROL;
        ctrl_push(e, &rst);
        return;
    }

    uint8_t ch_id = frame->channel_id;
    if (ch_id >= SP_CHANNEL_COUNT) {
        return;
    }

    switch (frame->type) {
    case SP_FRAME_DATA:
        if (e->on_message) {
            arq_on_data_received(
                &e->channels[ch_id],
                frame,
                e->negotiated_mode,
                e->negotiated_max_wnd,
                now_ms,
                e->on_message,
                e->callback_ctx);
        }
        break;
    case SP_FRAME_ACK: {
        sp_ack_payload_t ack_p;
        if (sp_ack_decode(frame->payload, frame->payload_len, &ack_p) == 0) {
            arq_on_ack_received(&e->channels[ch_id], frame->seq, frame->rwnd, &ack_p, now_ms);
        }
        break;
    }
    case SP_FRAME_PING: {
        e->channels[ch_id].peer_rwnd = frame->rwnd;
        sp_ctrl_frame_t pong;
        memset(&pong, 0, sizeof(pong));
        pong.type = SP_FRAME_PONG;
        pong.session_id = e->session_id;
        pong.channel_id = ch_id;
        pong.rwnd = arq_available_local_rwnd(&e->channels[ch_id], e->negotiated_max_wnd);
        pong.seq = frame->seq;
        if (frame->payload_len <= sizeof(pong.payload)) {
            pong.payload_len = frame->payload_len;
            if (pong.payload_len > 0 && frame->payload) {
                memcpy(pong.payload, frame->payload, pong.payload_len);
            }
        }
        ctrl_push(e, &pong);
        break;
    }
    case SP_FRAME_PONG:
        e->channels[ch_id].peer_rwnd = frame->rwnd;
        if (frame->payload_len == 4u && frame->payload) {
            uint32_t sent_ts = sp_read_u32_le(frame->payload, 0);
            uint32_t rtt = (uint32_t)(now_ms & 0xFFFFFFFFu) - sent_ts;
            if (rtt < 60000u) {
                sp_rtt_update(&e->rtt, rtt);
            }
        }
        break;
    case SP_FRAME_FIN: {
        sp_ctrl_frame_t fin_ack;
        memset(&fin_ack, 0, sizeof(fin_ack));
        fin_ack.type = SP_FRAME_FIN_ACK;
        fin_ack.session_id = e->session_id;
        fin_ack.channel_id = SP_CH_CONTROL;
        ctrl_push(e, &fin_ack);
        e->state = SP_STATE_CLOSED;
        if (e->on_closed) {
            e->on_closed("对端请求断开会话", e->callback_ctx);
        }
        break;
    }
    case SP_FRAME_FIN_ACK:
        e->state = SP_STATE_CLOSED;
        break;
    default:
        break;
    }
}

int sp_engine_init(sp_engine_t *engine, const sp_link_profile_t *profile, sp_logger_fn logger, void *logger_ctx) {
    if (!engine || !profile) {
        return -1;
    }
    memset(engine, 0, sizeof(*engine));
    engine->profile = *profile;
    engine->logger = logger;
    engine->logger_ctx = logger_ctx;
    if (sp_frame_parser_init(&engine->parser, SP_ABSOLUTE_MAX_PAYLOAD) != 0) {
        return -1;
    }
    sp_rtt_init(&engine->rtt, profile->initial_rto_ms, profile->min_rto_ms, profile->max_rto_ms);
    engine->negotiated_max_payload = profile->max_payload;
    engine->negotiated_mode = profile->transport_mode;
    engine->negotiated_max_wnd = cap_window(profile->max_window, engine->negotiated_mode);
    for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
        arq_channel_init(&engine->channels[ch], ch, &engine->profile, &engine->rtt, logger, logger_ctx, engine->negotiated_max_wnd);
    }
    engine->state = SP_STATE_CLOSED;
    return 0;
}

void sp_engine_destroy(sp_engine_t *engine) {
    if (!engine) {
        return;
    }
    pre_connect_clear(engine);
    for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
        arq_channel_destroy(&engine->channels[ch]);
    }
    sp_frame_parser_destroy(&engine->parser);
}

void sp_engine_set_callbacks(
    sp_engine_t       *engine,
    sp_on_message_fn   on_message,
    sp_on_connected_fn on_connected,
    sp_on_closed_fn    on_closed,
    void              *user_ctx) {
    if (!engine) {
        return;
    }
    engine->on_message = on_message;
    engine->on_connected = on_connected;
    engine->on_closed = on_closed;
    engine->callback_ctx = user_ctx;
}

int sp_engine_connect(sp_engine_t *engine, uint64_t now_ms) {
    if (!engine) {
        return -1;
    }
    uint64_t x = now_ms ^ (uint64_t)(uintptr_t)engine ^ 0x9e3779b97f4a7c15ULL;
    x ^= x >> 30;
    x *= 0xbf58476d1ce4e5b9ULL;
    x ^= x >> 27;
    uint16_t sid = (uint16_t)(1u + (x % 65535u));
    return sp_engine_connect_with_sid(engine, sid, now_ms);
}

int sp_engine_connect_with_sid(sp_engine_t *engine, uint16_t session_id, uint64_t now_ms) {
    if (!engine || session_id == 0) {
        return -1;
    }
    engine_reset_all_channels(engine);
    engine->session_id = session_id;
    engine->state = SP_STATE_SYN_SENT;
    engine->handshake_start_ms = now_ms;
    engine->last_syn_sent_ms = now_ms;
    engine->last_rx_ms = now_ms;
    engine->last_peer_activity_ms = now_ms;
    engine_enqueue_syn(engine, now_ms);
    return 0;
}

int sp_engine_send_message(
    sp_engine_t   *engine,
    uint8_t        channel_id,
    const uint8_t *msg,
    size_t         len,
    bool           reliable,
    bool           ack_now,
    uint64_t       now_ms) {
    (void)now_ms;
    if (!engine || channel_id >= SP_CHANNEL_COUNT || len > engine->profile.max_msg_size) {
        return -1;
    }
    if (len > 0 && !msg) {
        return -1;
    }
    if (engine->state == SP_STATE_CLOSED || engine->state == SP_STATE_CLOSED_ERROR) {
        return -1;
    }
    if (engine->state == SP_STATE_SYN_SENT) {
        sp_pending_msg_node_t *node = (sp_pending_msg_node_t *)malloc(sizeof(sp_pending_msg_node_t));
        if (!node) {
            return -1;
        }
        node->data = len > 0 ? (uint8_t *)malloc(len) : NULL;
        if (len > 0 && !node->data) {
            free(node);
            return -1;
        }
        if (len > 0) {
            memcpy(node->data, msg, len);
        }
        node->channel_id = channel_id;
        node->reliable = reliable;
        node->ack_now = ack_now;
        node->len = len;
        node->next = NULL;
        if (!engine->pre_connect_tail) {
            engine->pre_connect_head = node;
            engine->pre_connect_tail = node;
        } else {
            engine->pre_connect_tail->next = node;
            engine->pre_connect_tail = node;
        }
        return 0;
    }
    return engine_enqueue_fragmented(engine, channel_id, msg, len, reliable, ack_now);
}

int sp_engine_feed_bytes(sp_engine_t *engine, const uint8_t *bytes, size_t len, uint64_t now_ms) {
    if (!engine) {
        return -1;
    }
    frame_feed_ctx_t ctx = { engine, now_ms };
    return sp_frame_parser_feed(&engine->parser, bytes, len, engine_on_frame, &ctx);
}

void sp_engine_tick(sp_engine_t *engine, uint64_t now_ms) {
    if (!engine) {
        return;
    }
    if (engine->state == SP_STATE_SYN_SENT) {
        if (now_ms - engine->handshake_start_ms >= engine->profile.handshake_timeout_ms) {
            engine_fail_session(engine, "握手超时");
            return;
        }
        if (now_ms - engine->last_syn_sent_ms >= engine->profile.handshake_retry_ms) {
            engine->last_syn_sent_ms = now_ms;
            engine_enqueue_syn(engine, now_ms);
        }
        return;
    }

    if (engine->state != SP_STATE_ESTABLISHED) {
        return;
    }

    char err_buf[128];
    for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
        if (!arq_check_timeouts(&engine->channels[ch], now_ms, err_buf, sizeof(err_buf))) {
            engine_fail_session(engine, err_buf);
            return;
        }
        if (arq_is_blocked_zero_window(&engine->channels[ch], engine->negotiated_mode)
                && (now_ms - engine->channels[ch].last_zero_probe_ms) >= engine->profile.zero_window_probe_ms) {
            engine->channels[ch].last_zero_probe_ms = now_ms;
            engine_enqueue_ping(engine, ch, now_ms);
        }
    }

    if (engine->profile.heartbeat_interval_ms > 0
            && (now_ms - engine->last_ping_sent_ms) >= engine->profile.heartbeat_interval_ms
            && (now_ms - engine->last_peer_activity_ms) >= engine->profile.heartbeat_interval_ms) {
        engine->last_ping_sent_ms = now_ms;
        engine_enqueue_ping(engine, SP_CH_CONTROL, now_ms);
    }

    if (engine->profile.heartbeat_timeout_ms > 0
            && (now_ms - engine->last_rx_ms) >= engine->profile.heartbeat_timeout_ms) {
        engine_fail_session(engine, "心跳超时未收到对端响应");
    }
}

void sp_engine_close(sp_engine_t *engine, uint64_t now_ms) {
    (void)now_ms;
    if (!engine) {
        return;
    }
    if (engine->state == SP_STATE_ESTABLISHED || engine->state == SP_STATE_SYN_SENT) {
        sp_ctrl_frame_t fin;
        memset(&fin, 0, sizeof(fin));
        fin.type = SP_FRAME_FIN;
        fin.flags = SP_FLAG_ACK_NOW;
        fin.session_id = engine->session_id;
        fin.channel_id = SP_CH_CONTROL;
        fin.rwnd = arq_available_local_rwnd(&engine->channels[0], engine->negotiated_max_wnd);
        ctrl_push(engine, &fin);
        engine->state = SP_STATE_CLOSED;
        if (engine->on_closed) {
            engine->on_closed("本地主动关闭会话", engine->callback_ctx);
        }
    }
}

size_t sp_engine_poll_transmit(sp_engine_t *engine, uint8_t *out_buf, size_t out_cap, uint64_t now_ms) {
    if (!engine || !out_buf || out_cap == 0) {
        return 0;
    }
    sp_ctrl_frame_t ctrl;
    if (ctrl_pop(engine, &ctrl)) {
        return sp_frame_encode_into(
            SP_PROTOCOL_VERSION,
            ctrl.type,
            ctrl.flags,
            ctrl.session_id,
            ctrl.channel_id,
            ctrl.rwnd,
            ctrl.seq,
            ctrl.payload,
            ctrl.payload_len,
            out_buf,
            out_cap);
    }

    if (engine->state != SP_STATE_ESTABLISHED) {
        return 0;
    }

    if (engine->negotiated_mode == SP_MODE_FULL_ARQ) {
        for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
            if (arq_should_emit_ack(&engine->channels[ch], now_ms)) {
                return arq_build_ack_into(&engine->channels[ch], engine->session_id, engine->negotiated_max_wnd, out_buf, out_cap);
            }
        }
    }

    for (uint8_t ch = 0; ch < SP_CHANNEL_COUNT; ch++) {
        size_t n = arq_poll_next_outbound_into(
            &engine->channels[ch],
            engine->session_id,
            engine->negotiated_max_wnd,
            engine->negotiated_max_wnd,
            engine->negotiated_mode,
            now_ms,
            out_buf,
            out_cap);
        if (n > 0) {
            return n;
        }
    }
    return 0;
}

void sp_engine_set_receive_paused(sp_engine_t *engine, uint8_t channel_id, bool paused) {
    if (engine && channel_id < SP_CHANNEL_COUNT) {
        engine->channels[channel_id].receive_paused = paused;
    }
}
