#ifndef _WIN32
#define _POSIX_C_SOURCE 200809L
#endif

#include "sp/sp_platform.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
typedef SOCKET sp_sock_t;
#define SP_INVALID_SOCK INVALID_SOCKET
#define sp_sock_close(s) closesocket(s)
#else
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
typedef int sp_sock_t;
#define SP_INVALID_SOCK (-1)
#define sp_sock_close(s) close(s)
#endif

/* ==================== 统一日志封装 ==================== */
static sp_log_level_t g_log_level = SP_LOG_INFO;

static const char *level_name(sp_log_level_t lvl) {
    switch (lvl) {
    case SP_LOG_TRACE: return "TRACE";
    case SP_LOG_DEBUG: return "DEBUG";
    case SP_LOG_INFO:  return "INFO";
    case SP_LOG_WARN:  return "WARN";
    case SP_LOG_ERROR: return "ERROR";
    default:           return "OFF";
    }
}

void sp_log_set_level(sp_log_level_t level) {
    g_log_level = level;
}

sp_log_level_t sp_log_get_level(void) {
    return g_log_level;
}

void sp_log_core_callback(sp_log_level_t level, const char *tag, const char *message, void *user_ctx) {
    (void)user_ctx;
    if (level < g_log_level || g_log_level == SP_LOG_OFF) {
        return;
    }
    uint64_t ms = sp_monotonic_ms();
    fprintf(stderr, "[%llu ms] [%s] [%s] %s\n",
            (unsigned long long)ms,
            level_name(level),
            tag ? tag : "SP",
            message ? message : "");
}

void sp_log_write(sp_log_level_t level, const char *tag, const char *fmt, ...) {
    if (level < g_log_level || g_log_level == SP_LOG_OFF) {
        return;
    }
    char buf[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    sp_log_core_callback(level, tag, buf, NULL);
}

/* ==================== 单调时钟 ==================== */
uint64_t sp_monotonic_ms(void) {
#ifdef _WIN32
    static LARGE_INTEGER freq = {0};
    if (freq.QuadPart == 0) {
        QueryPerformanceFrequency(&freq);
    }
    LARGE_INTEGER counter;
    QueryPerformanceCounter(&counter);
    return (uint64_t)((counter.QuadPart * 1000LL) / freq.QuadPart);
#else
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
#endif
}

void sp_sleep_ms(uint32_t ms) {
#ifdef _WIN32
    Sleep(ms);
#else
    struct timespec req;
    req.tv_sec = (time_t)(ms / 1000u);
    req.tv_nsec = (long)(ms % 1000u) * 1000000L;
    nanosleep(&req, NULL);
#endif
}

/* ==================== 跨平台 Socket 辅助 ==================== */
static int ensure_wsa(void) {
#ifdef _WIN32
    static bool inited = false;
    if (!inited) {
        WSADATA wsa;
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
            return -1;
        }
        inited = true;
    }
#endif
    return 0;
}

static int set_nonblocking(sp_sock_t s) {
#ifdef _WIN32
    u_long mode = 1;
    return ioctlsocket(s, FIONBIO, &mode) == 0 ? 0 : -1;
#else
    int flags = fcntl(s, F_GETFL, 0);
    if (flags < 0) return -1;
    return fcntl(s, F_SETFL, flags | O_NONBLOCK) == 0 ? 0 : -1;
#endif
}

static bool last_sock_would_block(void) {
#ifdef _WIN32
    int err = WSAGetLastError();
    return err == WSAEWOULDBLOCK;
#else
    return errno == EAGAIN || errno == EWOULDBLOCK;
#endif
}

static void set_tcp_nodelay(sp_sock_t s) {
    int one = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof(one));
}

static uint16_t query_bound_port(sp_sock_t s) {
    struct sockaddr_in addr;
    socklen_t len = (socklen_t)sizeof(addr);
    if (getsockname(s, (struct sockaddr *)&addr, &len) != 0) {
        return 0;
    }
    return ntohs(addr.sin_port);
}

typedef enum {
    SP_NET_UDP_SERVER = 0,
    SP_NET_UDP_CLIENT = 1,
    SP_NET_TCP_SERVER = 2,
    SP_NET_TCP_CLIENT = 3
} sp_net_kind_t;

struct sp_net_session {
    sp_net_kind_t      kind;
    sp_sock_t          sock;
    sp_sock_t          listen_sock;
    struct sockaddr_in peer_addr;
    bool               has_peer;
    uint16_t           local_port;
    sp_endpoint_t      ep;
    uint8_t            tx_buf[SP_MAX_FRAME_SIZE];
};

