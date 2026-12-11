#ifndef _WIN32
#define _POSIX_C_SOURCE 200809L
#endif

#include "sp/sp_platform.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <direct.h>
#else
#include <sys/stat.h>
#include <sys/types.h>
#endif

static int seek64(FILE *fp, uint64_t off) {
#ifdef _WIN32
    return _fseeki64(fp, (__int64)off, SEEK_SET);
#else
    return fseeko(fp, (off_t)off, SEEK_SET);
#endif
}

static int64_t tell_size_fp(FILE *fp) {
#ifdef _WIN32
    if (_fseeki64(fp, 0, SEEK_END) != 0) return -1;
    return (int64_t)_ftelli64(fp);
#else
    if (fseeko(fp, 0, SEEK_END) != 0) return -1;
    return (int64_t)ftello(fp);
#endif
}

static void ensure_dir_recursive(const char *dir) {
    char tmp[512];
    size_t len = strlen(dir);
    if (len == 0 || len >= sizeof(tmp)) {
        return;
    }
    memcpy(tmp, dir, len + 1u);
    for (size_t i = 1; i < len; i++) {
        if (tmp[i] == '/' || tmp[i] == '\\') {
            char saved = tmp[i];
            if (i == 2 && tmp[1] == ':') {
                continue;
            }
            tmp[i] = '\0';
#ifdef _WIN32
            _mkdir(tmp);
#else
            mkdir(tmp, 0755);
#endif
            tmp[i] = saved;
        }
    }
#ifdef _WIN32
    _mkdir(tmp);
#else
    mkdir(tmp, 0755);
#endif
}

static const char *extract_basename(const char *raw) {
    if (!raw || raw[0] == '\0') {
        return NULL;
    }
    const char *last = raw;
    for (const char *p = raw; *p != '\0'; p++) {
        if (*p == '/' || *p == '\\') {
            last = p + 1;
        }
    }
    if (last[0] == '\0' || strcmp(last, ".") == 0 || strcmp(last, "..") == 0) {
        return NULL;
    }
    return last;
}

static int compute_file_sha256(FILE *fp, uint8_t out_sha256[32], uint64_t *out_size) {
    if (seek64(fp, 0) != 0) {
        return -1;
    }
    sp_sha256_ctx_t ctx;
    sp_sha256_init(&ctx);
    uint8_t buf[65536];
    uint64_t total = 0;
    size_t n;
    while ((n = fread(buf, 1u, sizeof(buf), fp)) > 0) {
        sp_sha256_update(&ctx, buf, n);
        total += (uint64_t)n;
    }
    if (ferror(fp)) {
        return -1;
    }
    sp_sha256_final(&ctx, out_sha256);
    if (out_size) {
        *out_size = total;
    }
    return 0;
}

/* ==================== 只读文件句柄实现 ==================== */
typedef struct {
    FILE    *fp;
    char     file_name[260];
    uint64_t total_size;
    uint8_t  sha256[32];
} local_read_ctx_t;

static const char *local_read_name(void *ctx) {
    return ((local_read_ctx_t *)ctx)->file_name;
}

static uint64_t local_read_size(void *ctx) {
    return ((local_read_ctx_t *)ctx)->total_size;
}

static const uint8_t *local_read_sha(void *ctx) {
    return ((local_read_ctx_t *)ctx)->sha256;
}

static int local_read_at(void *ctx, uint64_t offset, uint8_t *dst, size_t len) {
    local_read_ctx_t *rc = (local_read_ctx_t *)ctx;
    if (seek64(rc->fp, offset) != 0) {
        return -1;
    }
    return fread(dst, 1u, len, rc->fp) == len ? 0 : -1;
}

static void local_read_close(void *ctx) {
    local_read_ctx_t *rc = (local_read_ctx_t *)ctx;
    if (rc) {
        if (rc->fp) {
            fclose(rc->fp);
            rc->fp = NULL;
        }
        free(rc);
    }
}

int sp_local_file_open_read(const char *path, sp_file_read_handle_t *out_handle) {
    if (!path || !out_handle) {
        return -1;
    }
    const char *base = extract_basename(path);
    if (!base || strlen(base) >= sizeof(((local_read_ctx_t *)0)->file_name)) {
        return -1;
    }
    FILE *fp = fopen(path, "rb");
    if (!fp) {
        return -1;
    }
    local_read_ctx_t *rc = (local_read_ctx_t *)calloc(1u, sizeof(local_read_ctx_t));
    if (!rc) {
        fclose(fp);
        return -1;
    }
    rc->fp = fp;
    snprintf(rc->file_name, sizeof(rc->file_name), "%s", base);
    if (compute_file_sha256(fp, rc->sha256, &rc->total_size) != 0) {
        fclose(fp);
        free(rc);
        return -1;
    }

    out_handle->ctx = rc;
    out_handle->file_name = local_read_name;
    out_handle->total_size = local_read_size;
    out_handle->sha256 = local_read_sha;
    out_handle->read_at = local_read_at;
    out_handle->close = local_read_close;
    return 0;
}

