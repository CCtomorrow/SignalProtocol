#ifndef _WIN32
#define _POSIX_C_SOURCE 200809L
#endif

#include "sp/sp_platform.h"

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
        sp_log_write(SP_LOG_ERROR, "TestNet", "断言失败 (%s:%d): %s", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)

/* 与 Java DemoProtocolCommands 对齐的测试指令字 */
#define CMD_ECHO               0x0001u
#define CMD_IDEMPOTENT_INC     0x0003u
#define CMD_RESET_DEMO_STATE   0x0008u
#define PUSH_TELEMETRY         0x0101u

typedef struct {
    bool                      connected;
    uint16_t                  sid;
    bool                      rpc_done;
    uint8_t                   rpc_status;
    uint32_t                  rpc_req_id;
    uint8_t                   rpc_body[65536];
    size_t                    rpc_len;
    bool                      file_send_done;
    int                       file_send_err;
    sp_file_transfer_result_t file_send_res;
    uint32_t                  file_recv_count;
    char                      file_recv_sha[65];
    uint32_t                  push_count;
    uint32_t                  inc_counter;
} net_state_t;

static void on_net_connected(uint16_t sid, void *ctx) {
    net_state_t *st = (net_state_t *)ctx;
    st->connected = true;
    st->sid = sid;
}

static void on_net_rpc(uint32_t req_id, uint8_t status, uint16_t cmd_id, const uint8_t *body, size_t len, void *ctx) {
    (void)cmd_id;
    net_state_t *st = (net_state_t *)ctx;
    if (st->rpc_req_id == req_id) {
        st->rpc_status = status;
        st->rpc_len = len <= sizeof(st->rpc_body) ? len : sizeof(st->rpc_body);
        if (st->rpc_len > 0 && body) {
            memcpy(st->rpc_body, body, st->rpc_len);
        }
        st->rpc_done = true;
    }
}

static void on_net_push(uint16_t cmd_id, const uint8_t *body, size_t len, void *ctx) {
    (void)cmd_id; (void)body; (void)len;
    ((net_state_t *)ctx)->push_count++;
}

static void on_net_fsend(uint32_t tid, int err, const sp_file_transfer_result_t *res, void *ctx) {
    (void)tid;
    net_state_t *st = (net_state_t *)ctx;
    st->file_send_done = true;
    st->file_send_err = err;
    if (res) st->file_send_res = *res;
}

static void on_net_frecv(uint32_t tid, const char *name, uint64_t bytes, const char *sha, void *ctx) {
    (void)tid; (void)name; (void)bytes;
    net_state_t *st = (net_state_t *)ctx;
    st->file_recv_count++;
    snprintf(st->file_recv_sha, sizeof(st->file_recv_sha), "%s", sha);
}

static int srv_echo_handler(uint16_t cmd, const uint8_t *req, size_t rlen, uint8_t *st, uint8_t *out, size_t cap, size_t *olen, void *ctx) {
    (void)cmd; (void)ctx;
    if (rlen > cap) return -1;
    *st = SP_L4_OK;
    if (rlen > 0) memcpy(out, req, rlen);
    *olen = rlen;
    return 0;
}

static int srv_inc_handler(uint16_t cmd, const uint8_t *req, size_t rlen, uint8_t *st, uint8_t *out, size_t cap, size_t *olen, void *ctx) {
    (void)cmd; (void)req; (void)rlen; (void)cap;
    net_state_t *nst = (net_state_t *)ctx;
    nst->inc_counter++;
    *st = SP_L4_OK;
    sp_write_u32_le(out, 0, nst->inc_counter);
    *olen = 4u;
    return 0;
}

static void wait_connected_pair(sp_net_session_t *a, net_state_t *sa, sp_net_session_t *b, net_state_t *sb) {
    uint64_t deadline = sp_monotonic_ms() + 5000u;
    while ((!sa->connected || (b && !sb->connected)) && sp_monotonic_ms() < deadline) {
        if (b) sp_net_poll(b, 5u);
        sp_net_poll(a, 5u);
    }
    ASSERT_TRUE(sa->connected);
    if (b) ASSERT_TRUE(sb->connected);
}

static void send_rpc_and_wait(
    sp_net_session_t *client, net_state_t *c_state,
    sp_net_session_t *server,
    uint8_t ch, uint16_t cmd, const uint8_t *body, size_t len, uint32_t timeout_ms) {
    c_state->rpc_done = false;
    uint32_t rid = 0;
    ASSERT_TRUE(sp_endpoint_send_request(sp_net_endpoint(client), ch, cmd, body, len, timeout_ms, sp_monotonic_ms(), &rid) == 0);
    c_state->rpc_req_id = rid;
    sp_net_flush_tx(client);

    uint64_t deadline = sp_monotonic_ms() + timeout_ms + 2000u;
    while (!c_state->rpc_done && sp_monotonic_ms() < deadline) {
        if (server) sp_net_poll(server, 5u);
        sp_net_poll(client, 5u);
    }
    ASSERT_TRUE(c_state->rpc_done && c_state->rpc_status == SP_L4_OK);
}