static int alloc_session(sp_net_kind_t kind, const sp_link_profile_t *profile, sp_net_session_t **out_s) {
    sp_net_session_t *s = (sp_net_session_t *)calloc(1u, sizeof(sp_net_session_t));
    if (!s) {
        return -1;
    }
    s->kind = kind;
    s->sock = SP_INVALID_SOCK;
    s->listen_sock = SP_INVALID_SOCK;
    if (sp_endpoint_init(&s->ep, profile, sp_log_core_callback, NULL) != 0) {
        free(s);
        return -1;
    }
    *out_s = s;
    return 0;
}

int sp_net_udp_server_start(uint16_t listen_port, const sp_link_profile_t *profile, sp_net_session_t **out_session) {
    if (!out_session || ensure_wsa() != 0) return -1;
    sp_link_profile_t p = profile ? *profile : sp_link_profile_udp();

    sp_sock_t fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd == SP_INVALID_SOCK) return -1;

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(listen_port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || set_nonblocking(fd) != 0) {
        sp_sock_close(fd);
        return -1;
    }

    sp_net_session_t *s = NULL;
    if (alloc_session(SP_NET_UDP_SERVER, &p, &s) != 0) {
        sp_sock_close(fd);
        return -1;
    }
    s->sock = fd;
    s->local_port = query_bound_port(fd);
    *out_session = s;
    return 0;
}

int sp_net_udp_client_connect(const char *host, uint16_t port, const sp_link_profile_t *profile, sp_net_session_t **out_session) {
    if (!host || !out_session || ensure_wsa() != 0) return -1;
    sp_link_profile_t p = profile ? *profile : sp_link_profile_udp();

    sp_sock_t fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd == SP_INVALID_SOCK) return -1;

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    if (inet_pton(AF_INET, host, &addr.sin_addr) != 1 || set_nonblocking(fd) != 0) {
        sp_sock_close(fd);
        return -1;
    }

    sp_net_session_t *s = NULL;
    if (alloc_session(SP_NET_UDP_CLIENT, &p, &s) != 0) {
        sp_sock_close(fd);
        return -1;
    }
    s->sock = fd;
    s->peer_addr = addr;
    s->has_peer = true;
    s->local_port = query_bound_port(fd);

    uint64_t now = sp_monotonic_ms();
    sp_endpoint_connect(&s->ep, now);
    sp_net_flush_tx(s);
    *out_session = s;
    return 0;
}

int sp_net_tcp_server_start(uint16_t listen_port, const sp_link_profile_t *profile, sp_net_session_t **out_session) {
    if (!out_session || ensure_wsa() != 0) return -1;
    sp_link_profile_t p = profile ? *profile : sp_link_profile_tcp();

    sp_sock_t lfd = socket(AF_INET, SOCK_STREAM, 0);
    if (lfd == SP_INVALID_SOCK) return -1;
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, (const char *)&one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(listen_port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) != 0
            || listen(lfd, 4) != 0
            || set_nonblocking(lfd) != 0) {
        sp_sock_close(lfd);
        return -1;
    }

    sp_net_session_t *s = NULL;
    if (alloc_session(SP_NET_TCP_SERVER, &p, &s) != 0) {
        sp_sock_close(lfd);
        return -1;
    }
    s->listen_sock = lfd;
    s->local_port = query_bound_port(lfd);
    *out_session = s;
    return 0;
}

int sp_net_tcp_client_connect(const char *host, uint16_t port, const sp_link_profile_t *profile, sp_net_session_t **out_session) {
    if (!host || !out_session || ensure_wsa() != 0) return -1;
    sp_link_profile_t p = profile ? *profile : sp_link_profile_tcp();

    sp_sock_t fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd == SP_INVALID_SOCK) return -1;

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    if (inet_pton(AF_INET, host, &addr.sin_addr) != 1
            || connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0
            || set_nonblocking(fd) != 0) {
        sp_sock_close(fd);
        return -1;
    }
    set_tcp_nodelay(fd);

    sp_net_session_t *s = NULL;
    if (alloc_session(SP_NET_TCP_CLIENT, &p, &s) != 0) {
        sp_sock_close(fd);
        return -1;
    }
    s->sock = fd;
    s->local_port = query_bound_port(fd);

    uint64_t now = sp_monotonic_ms();
    sp_endpoint_connect(&s->ep, now);
    sp_net_flush_tx(s);
    *out_session = s;
    return 0;
}

uint16_t sp_net_local_port(const sp_net_session_t *session) {
    return session ? session->local_port : 0u;
}

sp_endpoint_t *sp_net_endpoint(sp_net_session_t *session) {
    return session ? &session->ep : NULL;
}

