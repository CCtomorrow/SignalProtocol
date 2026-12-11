#include "sp/sp_cpp.hpp"

#include <cassert>
#include <cstring>
#include <vector>

struct WrapperState {
    bool connected = false;
    bool gotResp = false;
    uint32_t lastReqId = 0;
    std::vector<uint8_t> lastBody;
};

static int cpp_echo_handler(
    uint16_t /*cmd_id*/,
    const uint8_t *req_body,
    size_t req_len,
    uint8_t *out_status,
    uint8_t *out_resp_buf,
    size_t resp_cap,
    size_t *out_resp_len,
    void * /*user_ctx*/) {
    if (req_len > resp_cap) {
        return -1;
    }
    *out_status = SP_L4_OK;
    if (req_len > 0) {
        std::memcpy(out_resp_buf, req_body, req_len);
    }
    *out_resp_len = req_len;
    return 0;
}

int main() {
    sp_log_set_level(SP_LOG_INFO);
    sp_link_profile_t prof = sp_link_profile_udp();

    sp::Endpoint client(prof);
    sp::Endpoint server(prof);

    WrapperState cState;
    WrapperState sState;

    sp_endpoint_listener_t cl{};
    cl.on_connected = [](uint16_t, void *ctx) { static_cast<WrapperState *>(ctx)->connected = true; };
    cl.on_rpc_response = [](uint32_t reqId, uint8_t status, uint16_t, const uint8_t *body, size_t len, void *ctx) {
        auto *st = static_cast<WrapperState *>(ctx);
        if (st->lastReqId == reqId && status == SP_L4_OK) {
            st->lastBody.assign(body, body + len);
            st->gotResp = true;
        }
    };

    sp_endpoint_listener_t sl{};
    sl.on_connected = [](uint16_t, void *ctx) { static_cast<WrapperState *>(ctx)->connected = true; };

    client.setListener(cl, &cState);
    server.setListener(sl, &sState);
    sp_endpoint_register_handler(server.raw(), 0x0042u, cpp_echo_handler, nullptr);

    client.connectWithSessionId(777u, 0u);
    std::vector<uint8_t> tx(SP_MAX_FRAME_SIZE);
    for (int t = 1; t <= 10; t++) {
        uint64_t now = static_cast<uint64_t>(t) * 10u;
        size_t n;
        while ((n = client.pollTransmit(tx.data(), tx.size(), now)) > 0) {
            server.feedBytes(tx.data(), n, now);
        }
        while ((n = server.pollTransmit(tx.data(), tx.size(), now)) > 0) {
            client.feedBytes(tx.data(), n, now);
        }
        client.tick(now);
        server.tick(now);
        if (t == 3) {
            assert(cState.connected && sState.connected);
            std::vector<uint8_t> payload = {'h', 'i', '-', 'c', '+', '+'};
            cState.lastReqId = client.sendRequest(SP_CH_CONTROL, 0x0042u, payload, 1000u, now);
        }
    }

    assert(cState.gotResp);
    assert(cState.lastBody == (std::vector<uint8_t>{'h', 'i', '-', 'c', '+', '+'}));
    sp_log_write(SP_LOG_INFO, "TestCpp", "C++17 RAII 封装回环测试通过！");
    return 0;
}