static void send_file_and_wait(
    sp_net_session_t *client, net_state_t *c_state,
    sp_net_session_t *server,
    const char *path, uint32_t chunk_size, const char *expected_sha_hex) {
    c_state->file_send_done = false;
    sp_file_read_handle_t rh;
    ASSERT_TRUE(sp_local_file_open_read(path, &rh) == 0);
    ASSERT_TRUE(sp_endpoint_send_file(sp_net_endpoint(client), &rh, chunk_size, sp_monotonic_ms(), NULL) == 0);
    sp_net_flush_tx(client);

    uint64_t deadline = sp_monotonic_ms() + 25000u;
    while (!c_state->file_send_done && sp_monotonic_ms() < deadline) {
        if (server) sp_net_poll(server, 5u);
        sp_net_poll(client, 5u);
    }
    ASSERT_TRUE(c_state->file_send_done && c_state->file_send_err == 0);
    ASSERT_TRUE(strcmp(c_state->file_send_res.sha256_hex, expected_sha_hex) == 0);
}

static void create_test_file(const char *path, size_t size, uint32_t seed, char out_sha_hex[65]) {
    uint8_t *data = (uint8_t *)malloc(size);
    ASSERT_TRUE(data != NULL);
    for (size_t i = 0; i < size; i++) {
        data[i] = (uint8_t)((i * 73u + seed) & 0xFFu);
    }
    FILE *fp = fopen(path, "wb");
    ASSERT_TRUE(fp != NULL);
    fwrite(data, 1u, size, fp);
    fclose(fp);
    uint8_t sha[32];
    sp_sha256_compute(data, size, sha);
    sp_bytes_to_hex(sha, 32u, out_sha_hex);
    free(data);
}

