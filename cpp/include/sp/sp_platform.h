#ifndef SP_PLATFORM_H
#define SP_PLATFORM_H

#include "sp_endpoint.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ==================== 统一日志封装（外层与测试代码禁止直调 printf） ==================== */
void sp_log_set_level(sp_log_level_t level);
sp_log_level_t sp_log_get_level(void);
void sp_log_write(sp_log_level_t level, const char *tag, const char *fmt, ...);
void sp_log_core_callback(sp_log_level_t level, const char *tag, const char *message, void *user_ctx);

/* ==================== 单调时钟 ==================== */
uint64_t sp_monotonic_ms(void);
void     sp_sleep_ms(uint32_t ms);

/* ==================== 本地文件系统 FileStore（.part + .meta 断点续传） ==================== */
int  sp_local_file_open_read(const char *path, sp_file_read_handle_t *out_handle);
void sp_local_file_close_read(sp_file_read_handle_t *handle);

typedef struct sp_local_write_store sp_local_write_store_t;

int  sp_local_write_store_create(const char *receive_dir, sp_local_write_store_t **out_store, sp_file_write_store_t *out_iface);
void sp_local_write_store_destroy(sp_local_write_store_t *store);
void sp_local_write_store_set_corrupt_once(sp_local_write_store_t *store, int32_t chunk_idx);
const char *sp_local_write_store_last_saved_path(const sp_local_write_store_t *store);

/* ==================== 跨平台 UDP / TCP 非阻塞传输适配 ==================== */
typedef struct sp_net_session sp_net_session_t;

int  sp_net_udp_server_start(uint16_t listen_port, const sp_link_profile_t *profile, sp_net_session_t **out_session);
int  sp_net_udp_client_connect(const char *host, uint16_t port, const sp_link_profile_t *profile, sp_net_session_t **out_session);
int  sp_net_tcp_server_start(uint16_t listen_port, const sp_link_profile_t *profile, sp_net_session_t **out_session);
int  sp_net_tcp_client_connect(const char *host, uint16_t port, const sp_link_profile_t *profile, sp_net_session_t **out_session);

uint16_t       sp_net_local_port(const sp_net_session_t *session);
sp_endpoint_t *sp_net_endpoint(sp_net_session_t *session);
int            sp_net_poll(sp_net_session_t *session, uint32_t timeout_ms);
int            sp_net_flush_tx(sp_net_session_t *session);
void           sp_net_session_close(sp_net_session_t *session);

#ifdef __cplusplus
}
#endif

#endif /* SP_PLATFORM_H */