void sp_local_file_close_read(sp_file_read_handle_t *handle) {
    if (handle && handle->close && handle->ctx) {
        handle->close(handle->ctx);
        handle->ctx = NULL;
    }
}

/* ==================== 可写断点文件存储实现 ==================== */
struct sp_local_write_store {
    char     receive_dir[512];
    char     expected_sha_hex[65];
    uint64_t expected_total_size;
    uint32_t expected_chunk_size;
    char     target_path[768];
    char     part_path[780];
    char     meta_path[780];
    char     last_saved_path[768];
    FILE    *part_fp;
    uint32_t committed_next_chunk;
    int32_t  corrupt_once_chunk_idx;
};

static void local_close_active(void *ctx) {
    sp_local_write_store_t *st = (sp_local_write_store_t *)ctx;
    if (st && st->part_fp) {
        fclose(st->part_fp);
        st->part_fp = NULL;
    }
}

static int save_meta_file(sp_local_write_store_t *st, uint32_t next_chunk) {
    FILE *mfp = fopen(st->meta_path, "wb");
    if (!mfp) {
        return -1;
    }
    fprintf(mfp, "%s\n%llu\n%u\n%u\n",
            st->expected_sha_hex,
            (unsigned long long)st->expected_total_size,
            st->expected_chunk_size,
            next_chunk);
    fclose(mfp);
    return 0;
}

static uint32_t load_or_reset_meta(sp_local_write_store_t *st) {
    FILE *mfp = fopen(st->meta_path, "rb");
    FILE *pfp = fopen(st->part_path, "rb");
    uint32_t resume_chunk = 0;

    if (mfp && pfp) {
        char sha_line[128] = {0};
        unsigned long long sz = 0;
        unsigned int csz = 0;
        unsigned int next_c = 0;
        if (fscanf(mfp, "%127s\n%llu\n%u\n%u", sha_line, &sz, &csz, &next_c) == 4
                && strcmp(sha_line, st->expected_sha_hex) == 0
                && (uint64_t)sz == st->expected_total_size
                && (uint32_t)csz == st->expected_chunk_size) {
            int64_t part_sz = tell_size_fp(pfp);
            uint64_t min_bytes = (uint64_t)next_c * (uint64_t)st->expected_chunk_size;
            if (min_bytes > st->expected_total_size) {
                min_bytes = st->expected_total_size;
            }
            if (part_sz >= 0 && (uint64_t)part_sz >= min_bytes) {
                resume_chunk = (uint32_t)next_c;
            }
        }
    }
    if (mfp) fclose(mfp);
    if (pfp) fclose(pfp);

    if (resume_chunk == 0) {
        save_meta_file(st, 0u);
    }
    return resume_chunk;
}

static int local_open_or_resume(
    void          *ctx,
    const char    *file_name,
    const uint8_t  sha256[32],
    uint64_t       total_size,
    uint32_t       chunk_size,
    uint32_t      *out_resume_chunk) {
    sp_local_write_store_t *st = (sp_local_write_store_t *)ctx;
    local_close_active(st);

    const char *safe = extract_basename(file_name);
    if (!safe || chunk_size == 0) {
        return -1;
    }

    sp_bytes_to_hex(sha256, 32u, st->expected_sha_hex);
    st->expected_total_size = total_size;
    st->expected_chunk_size = chunk_size;

    snprintf(st->target_path, sizeof(st->target_path), "%s/%s", st->receive_dir, safe);
    snprintf(st->part_path, sizeof(st->part_path), "%s/%s.part", st->receive_dir, safe);
    snprintf(st->meta_path, sizeof(st->meta_path), "%s/%s.meta", st->receive_dir, safe);

    uint32_t resume_chunk = load_or_reset_meta(st);
    st->committed_next_chunk = resume_chunk;
    st->part_fp = fopen(st->part_path, resume_chunk == 0 ? "wb+" : "rb+");
    if (!st->part_fp) {
        return -1;
    }
    if (out_resume_chunk) {
        *out_resume_chunk = resume_chunk;
    }
    return 0;
}

static int local_write_at(void *ctx, uint64_t offset, const uint8_t *data, size_t len) {
    sp_local_write_store_t *st = (sp_local_write_store_t *)ctx;
    if (!st->part_fp) {
        return -1;
    }
    if (seek64(st->part_fp, offset) != 0) {
        return -1;
    }
    return fwrite(data, 1u, len, st->part_fp) == len ? 0 : -1;
}