/* ==================== 本地 C↔C 真实 UDP & TCP 集成测试 ==================== */
static void run_c_self_network_tests(void) {
    sp_log_write(SP_LOG_INFO, "TestNet", "运行本地 C99 UDP(FULL_ARQ) 与 TCP(TCP_LIGHT) 自测...");
    sp_mkdir("test_net_tmp");
    const char *src_path = "test_net_tmp/net_sample_256k.bin";
    char expected_sha[65];
    create_test_file(src_path, 256u * 1024u + 111u, 19u, expected_sha);

    /* 1. UDP FULL_ARQ */
    {
        sp_link_profile_t uprof = sp_link_profile_udp();
        sp_net_session_t *srv = NULL, *cli = NULL;
        ASSERT_TRUE(sp_net_udp_server_start(0u, &uprof, &srv) == 0);
        ASSERT_TRUE(sp_net_udp_client_connect("127.0.0.1", sp_net_local_port(srv), &uprof, &cli) == 0);

        net_state_t sst = {0}, cst = {0};
        sp_endpoint_listener_t sl = { .on_connected = on_net_connected, .on_push = on_net_push, .on_file_receive_complete = on_net_frecv };
        sp_endpoint_listener_t cl = { .on_connected = on_net_connected, .on_rpc_response = on_net_rpc, .on_file_send_complete = on_net_fsend };
        sp_endpoint_set_listener(sp_net_endpoint(srv), &sl, &sst);
        sp_endpoint_set_listener(sp_net_endpoint(cli), &cl, &cst);
        sp_endpoint_register_handler(sp_net_endpoint(srv), CMD_ECHO, srv_echo_handler, NULL);

        sp_local_write_store_t *lstore = NULL;
        sp_file_write_store_t wiface;
        ASSERT_TRUE(sp_local_write_store_create("test_net_tmp/udp_rx", &lstore, &wiface) == 0);
        sp_endpoint_set_file_write_store(sp_net_endpoint(srv), &wiface);

        wait_connected_pair(cli, &cst, srv, &sst);

        uint8_t msg4k[4096];
        for (size_t i = 0; i < sizeof(msg4k); i++) msg4k[i] = (uint8_t)(i ^ 0x5Au);
        send_rpc_and_wait(cli, &cst, srv, SP_CH_MESSAGE, CMD_ECHO, msg4k, sizeof(msg4k), 5000u);
        ASSERT_TRUE(cst.rpc_len == sizeof(msg4k) && memcmp(cst.rpc_body, msg4k, sizeof(msg4k)) == 0);

        send_file_and_wait(cli, &cst, srv, src_path, 65536u, expected_sha);
        ASSERT_TRUE(sst.file_recv_count == 1u && strcmp(sst.file_recv_sha, expected_sha) == 0);

        sp_net_session_close(cli);
        sp_net_session_close(srv);
        sp_local_write_store_destroy(lstore);
    }

    /* 2. TCP TCP_LIGHT */
    {
        sp_link_profile_t tprof = sp_link_profile_tcp();
        sp_net_session_t *srv = NULL, *cli = NULL;
        ASSERT_TRUE(sp_net_tcp_server_start(0u, &tprof, &srv) == 0);
        ASSERT_TRUE(sp_net_tcp_client_connect("127.0.0.1", sp_net_local_port(srv), &tprof, &cli) == 0);

        net_state_t sst = {0}, cst = {0};
        sp_endpoint_listener_t sl = { .on_connected = on_net_connected, .on_file_receive_complete = on_net_frecv };
        sp_endpoint_listener_t cl = { .on_connected = on_net_connected, .on_rpc_response = on_net_rpc, .on_file_send_complete = on_net_fsend };
        sp_endpoint_set_listener(sp_net_endpoint(srv), &sl, &sst);
        sp_endpoint_set_listener(sp_net_endpoint(cli), &cl, &cst);
        sp_endpoint_register_handler(sp_net_endpoint(srv), CMD_ECHO, srv_echo_handler, NULL);

        sp_local_write_store_t *lstore = NULL;
        sp_file_write_store_t wiface;
        ASSERT_TRUE(sp_local_write_store_create("test_net_tmp/tcp_rx", &lstore, &wiface) == 0);
        sp_endpoint_set_file_write_store(sp_net_endpoint(srv), &wiface);

        wait_connected_pair(cli, &cst, srv, &sst);

        const char *hello = "C99-TCP-LIGHT-ECHO";
        send_rpc_and_wait(cli, &cst, srv, SP_CH_CONTROL, CMD_ECHO, (const uint8_t *)hello, strlen(hello), 5000u);
        ASSERT_TRUE(cst.rpc_len == strlen(hello) && memcmp(cst.rpc_body, hello, strlen(hello)) == 0);

        send_file_and_wait(cli, &cst, srv, src_path, 65536u, expected_sha);
        ASSERT_TRUE(sst.file_recv_count == 1u && strcmp(sst.file_recv_sha, expected_sha) == 0);
        ASSERT_TRUE(sp_net_endpoint(cli)->engine.channels[SP_CH_FILE].frames_retransmitted == 0u);

        sp_net_session_close(cli);
        sp_net_session_close(srv);
        sp_local_write_store_destroy(lstore);
    }

    remove("test_net_tmp/udp_rx/net_sample_256k.bin");
    remove("test_net_tmp/tcp_rx/net_sample_256k.bin");
    remove(src_path);
    sp_log_write(SP_LOG_INFO, "TestNet", "========== C99 本地 UDP/TCP 自测通过 ==========");
}

