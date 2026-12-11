#ifndef SP_CPP_HPP
#define SP_CPP_HPP

#include "sp_platform.h"

#include <cstdint>
#include <stdexcept>
#include <string>
#include <vector>

namespace sp {

/**
 * 可选 C++17 RAII 薄封装：直接包装纯 C99 的 {@code sp_endpoint_t}。
 */
class Endpoint {
public:
    explicit Endpoint(const sp_link_profile_t &profile, sp_logger_fn logger = sp_log_core_callback, void *loggerCtx = nullptr) {
        if (sp_endpoint_init(&ep_, &profile, logger, loggerCtx) != 0) {
            throw std::runtime_error("sp_endpoint_init failed");
        }
    }

    ~Endpoint() {
        sp_endpoint_destroy(&ep_);
    }

    Endpoint(const Endpoint &) = delete;
    Endpoint &operator=(const Endpoint &) = delete;

    void setListener(const sp_endpoint_listener_t &listener, void *userCtx = nullptr) {
        sp_endpoint_set_listener(&ep_, &listener, userCtx);
    }

    void connect(uint64_t nowMs) {
        sp_endpoint_connect(&ep_, nowMs);
    }

    void connectWithSessionId(uint16_t sid, uint64_t nowMs) {
        sp_endpoint_connect_with_sid(&ep_, sid, nowMs);
    }

    int feedBytes(const uint8_t *data, size_t len, uint64_t nowMs) {
        return sp_endpoint_feed_bytes(&ep_, data, len, nowMs);
    }

    void tick(uint64_t nowMs) {
        sp_endpoint_tick(&ep_, nowMs);
    }

    size_t pollTransmit(uint8_t *outBuf, size_t outCap, uint64_t nowMs) {
        return sp_endpoint_poll_transmit(&ep_, outBuf, outCap, nowMs);
    }

    uint32_t sendRequest(uint8_t ch, uint16_t cmdId, const std::vector<uint8_t> &body, uint32_t timeoutMs, uint64_t nowMs) {
        uint32_t reqId = 0;
        if (sp_endpoint_send_request(&ep_, ch, cmdId, body.data(), body.size(), timeoutMs, nowMs, &reqId) != 0) {
            throw std::runtime_error("sp_endpoint_send_request failed");
        }
        return reqId;
    }

    void push(uint8_t ch, uint16_t cmdId, const std::vector<uint8_t> &body, bool reliable, uint64_t nowMs) {
        if (sp_endpoint_push(&ep_, ch, cmdId, body.data(), body.size(), reliable, nowMs) != 0) {
            throw std::runtime_error("sp_endpoint_push failed");
        }
    }

    sp_endpoint_t *raw() {
        return &ep_;
    }

private:
    sp_endpoint_t ep_{};
};

} // namespace sp

#endif /* SP_CPP_HPP */
