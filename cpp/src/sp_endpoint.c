#include "sp/sp_endpoint.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define SP_FILE_MAX_CHUNKS_IN_FLIGHT 2u
#define SP_FILE_MAX_L2_QUEUE_DEPTH   16u

static void ep_log(sp_logger_fn logger, void *ctx, sp_log_level_t level, const char *tag, const char *fmt, ...) {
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

/* ==================== L4 8 字节消息头编解码 ==================== */
int sp_l4_encode_into(const sp_l4_message_t *msg, uint8_t *out_buf, size_t out_cap, size_t *out_len) {
    if (!msg || !out_buf || !out_len) {
        return -1;
    }
    size_t total = SP_L4_HEADER_SIZE + msg->body_len;
    if (out_cap < total || (msg->body_len > 0 && !msg->body)) {
        return -1;
    }
    sp_write_u8(out_buf, 0, (uint8_t)msg->msg_type);
    sp_write_u8(out_buf, 1, msg->status);
    sp_write_u16_le(out_buf, 2, msg->cmd_id);
    sp_write_u32_le(out_buf, 4, msg->req_id);
    if (msg->body_len > 0) {
        memcpy(out_buf + SP_L4_HEADER_SIZE, msg->body, msg->body_len);
    }
    *out_len = total;
    return 0;
}

int sp_l4_decode(const uint8_t *raw, size_t len, sp_l4_message_t *out_msg) {
    if (!raw || !out_msg || len < SP_L4_HEADER_SIZE) {
        return -1;
    }
    uint8_t type_code = sp_read_u8(raw, 0);
    bool valid_type = (type_code >= SP_L4_REQ && type_code <= SP_L4_PUSH)
                   || (type_code >= SP_L4_FILE_OFFER && type_code <= SP_L4_FILE_DATA);
    if (!valid_type) {
        return -1;
    }
    out_msg->msg_type = (sp_l4_msg_type_t)type_code;
    out_msg->status = sp_read_u8(raw, 1);
    out_msg->cmd_id = sp_read_u16_le(raw, 2);
    out_msg->req_id = sp_read_u32_le(raw, 4);
    out_msg->body_len = len - SP_L4_HEADER_SIZE;
    out_msg->body = out_msg->body_len > 0 ? (raw + SP_L4_HEADER_SIZE) : NULL;
    return 0;
}

static int ep_send_l4(
    sp_endpoint_t   *ep,
    uint8_t          channel_id,
    sp_l4_msg_type_t type,
    uint8_t          status,
    uint16_t         cmd_id,
    uint32_t         req_id,
    const uint8_t   *body,
    size_t           body_len,
    bool             reliable,
    bool             ack_now,
    uint64_t         now_ms) {
    size_t total = SP_L4_HEADER_SIZE + body_len;
    uint8_t stack_buf[2048];
    uint8_t *buf = (total <= sizeof(stack_buf)) ? stack_buf : (uint8_t *)malloc(total);
    if (!buf) {
        return -1;
    }

    sp_l4_message_t msg = { type, status, cmd_id, req_id, body, body_len };
    size_t out_len = 0;
    int rc = sp_l4_encode_into(&msg, buf, total, &out_len);
    if (rc == 0) {
        rc = sp_engine_send_message(&ep->engine, channel_id, buf, out_len, reliable, ack_now, now_ms);
    }
    if (buf != stack_buf) {
        free(buf);
    }
    return rc;
}

/* ==================== 文件发送状态机 ==================== */
static void file_sender_cleanup(sp_file_sender_t *fs) {
    fs->state = SP_FSEND_IDLE;
    fs->awaiting_ack_mask = 0ULL;
    fs->awaiting_ack_count = 0;
    if (fs->read_handle) {
        if (fs->read_handle->close) {
            fs->read_handle->close(fs->read_handle->ctx);
        }
        fs->read_handle = NULL;
    }
}

static void file_sender_fail(sp_endpoint_t *ep, int err_code) {
    sp_file_sender_t *fs = &ep->file_sender;
    uint32_t tid = fs->transfer_id;
    file_sender_cleanup(fs);
    if (ep->listener.on_file_send_complete) {
        ep->listener.on_file_send_complete(tid, err_code, NULL, ep->listener_ctx);
    }
}

static void file_sender_mark_awaiting(sp_file_sender_t *fs, uint32_t chunk_idx) {
    if (fs->awaiting_ack_count == 0) {
        fs->awaiting_ack_base = chunk_idx;
    }
    int32_t bit = (int32_t)(chunk_idx - fs->awaiting_ack_base);
    if (bit >= 0 && bit < 64 && (fs->awaiting_ack_mask & (1ULL << bit)) == 0ULL) {
        fs->awaiting_ack_mask |= (1ULL << bit);
        fs->awaiting_ack_count++;
    }
}

static void file_sender_clear_awaiting(sp_file_sender_t *fs, uint32_t chunk_idx) {
    int32_t bit = (int32_t)(chunk_idx - fs->awaiting_ack_base);
    if (bit >= 0 && bit < 64 && (fs->awaiting_ack_mask & (1ULL << bit)) != 0ULL) {
        fs->awaiting_ack_mask &= ~(1ULL << bit);
        fs->awaiting_ack_count--;
        while (fs->awaiting_ack_count > 0 && (fs->awaiting_ack_mask & 1ULL) == 0ULL) {
            fs->awaiting_ack_mask >>= 1;
            fs->awaiting_ack_base++;
        }
    }
}

static void file_sender_pump(sp_endpoint_t *ep, uint64_t now_ms) {
    sp_file_sender_t *fs = &ep->file_sender;
    if (fs->state != SP_FSEND_SENDING || ep->engine.state != SP_STATE_ESTABLISHED) {
        return;
    }

    uint16_t max_payload = ep->engine.negotiated_max_payload;
    size_t slice_max_data = (max_payload > 80u) ? (size_t)(max_payload - 16u) : 64u;
    if (fs->read_buf_cap < 8u + slice_max_data) {
        uint8_t *nb = (uint8_t *)realloc(fs->read_buf, 8u + slice_max_data);
        if (!nb) {
            file_sender_fail(ep, -1);
            return;
        }
        fs->read_buf = nb;
        fs->read_buf_cap = 8u + slice_max_data;
    }

    while (fs->state == SP_FSEND_SENDING
            && fs->current_chunk_idx < fs->total_chunks
            && fs->awaiting_ack_count < SP_FILE_MAX_CHUNKS_IN_FLIGHT
            && (ep->engine.channels[SP_CH_FILE].send_queue.count
                + ep->engine.channels[SP_CH_FILE].unreliable_queue.count) < SP_FILE_MAX_L2_QUEUE_DEPTH) {
        uint64_t chunk_base = (uint64_t)fs->current_chunk_idx * (uint64_t)fs->chunk_size;
        uint64_t file_rem = fs->total_size - chunk_base;
        uint32_t this_chunk_len = (file_rem < fs->chunk_size) ? (uint32_t)file_rem : fs->chunk_size;

        if (fs->current_chunk_offset == 0) {
            fs->current_chunk_crc = 0u;
        }

        uint32_t chunk_rem = this_chunk_len - fs->current_chunk_offset;
        size_t to_read = (chunk_rem < slice_max_data) ? chunk_rem : slice_max_data;
        if (fs->read_handle->read_at(fs->read_handle->ctx, chunk_base + fs->current_chunk_offset, fs->read_buf + 8u, to_read) != 0) {
            file_sender_fail(ep, -1);
            return;
        }

        fs->current_chunk_crc = sp_crc32_update(fs->current_chunk_crc, fs->read_buf + 8u, to_read);
        sp_write_u32_le(fs->read_buf, 0, fs->current_chunk_idx);
        sp_write_u32_le(fs->read_buf, 4, fs->current_chunk_offset);

        if (ep_send_l4(ep, SP_CH_FILE, SP_L4_FILE_DATA, SP_L4_OK, 0u, fs->transfer_id,
                       fs->read_buf, 8u + to_read, true, false, now_ms) != 0) {
            file_sender_fail(ep, -1);
            return;
        }
        fs->current_chunk_offset += (uint32_t)to_read;

        if (fs->current_chunk_offset >= this_chunk_len) {
            uint8_t check_body[16];
            sp_write_u32_le(check_body, 0, fs->transfer_id);
            sp_write_u32_le(check_body, 4, fs->current_chunk_idx);
            sp_write_u32_le(check_body, 8, this_chunk_len);
            sp_write_u32_le(check_body, 12, fs->current_chunk_crc);

            if (ep_send_l4(ep, SP_CH_FILE, SP_L4_CHUNK_CHECK, SP_L4_OK, 0u, fs->transfer_id,
                           check_body, sizeof(check_body), true, true, now_ms) != 0) {
                file_sender_fail(ep, -1);
                return;
            }
            file_sender_mark_awaiting(fs, fs->current_chunk_idx);
            fs->current_chunk_idx++;
            fs->current_chunk_offset = 0;
            fs->current_chunk_crc = 0u;
        }
    }

    if (fs->state == SP_FSEND_SENDING && fs->current_chunk_idx >= fs->total_chunks && fs->awaiting_ack_count == 0) {
        fs->state = SP_FSEND_WAIT_DONE;
        uint8_t finish_body[4];
        sp_write_u32_le(finish_body, 0, fs->transfer_id);
        ep_send_l4(ep, SP_CH_MESSAGE, SP_L4_FILE_FINISH, SP_L4_OK, 0u, fs->transfer_id,
                   finish_body, sizeof(finish_body), true, true, now_ms);
    }
}

static void file_sender_handle_control(sp_endpoint_t *ep, const sp_l4_message_t *msg, uint64_t now_ms) {
    sp_file_sender_t *fs = &ep->file_sender;
    if (fs->state == SP_FSEND_IDLE) {
        return;
    }

    if (msg->msg_type == SP_L4_FILE_RESUME && msg->body_len == 17u) {
        uint32_t tid = sp_read_u32_le(msg->body, 0);
        uint8_t status = sp_read_u8(msg->body, 4);
        uint32_t next_chunk = sp_read_u32_le(msg->body, 5);
        if (fs->state != SP_FSEND_WAIT_RESUME || tid != fs->transfer_id) {
            return;
        }
        if (status != SP_L4_OK) {
            file_sender_fail(ep, -1);
            return;
        }
        if (next_chunk > fs->total_chunks) next_chunk = fs->total_chunks;
        fs->current_chunk_idx = next_chunk;
        fs->resumed_from_chunk = next_chunk;
        fs->awaiting_ack_base = next_chunk;
        fs->awaiting_ack_mask = 0ULL;
        fs->awaiting_ack_count = 0;
        fs->current_chunk_offset = 0;
        fs->current_chunk_crc = 0u;
        fs->state = SP_FSEND_SENDING;
        ep_log(ep->logger, ep->logger_ctx, SP_LOG_INFO, "L4-File",
               "收到 FILE_RESUME: id=%u, 从宏块 #%u 开始传输", tid, next_chunk);
        file_sender_pump(ep, now_ms);
        return;
    }

    if (msg->msg_type == SP_L4_CHUNK_ACK && msg->body_len == 9u) {
        uint32_t tid = sp_read_u32_le(msg->body, 0);
        uint32_t chunk_idx = sp_read_u32_le(msg->body, 4);
        uint8_t res = sp_read_u8(msg->body, 8);
        if ((fs->state != SP_FSEND_SENDING && fs->state != SP_FSEND_WAIT_DONE) || tid != fs->transfer_id) {
            return;
        }
        if (res == SP_L4_OK) {
            file_sender_clear_awaiting(fs, chunk_idx);
            file_sender_pump(ep, now_ms);
        } else if (res == SP_L4_RETRY) {
            fs->retried_chunks++;
            ep_log(ep->logger, ep->logger_ctx, SP_LOG_WARN, "L4-File",
                   "收到 CHUNK_ACK(RETRY): id=%u, 重传宏块 #%u", tid, chunk_idx);
            if (chunk_idx < fs->current_chunk_idx) {
                fs->current_chunk_idx = chunk_idx;
                fs->current_chunk_offset = 0;
                fs->current_chunk_crc = 0u;
            }
            for (uint32_t c = chunk_idx; c < fs->awaiting_ack_base + 64u; c++) {
                file_sender_clear_awaiting(fs, c);
            }
            fs->state = SP_FSEND_SENDING;
            file_sender_pump(ep, now_ms);
        } else {
            file_sender_fail(ep, -1);
        }
        return;
    }

    if (msg->msg_type == SP_L4_FILE_DONE && msg->body_len == 5u) {
        uint32_t tid = sp_read_u32_le(msg->body, 0);
        uint8_t res = sp_read_u8(msg->body, 4);
        if (fs->state != SP_FSEND_WAIT_DONE || tid != fs->transfer_id) {
            return;
        }
        sp_file_transfer_result_t result;
        result.transfer_id = tid;
        result.total_bytes = fs->total_size;
        result.resumed_from_chunk = fs->resumed_from_chunk;
        result.retried_chunks = fs->retried_chunks;
        memcpy(result.sha256_hex, fs->sha256_hex, 65u);

        file_sender_cleanup(fs);
        if (res == SP_L4_OK) {
            ep_log(ep->logger, ep->logger_ctx, SP_LOG_INFO, "L4-File",
                   "文件发送完成并通过对端 SHA-256 校验: id=%u", tid);
            if (ep->listener.on_file_send_complete) {
                ep->listener.on_file_send_complete(tid, 0, &result, ep->listener_ctx);
            }
        } else {
            if (ep->listener.on_file_send_complete) {
                ep->listener.on_file_send_complete(tid, -1, NULL, ep->listener_ctx);
            }
        }
    }
}

/* ==================== 文件接收状态机 ==================== */
static void send_file_resume(sp_endpoint_t *ep, uint32_t tid, uint8_t status, uint32_t next_chunk, uint64_t offset, uint64_t now_ms) {
    uint8_t body[17];
    sp_write_u32_le(body, 0, tid);
    sp_write_u8(body, 4, status);
    sp_write_u32_le(body, 5, next_chunk);
    sp_write_u64_le(body, 9, offset);
    ep_send_l4(ep, SP_CH_MESSAGE, SP_L4_FILE_RESUME, status, 0u, tid, body, sizeof(body), true, true, now_ms);
}

static void send_chunk_ack(sp_endpoint_t *ep, uint32_t tid, uint32_t chunk_idx, uint8_t result, uint64_t now_ms) {
    uint8_t body[9];
    sp_write_u32_le(body, 0, tid);
    sp_write_u32_le(body, 4, chunk_idx);
    sp_write_u8(body, 8, result);
    ep_send_l4(ep, SP_CH_MESSAGE, SP_L4_CHUNK_ACK, result, 0u, tid, body, sizeof(body), true, true, now_ms);
}

static void file_receiver_handle_message(sp_endpoint_t *ep, const sp_l4_message_t *msg, uint64_t now_ms) {
    sp_file_receiver_t *fr = &ep->file_receiver;
    if (!fr->write_store) {
        ep_log(ep->logger, ep->logger_ctx, SP_LOG_WARN, "L4-File", "收到文件消息但未配置文件存储后端");
        return;
    }

    switch (msg->msg_type) {
    case SP_L4_FILE_OFFER: {
        if (msg->body_len < 50u) {
            return;
        }
        uint32_t tid = sp_read_u32_le(msg->body, 0);
        uint64_t total_size = sp_read_u64_le(msg->body, 4);
        uint32_t chunk_size = sp_read_u32_le(msg->body, 12);
        const uint8_t *sha256 = msg->body + 16u;
        uint16_t name_len = sp_read_u16_le(msg->body, 48);
        if (msg->body_len != 50u + (size_t)name_len || name_len == 0 || name_len >= sizeof(fr->file_name)) {
            send_file_resume(ep, tid, SP_L4_INVALID_ARG, 0u, 0ULL, now_ms);
            return;
        }
        memcpy(fr->file_name, msg->body + 50u, name_len);
        fr->file_name[name_len] = '\0';
        fr->transfer_id = tid;
        fr->total_size = total_size;
        fr->chunk_size = chunk_size;
        memcpy(fr->expected_sha256, sha256, 32u);
        sp_bytes_to_hex(sha256, 32u, fr->expected_sha256_hex);

        uint32_t resume_chunk = 0;
        if (fr->write_store->open_or_resume(fr->write_store->ctx, fr->file_name, sha256, total_size, chunk_size, &resume_chunk) != 0) {
            fr->active = false;
            send_file_resume(ep, tid, SP_L4_INVALID_ARG, 0u, 0ULL, now_ms);
            return;
        }
        fr->active = true;
        uint64_t accepted_off = (uint64_t)resume_chunk * (uint64_t)chunk_size;
        if (accepted_off > total_size) accepted_off = total_size;
        ep_log(ep->logger, ep->logger_ctx, SP_LOG_INFO, "L4-File",
               "接收 FILE_OFFER: id=%u, file=%s, resumeChunk=%u", tid, fr->file_name, resume_chunk);
        send_file_resume(ep, tid, SP_L4_OK, resume_chunk, accepted_off, now_ms);
        break;
    }
    case SP_L4_FILE_DATA: {
        if (!fr->active || msg->req_id != fr->transfer_id || msg->body_len < 8u) {
            return;
        }
        uint32_t chunk_idx = sp_read_u32_le(msg->body, 0);
        uint32_t chunk_off = sp_read_u32_le(msg->body, 4);
        uint64_t file_off = (uint64_t)chunk_idx * (uint64_t)fr->chunk_size + (uint64_t)chunk_off;
        if (msg->body_len > 8u) {
            fr->write_store->write_at(fr->write_store->ctx, file_off, msg->body + 8u, msg->body_len - 8u);
        }
        break;
    }
    case SP_L4_CHUNK_CHECK: {
        if (!fr->active || msg->body_len != 16u) {
            return;
        }
        uint32_t tid = sp_read_u32_le(msg->body, 0);
        uint32_t chunk_idx = sp_read_u32_le(msg->body, 4);
        uint32_t chunk_len = sp_read_u32_le(msg->body, 8);
        uint32_t expected_crc = sp_read_u32_le(msg->body, 12);
        if (tid != fr->transfer_id) {
            return;
        }
        uint64_t chunk_base = (uint64_t)chunk_idx * (uint64_t)fr->chunk_size;
        uint32_t actual_crc = 0;
        if (fr->write_store->flush_and_crc32(fr->write_store->ctx, chunk_base, chunk_len, &actual_crc) != 0
                || actual_crc != expected_crc) {
            ep_log(ep->logger, ep->logger_ctx, SP_LOG_WARN, "L4-File",
                   "宏块 CRC 校验失败: chunk=%u, expected=%u, actual=%u", chunk_idx, expected_crc, actual_crc);
            send_chunk_ack(ep, tid, chunk_idx, SP_L4_RETRY, now_ms);
            return;
        }
        if (chunk_idx >= fr->write_store->committed_next_chunk_idx(fr->write_store->ctx)) {
            fr->write_store->commit_chunk(fr->write_store->ctx, chunk_idx + 1u);
        }
        send_chunk_ack(ep, tid, chunk_idx, SP_L4_OK, now_ms);
        break;
    }
    case SP_L4_FILE_FINISH: {
        if (!fr->active || msg->body_len != 4u) {
            return;
        }
        uint32_t tid = sp_read_u32_le(msg->body, 0);
        if (tid != fr->transfer_id) {
            return;
        }
        bool ok = false;
        if (fr->write_store->verify_and_finalize(fr->write_store->ctx, fr->total_size, fr->expected_sha256, &ok) != 0 || !ok) {
            uint8_t done_body[5];
            sp_write_u32_le(done_body, 0, tid);
            sp_write_u8(done_body, 4, SP_L4_HASH_ERR);
            ep_send_l4(ep, SP_CH_MESSAGE, SP_L4_FILE_DONE, SP_L4_HASH_ERR, 0u, tid, done_body, sizeof(done_body), true, true, now_ms);
            return;
        }

        ep_log(ep->logger, ep->logger_ctx, SP_LOG_INFO, "L4-File",
               "文件接收完成并落盘: %s (%llu B)", fr->file_name, (unsigned long long)fr->total_size);
        uint8_t done_body[5];
        sp_write_u32_le(done_body, 0, tid);
        sp_write_u8(done_body, 4, SP_L4_OK);
        ep_send_l4(ep, SP_CH_MESSAGE, SP_L4_FILE_DONE, SP_L4_OK, 0u, tid, done_body, sizeof(done_body), true, true, now_ms);
        if (ep->listener.on_file_receive_complete) {
            ep->listener.on_file_receive_complete(tid, fr->file_name, fr->total_size, fr->expected_sha256_hex, ep->listener_ctx);
        }
        fr->active = false;
        break;
    }
    default:
        break;
    }
}

/* ==================== L4 端点生命周期与回调分发 ==================== */
static void ep_on_connected(uint16_t sid, void *user_ctx) {
    sp_endpoint_t *ep = (sp_endpoint_t *)user_ctx;
    if (ep->listener.on_connected) {
        ep->listener.on_connected(sid, ep->listener_ctx);
    }
}

static void ep_on_closed(const char *reason, void *user_ctx) {
    sp_endpoint_t *ep = (sp_endpoint_t *)user_ctx;
    if (ep->file_sender.state != SP_FSEND_IDLE) {
        file_sender_fail(ep, -1);
    }
    if (ep->file_receiver.write_store) {
        ep->file_receiver.write_store->close_active(ep->file_receiver.write_store->ctx);
    }
    ep->file_receiver.active = false;

    for (size_t i = 0; i < SP_MAX_PENDING_RPCS; i++) {
        if (ep->pending_rpcs[i].active) {
            ep->pending_rpcs[i].active = false;
            if (ep->listener.on_rpc_response) {
                ep->listener.on_rpc_response(
                    ep->pending_rpcs[i].req_id,
                    SP_L4_ABORT,
                    ep->pending_rpcs[i].cmd_id,
                    NULL,
                    0u,
                    ep->listener_ctx);
            }
        }
    }
    if (ep->listener.on_closed) {
        ep->listener.on_closed(reason, ep->listener_ctx);
    }
}

static void ep_handle_req(sp_endpoint_t *ep, uint8_t ch_id, const sp_l4_message_t *req, uint64_t now_ms) {
    sp_rpc_handler_entry_t *found = NULL;
    for (size_t i = 0; i < SP_MAX_RPC_HANDLERS; i++) {
        if (ep->handlers[i].active && ep->handlers[i].cmd_id == req->cmd_id) {
            found = &ep->handlers[i];
            break;
        }
    }
    if (!found) {
        ep_send_l4(ep, ch_id, SP_L4_RESP, SP_L4_UNKNOWN_CMD, req->cmd_id, req->req_id, NULL, 0u, true, true, now_ms);
        return;
    }

    uint8_t *resp_buf = (uint8_t *)malloc(65536u);
    if (!resp_buf) {
        ep_send_l4(ep, ch_id, SP_L4_RESP, SP_L4_INTERNAL_ERR, req->cmd_id, req->req_id, NULL, 0u, true, true, now_ms);
        return;
    }
    uint8_t out_status = SP_L4_OK;
    size_t out_len = 0;
    int rc = found->handler(req->cmd_id, req->body, req->body_len, &out_status, resp_buf, 65536u, &out_len, found->user_ctx);
    if (rc != 0) {
        out_status = SP_L4_INTERNAL_ERR;
        out_len = 0;
    }
    ep_send_l4(ep, ch_id, SP_L4_RESP, out_status, req->cmd_id, req->req_id, resp_buf, out_len, true, true, now_ms);
    free(resp_buf);
}

static void ep_on_l3_message(uint8_t ch_id, const uint8_t *raw, size_t len, uint64_t now_ms, void *user_ctx) {
    sp_endpoint_t *ep = (sp_endpoint_t *)user_ctx;
    sp_l4_message_t msg;
    if (sp_l4_decode(raw, len, &msg) != 0) {
        ep_log(ep->logger, ep->logger_ctx, SP_LOG_WARN, "L4", "收到非法 L4 消息: len=%u", (unsigned)len);
        return;
    }

    switch (msg.msg_type) {
    case SP_L4_REQ:
        ep_handle_req(ep, ch_id, &msg, now_ms);
        break;
    case SP_L4_RESP:
        for (size_t i = 0; i < SP_MAX_PENDING_RPCS; i++) {
            if (ep->pending_rpcs[i].active && ep->pending_rpcs[i].req_id == msg.req_id) {
                ep->pending_rpcs[i].active = false;
                if (ep->listener.on_rpc_response) {
                    ep->listener.on_rpc_response(msg.req_id, msg.status, msg.cmd_id, msg.body, msg.body_len, ep->listener_ctx);
                }
                break;
            }
        }
        break;
    case SP_L4_PUSH:
        if (ep->listener.on_push) {
            ep->listener.on_push(msg.cmd_id, msg.body, msg.body_len, ep->listener_ctx);
        }
        break;
    case SP_L4_FILE_RESUME:
    case SP_L4_CHUNK_ACK:
    case SP_L4_FILE_DONE:
        file_sender_handle_control(ep, &msg, now_ms);
        break;
    case SP_L4_FILE_OFFER:
    case SP_L4_FILE_DATA:
    case SP_L4_CHUNK_CHECK:
    case SP_L4_FILE_FINISH:
        file_receiver_handle_message(ep, &msg, now_ms);
        break;
    }
}

int sp_endpoint_init(sp_endpoint_t *ep, const sp_link_profile_t *profile, sp_logger_fn logger, void *logger_ctx) {
    if (!ep || !profile) {
        return -1;
    }
    memset(ep, 0, sizeof(*ep));
    ep->logger = logger;
    ep->logger_ctx = logger_ctx;
    ep->next_req_id = 1u;
    ep->next_transfer_id = 1u;
    if (sp_engine_init(&ep->engine, profile, logger, logger_ctx) != 0) {
        return -1;
    }
    sp_engine_set_callbacks(&ep->engine, ep_on_l3_message, ep_on_connected, ep_on_closed, ep);
    return 0;
}

void sp_endpoint_destroy(sp_endpoint_t *ep) {
    if (!ep) {
        return;
    }
    file_sender_cleanup(&ep->file_sender);
    free(ep->file_sender.read_buf);
    ep->file_sender.read_buf = NULL;
    ep->file_sender.read_buf_cap = 0;
    if (ep->file_receiver.write_store) {
        ep->file_receiver.write_store->close_active(ep->file_receiver.write_store->ctx);
    }
    sp_engine_destroy(&ep->engine);
}

void sp_endpoint_set_listener(sp_endpoint_t *ep, const sp_endpoint_listener_t *listener, void *user_ctx) {
    if (!ep) {
        return;
    }
    if (listener) {
        ep->listener = *listener;
    } else {
        memset(&ep->listener, 0, sizeof(ep->listener));
    }
    ep->listener_ctx = user_ctx;
}

void sp_endpoint_set_file_write_store(sp_endpoint_t *ep, sp_file_write_store_t *store) {
    if (ep) {
        ep->file_receiver.write_store = store;
    }
}

int sp_endpoint_connect(sp_endpoint_t *ep, uint64_t now_ms) {
    return ep ? sp_engine_connect(&ep->engine, now_ms) : -1;
}

int sp_endpoint_connect_with_sid(sp_endpoint_t *ep, uint16_t session_id, uint64_t now_ms) {
    return ep ? sp_engine_connect_with_sid(&ep->engine, session_id, now_ms) : -1;
}

int sp_endpoint_feed_bytes(sp_endpoint_t *ep, const uint8_t *bytes, size_t len, uint64_t now_ms) {
    if (!ep) {
        return -1;
    }
    int rc = sp_engine_feed_bytes(&ep->engine, bytes, len, now_ms);
    file_sender_pump(ep, now_ms);
    return rc;
}

void sp_endpoint_tick(sp_endpoint_t *ep, uint64_t now_ms) {
    if (!ep) {
        return;
    }
    sp_engine_tick(&ep->engine, now_ms);
    file_sender_pump(ep, now_ms);

    for (size_t i = 0; i < SP_MAX_PENDING_RPCS; i++) {
        if (ep->pending_rpcs[i].active && now_ms >= ep->pending_rpcs[i].deadline_ms) {
            uint32_t rid = ep->pending_rpcs[i].req_id;
            uint16_t cid = ep->pending_rpcs[i].cmd_id;
            ep->pending_rpcs[i].active = false;
            if (ep->listener.on_rpc_response) {
                ep->listener.on_rpc_response(rid, SP_L4_TIMEOUT, cid, NULL, 0u, ep->listener_ctx);
            }
        }
    }
}

size_t sp_endpoint_poll_transmit(sp_endpoint_t *ep, uint8_t *out_buf, size_t out_cap, uint64_t now_ms) {
    return ep ? sp_engine_poll_transmit(&ep->engine, out_buf, out_cap, now_ms) : 0u;
}

void sp_endpoint_close(sp_endpoint_t *ep, uint64_t now_ms) {
    if (!ep) {
        return;
    }
    if (ep->file_sender.state != SP_FSEND_IDLE) {
        file_sender_fail(ep, -1);
    }
    if (ep->file_receiver.write_store) {
        ep->file_receiver.write_store->close_active(ep->file_receiver.write_store->ctx);
    }
    sp_engine_close(&ep->engine, now_ms);
}

int sp_endpoint_register_handler(sp_endpoint_t *ep, uint16_t cmd_id, sp_rpc_handler_fn handler, void *user_ctx) {
    if (!ep || !handler) {
        return -1;
    }
    for (size_t i = 0; i < SP_MAX_RPC_HANDLERS; i++) {
        if (ep->handlers[i].active && ep->handlers[i].cmd_id == cmd_id) {
            ep->handlers[i].handler = handler;
            ep->handlers[i].user_ctx = user_ctx;
            return 0;
        }
    }
    for (size_t i = 0; i < SP_MAX_RPC_HANDLERS; i++) {
        if (!ep->handlers[i].active) {
            ep->handlers[i].active = true;
            ep->handlers[i].cmd_id = cmd_id;
            ep->handlers[i].handler = handler;
            ep->handlers[i].user_ctx = user_ctx;
            return 0;
        }
    }
    return -1;
}

int sp_endpoint_send_request(
    sp_endpoint_t *ep,
    uint8_t        channel_id,
    uint16_t       cmd_id,
    const uint8_t *body,
    size_t         body_len,
    uint32_t       timeout_ms,
    uint64_t       now_ms,
    uint32_t      *out_req_id) {
    if (!ep) {
        return -1;
    }
    sp_pending_rpc_t *slot = NULL;
    for (size_t i = 0; i < SP_MAX_PENDING_RPCS; i++) {
        if (!ep->pending_rpcs[i].active) {
            slot = &ep->pending_rpcs[i];
            break;
        }
    }
    if (!slot) {
        return -1;
    }
    uint32_t req_id = ep->next_req_id++;
    if (req_id == 0) {
        req_id = ep->next_req_id++;
    }
    slot->active = true;
    slot->req_id = req_id;
    slot->cmd_id = cmd_id;
    slot->deadline_ms = now_ms + timeout_ms;

    if (ep_send_l4(ep, channel_id, SP_L4_REQ, SP_L4_OK, cmd_id, req_id, body, body_len, true, true, now_ms) != 0) {
        slot->active = false;
        return -1;
    }
    if (out_req_id) {
        *out_req_id = req_id;
    }
    return 0;
}

int sp_endpoint_push(
    sp_endpoint_t *ep,
    uint8_t        channel_id,
    uint16_t       cmd_id,
    const uint8_t *body,
    size_t         body_len,
    bool           reliable,
    uint64_t       now_ms) {
    if (!ep) {
        return -1;
    }
    return ep_send_l4(ep, channel_id, SP_L4_PUSH, SP_L4_OK, cmd_id, 0u, body, body_len, reliable, false, now_ms);
}

int sp_endpoint_send_file(
    sp_endpoint_t         *ep,
    sp_file_read_handle_t *handle,
    uint32_t               chunk_size,
    uint64_t               now_ms,
    uint32_t              *out_transfer_id) {
    if (!ep || !handle || chunk_size == 0 || ep->file_sender.state != SP_FSEND_IDLE) {
        return -1;
    }
    sp_file_sender_t *fs = &ep->file_sender;
    uint32_t tid = ep->next_transfer_id++;
    if (tid == 0) {
        tid = ep->next_transfer_id++;
    }

    uint64_t total_size = handle->total_size(handle->ctx);
    const uint8_t *sha256 = handle->sha256(handle->ctx);
    const char *fname = handle->file_name(handle->ctx);
    size_t fname_len = fname ? strlen(fname) : 0u;
    if (fname_len == 0 || fname_len > 1024u || !sha256) {
        return -1;
    }

    fs->transfer_id = tid;
    fs->read_handle = handle;
    fs->total_size = total_size;
    fs->chunk_size = chunk_size;
    fs->total_chunks = (total_size == 0) ? 0u : (uint32_t)((total_size + chunk_size - 1u) / chunk_size);
    sp_bytes_to_hex(sha256, 32u, fs->sha256_hex);
    fs->current_chunk_idx = 0;
    fs->current_chunk_offset = 0;
    fs->current_chunk_crc = 0u;
    fs->awaiting_ack_mask = 0ULL;
    fs->awaiting_ack_base = 0;
    fs->awaiting_ack_count = 0;
    fs->resumed_from_chunk = 0;
    fs->retried_chunks = 0;
    fs->state = SP_FSEND_WAIT_RESUME;

    uint8_t offer_buf[50 + 1024];
    sp_write_u32_le(offer_buf, 0, tid);
    sp_write_u64_le(offer_buf, 4, total_size);
    sp_write_u32_le(offer_buf, 12, chunk_size);
    memcpy(offer_buf + 16u, sha256, 32u);
    sp_write_u16_le(offer_buf, 48, (uint16_t)fname_len);
    memcpy(offer_buf + 50u, fname, fname_len);

    ep_log(ep->logger, ep->logger_ctx, SP_LOG_INFO, "L4-File",
           "发起 FILE_OFFER: id=%u, file=%s, size=%llu, chunkSize=%u",
           tid, fname, (unsigned long long)total_size, chunk_size);
    if (ep_send_l4(ep, SP_CH_MESSAGE, SP_L4_FILE_OFFER, SP_L4_OK, 0u, tid,
                   offer_buf, 50u + fname_len, true, true, now_ms) != 0) {
        file_sender_cleanup(fs);
        return -1;
    }
    if (out_transfer_id) {
        *out_transfer_id = tid;
    }
    return 0;
}

uint32_t sp_endpoint_committed_file_chunk(const sp_endpoint_t *ep) {
    if (!ep || !ep->file_receiver.write_store) {
        return 0u;
    }
    return ep->file_receiver.write_store->committed_next_chunk_idx(ep->file_receiver.write_store->ctx);
}