/* ==================== C99 客户端 ↔ Java DemoServerMain 跨端实测 ==================== */
static void run_java_interop_client(uint16_t udp_direct_port, uint16_t udp_lossy_port, uint16_t tcp_direct_port) {
    sp_log_write(SP_LOG_INFO, "Interop", "开始 C99 客户端 <-> Java DemoServerMain 跨端联调...");
    sp_mkdir("test_interop_tmp");
    const char *src_path = "test_interop_tmp/c_to_java_256k.bin";
    char expected_sha[65];
    create_test_file(src_path, 256u * 1024u + 257u, 77u, expected_sha);

    sp_link_profile_t uprof = sp_link_profile_udp();
    uprof.initial_rto_ms = 50u;
    uprof.min_rto_ms = 30u;
    uprof.max_rto_ms = 800u;
    uprof.max_retries = 16u;
    uprof.delayed_ack_ms = 10u;

    /* 1. UDP 直连 Java 服务端：8KB RPC + PUSH + 256KB 文件 */
    {
        sp_net_session_t *cli = NULL;
        ASSERT_TRUE(sp_net_udp_client_connect("127.0.0.1", udp_direct_port, &uprof, &cli) == 0);
        net_state_t cst = {0};
        sp_endpoint_listener_t cl = { .on_connected = on_net_connected, .on_rpc_response = on_net_rpc, .on_file_send_complete = on_net_fsend };
        sp_endpoint_set_listener(sp_net_endpoint(cli), &cl, &cst);
        wait_connected_pair(cli, &cst, NULL, NULL);

        send_rpc_and_wait(cli, &cst, NULL, SP_CH_CONTROL, CMD_RESET_DEMO_STATE, NULL, 0u, 5000u);

        uint8_t msg8k[8192];
        for (size_t i = 0; i < sizeof(msg8k); i++) msg8k[i] = (uint8_t)(i * 3u);
        send_rpc_and_wait(cli, &cst, NULL, SP_CH_MESSAGE, CMD_ECHO, msg8k, sizeof(msg8k), 5000u);
        ASSERT_TRUE(cst.rpc_len == sizeof(msg8k) && memcmp(cst.rpc_body, msg8k, sizeof(msg8k)) == 0);

        send_file_and_wait(cli, &cst, NULL, src_path, 65536u, expected_sha);
        sp_log_write(SP_LOG_INFO, "Interop", "[1/3] C99 -> Java UDP 直连 8KB RPC + 256KB 文件校验通过！");
        sp_net_session_close(cli);
    }

    /* 2. UDP 15% 丢包 + 25% 乱序代理连接 Java 服务端 */
    {
        sp_net_session_t *cli = NULL;
        ASSERT_TRUE(sp_net_udp_client_connect("127.0.0.1", udp_lossy_port, &uprof, &cli) == 0);
        net_state_t cst = {0};
        sp_endpoint_listener_t cl = { .on_connected = on_net_connected, .on_rpc_response = on_net_rpc, .on_file_send_complete = on_net_fsend };
        sp_endpoint_set_listener(sp_net_endpoint(cli), &cl, &cst);
        wait_connected_pair(cli, &cst, NULL, NULL);

        send_rpc_and_wait(cli, &cst, NULL, SP_CH_CONTROL, CMD_RESET_DEMO_STATE, NULL, 0u, 8000u);
        for (uint32_t i = 1u; i <= 10u; i++) {
            send_rpc_and_wait(cli, &cst, NULL, SP_CH_CONTROL, CMD_IDEMPOTENT_INC, NULL, 0u, 8000u);
            ASSERT_TRUE(cst.rpc_len == 4u && sp_read_u32_le(cst.rpc_body, 0) == i);
        }
        send_file_and_wait(cli, &cst, NULL, src_path, 65536u, expected_sha);
        uint64_t retx = sp_net_endpoint(cli)->engine.channels[SP_CH_FILE].frames_retransmitted;
        ASSERT_TRUE(retx > 0u);
        sp_log_write(SP_LOG_INFO, "Interop",
                     "[2/3] C99 -> Java 15%%丢包+25%%乱序代理 10次幂等RPC + 256KB文件通过！(retx=%llu)",
                     (unsigned long long)retx);
        sp_net_session_close(cli);
    }

    /* 3. TCP 直连 Java 服务端 (TCP_LIGHT) */
    {
        sp_link_profile_t tprof = sp_link_profile_tcp();
        sp_net_session_t *cli = NULL;
        ASSERT_TRUE(sp_net_tcp_client_connect("127.0.0.1", tcp_direct_port, &tprof, &cli) == 0);
        net_state_t cst = {0};
        sp_endpoint_listener_t cl = { .on_connected = on_net_connected, .on_rpc_response = on_net_rpc, .on_file_send_complete = on_net_fsend };
        sp_endpoint_set_listener(sp_net_endpoint(cli), &cl, &cst);
        wait_connected_pair(cli, &cst, NULL, NULL);

        uint8_t msg16k[16384];
        for (size_t i = 0; i < sizeof(msg16k); i++) msg16k[i] = (uint8_t)(i ^ 0xA5u);
        send_rpc_and_wait(cli, &cst, NULL, SP_CH_MESSAGE, CMD_ECHO, msg16k, sizeof(msg16k), 5000u);
        ASSERT_TRUE(cst.rpc_len == sizeof(msg16k) && memcmp(cst.rpc_body, msg16k, sizeof(msg16k)) == 0);

        send_file_and_wait(cli, &cst, NULL, src_path, 65536u, expected_sha);
        ASSERT_TRUE(sp_net_endpoint(cli)->engine.channels[SP_CH_FILE].frames_retransmitted == 0u);
        sp_log_write(SP_LOG_INFO, "Interop", "[3/3] C99 -> Java TCP(TCP_LIGHT) 16KB RPC + 256KB 文件校验通过！");
        sp_net_session_close(cli);
    }

    remove(src_path);
    sp_log_write(SP_LOG_INFO, "Interop", "========== C99 <-> Java 跨端联调全部通过 ==========");
}

int main(int argc, char **argv) {
    sp_log_set_level(SP_LOG_INFO);
    if (argc == 5 && strcmp(argv[1], "--java-interop") == 0) {
        uint16_t udp_direct = (uint16_t)atoi(argv[2]);
        uint16_t udp_lossy = (uint16_t)atoi(argv[3]);
        uint16_t tcp_direct = (uint16_t)atoi(argv[4]);
        run_java_interop_client(udp_direct, udp_lossy, tcp_direct);
        return 0;
    }
    run_c_self_network_tests();
    return 0;
}