static int local_flush_and_crc32(void *ctx, uint64_t offset, uint32_t len, uint32_t *out_crc32) {
    sp_local_write_store_t *st = (sp_local_write_store_t *)ctx;
    if (!st->part_fp || !out_crc32) {
        return -1;
    }
    int32_t chunk_idx = (st->expected_chunk_size > 0) ? (int32_t)(offset / st->expected_chunk_size) : -1;
    if (st->corrupt_once_chunk_idx >= 0 && st->corrupt_once_chunk_idx == chunk_idx) {
        st->corrupt_once_chunk_idx = -1;
        if (seek64(st->part_fp, offset) == 0) {
            int orig = fgetc(st->part_fp);
            if (orig != EOF) {
                seek64(st->part_fp, offset);
                fputc(orig ^ 0xFF, st->part_fp);
            }
        }
    }

    fflush(st->part_fp);
    int64_t fsz = tell_size_fp(st->part_fp);
    if (fsz < 0 || (uint64_t)fsz < offset + len) {
        return -1;
    }

    if (seek64(st->part_fp, offset) != 0) {
        return -1;
    }
    uint8_t *buf = (uint8_t *)malloc(len > 0 ? len : 1u);
    if (!buf) {
        return -1;
    }
    int rc = (len == 0 || fread(buf, 1u, len, st->part_fp) == len) ? 0 : -1;
    if (rc == 0) {
        *out_crc32 = sp_crc32_ieee(buf, len);
    }
    free(buf);
    return rc;
}

static int local_commit_chunk(void *ctx, uint32_t next_chunk_idx) {
    sp_local_write_store_t *st = (sp_local_write_store_t *)ctx;
    st->committed_next_chunk = next_chunk_idx;
    return save_meta_file(st, next_chunk_idx);
}

static int local_verify_and_finalize(void *ctx, uint64_t expected_size, const uint8_t expected_sha256[32], bool *out_ok) {
    sp_local_write_store_t *st = (sp_local_write_store_t *)ctx;
    if (!out_ok) {
        return -1;
    }
    *out_ok = false;
    local_close_active(st);

    FILE *fp = fopen(st->part_path, "rb");
    if (!fp) {
        return -1;
    }
    uint8_t actual_sha[32];
    uint64_t actual_size = 0;
    int sha_rc = compute_file_sha256(fp, actual_sha, &actual_size);
    fclose(fp);

    if (sha_rc != 0 || actual_size != expected_size || memcmp(actual_sha, expected_sha256, 32u) != 0) {
        *out_ok = false;
        return 0;
    }

#ifdef _WIN32
    if (!MoveFileExA(st->part_path, st->target_path, MOVEFILE_REPLACE_EXISTING)) {
        return -1;
    }
#else
    if (rename(st->part_path, st->target_path) != 0) {
        return -1;
    }
#endif
    remove(st->meta_path);
    snprintf(st->last_saved_path, sizeof(st->last_saved_path), "%s", st->target_path);
    *out_ok = true;
    return 0;
}

static uint32_t local_committed_next_chunk(void *ctx) {
    return ((sp_local_write_store_t *)ctx)->committed_next_chunk;
}

int sp_local_write_store_create(const char *receive_dir, sp_local_write_store_t **out_store, sp_file_write_store_t *out_iface) {
    if (!receive_dir || !out_store || !out_iface) {
        return -1;
    }
    ensure_dir_recursive(receive_dir);
    sp_local_write_store_t *st = (sp_local_write_store_t *)calloc(1u, sizeof(sp_local_write_store_t));
    if (!st) {
        return -1;
    }
    snprintf(st->receive_dir, sizeof(st->receive_dir), "%s", receive_dir);
    st->corrupt_once_chunk_idx = -1;

    out_iface->ctx = st;
    out_iface->open_or_resume = local_open_or_resume;
    out_iface->write_at = local_write_at;
    out_iface->flush_and_crc32 = local_flush_and_crc32;
    out_iface->commit_chunk = local_commit_chunk;
    out_iface->verify_and_finalize = local_verify_and_finalize;
    out_iface->committed_next_chunk_idx = local_committed_next_chunk;
    out_iface->close_active = local_close_active;

    *out_store = st;
    return 0;
}

void sp_local_write_store_destroy(sp_local_write_store_t *store) {
    if (!store) {
        return;
    }
    local_close_active(store);
    free(store);
}

void sp_local_write_store_set_corrupt_once(sp_local_write_store_t *store, int32_t chunk_idx) {
    if (store) {
        store->corrupt_once_chunk_idx = chunk_idx;
    }
}

const char *sp_local_write_store_last_saved_path(const sp_local_write_store_t *store) {
    return store ? store->last_saved_path : "";
}