int sp_net_flush_tx(sp_net_session_t *session) {
    if (!session) return -1;
    uint64_t now = sp_monotonic_ms();
    size_t n;
    while ((n = sp_endpoint_poll_transmit(&session->ep, session->tx_buf, sizeof(session->tx_buf), now)) > 0) {
        if (session->kind == SP_NET_UDP_SERVER || session->kind == SP_NET_UDP_CLIENT) {
            if (!session->has_peer || session->sock == SP_INVALID_SOCK) {
                continue;
            }
            sendto(session->sock, (const char *)session->tx_buf, (int)n, 0,
                   (const struct sockaddr *)&session->peer_addr, (socklen_t)sizeof(session->peer_addr));
        } else {
            if (session->sock == SP_INVALID_SOCK) {
                continue;
            }
            size_t sent = 0;
            while (sent < n) {
                int w = send(session->sock, (const char *)(session->tx_buf + sent), (int)(n - sent), 0);
                if (w > 0) {
                    sent += (size_t)w;
                } else if (last_sock_would_block()) {
                    sp_sleep_ms(1u);
                } else {
                    break;
                }
            }
        }
    }
    return 0;
}

int sp_net_poll(sp_net_session_t *session, uint32_t timeout_ms) {
    if (!session) return -1;
    sp_net_flush_tx(session);

    fd_set readfds;
    FD_ZERO(&readfds);
    int maxfd = 0;

    if (session->listen_sock != SP_INVALID_SOCK) {
        FD_SET(session->listen_sock, &readfds);
#ifndef _WIN32
        if ((int)session->listen_sock > maxfd) maxfd = (int)session->listen_sock;
#endif
    }
    if (session->sock != SP_INVALID_SOCK) {
        FD_SET(session->sock, &readfds);
#ifndef _WIN32
        if ((int)session->sock > maxfd) maxfd = (int)session->sock;
#endif
    }

    struct timeval tv;
    tv.tv_sec = (long)(timeout_ms / 1000u);
    tv.tv_usec = (long)((timeout_ms % 1000u) * 1000u);
    int ready = select(maxfd + 1, &readfds, NULL, NULL, &tv);

    uint64_t now = sp_monotonic_ms();
    if (ready > 0) {
        if (session->listen_sock != SP_INVALID_SOCK && FD_ISSET(session->listen_sock, &readfds)) {
            sp_sock_t accepted = accept(session->listen_sock, NULL, NULL);
            if (accepted != SP_INVALID_SOCK) {
                if (session->sock != SP_INVALID_SOCK) {
                    sp_sock_close(session->sock);
                }
                set_nonblocking(accepted);
                set_tcp_nodelay(accepted);
                sp_frame_parser_reset(&session->ep.engine.parser);
                session->sock = accepted;
            }
        }

        if (session->sock != SP_INVALID_SOCK && FD_ISSET(session->sock, &readfds)) {
            uint8_t rx_buf[8192];
            if (session->kind == SP_NET_UDP_SERVER || session->kind == SP_NET_UDP_CLIENT) {
                for (;;) {
                    struct sockaddr_in from;
                    socklen_t from_len = (socklen_t)sizeof(from);
                    int r = recvfrom(session->sock, (char *)rx_buf, (int)sizeof(rx_buf), 0,
                                     (struct sockaddr *)&from, &from_len);
                    if (r > 0) {
                        if (session->kind == SP_NET_UDP_SERVER) {
                            session->peer_addr = from;
                            session->has_peer = true;
                        }
                        sp_endpoint_feed_bytes(&session->ep, rx_buf, (size_t)r, sp_monotonic_ms());
                    } else {
                        break;
                    }
                }
            } else {
                for (;;) {
                    int r = recv(session->sock, (char *)rx_buf, (int)sizeof(rx_buf), 0);
                    if (r > 0) {
                        sp_endpoint_feed_bytes(&session->ep, rx_buf, (size_t)r, sp_monotonic_ms());
                    } else if (r == 0) {
                        sp_sock_close(session->sock);
                        session->sock = SP_INVALID_SOCK;
                        sp_frame_parser_reset(&session->ep.engine.parser);
                        break;
                    } else {
                        if (!last_sock_would_block()) {
                            sp_sock_close(session->sock);
                            session->sock = SP_INVALID_SOCK;
                        }
                        break;
                    }
                }
            }
        }
        now = sp_monotonic_ms();
    }

    sp_endpoint_tick(&session->ep, now);
    sp_net_flush_tx(session);
    return 0;
}

void sp_net_session_close(sp_net_session_t *session) {
    if (!session) return;
    sp_endpoint_close(&session->ep, sp_monotonic_ms());
    sp_net_flush_tx(session);
    if (session->sock != SP_INVALID_SOCK) {
        sp_sock_close(session->sock);
        session->sock = SP_INVALID_SOCK;
    }
    if (session->listen_sock != SP_INVALID_SOCK) {
        sp_sock_close(session->listen_sock);
        session->listen_sock = SP_INVALID_SOCK;
    }
    sp_endpoint_destroy(&session->ep);
    free(session);
}
