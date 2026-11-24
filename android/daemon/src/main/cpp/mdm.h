#ifndef TEKIT_MDM_H
#define TEKIT_MDM_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint32_t app_id;
    const char *name;
    const char *package_name;
    const char *download_url;
    uint32_t version_code;
    const char *version_name;
    uint64_t size;
    uint32_t rating;
    const char *signature;
    const char *md5;
} mdm_app;

typedef struct {
    uint32_t app_id;
    const char *name;
    const char *package_name;
    const char *icon_url;
    const char *download_url;
    uint64_t size;
    uint32_t version_code;
    const char *version_name;
    uint32_t rating;
    uint32_t app_type;
    uint32_t force_install;
    uint32_t force_install_rank;
    uint32_t type;
} mdm_remote_app;

/* All functions return TK_OK or a TK_ERR_* code and fill err on failure. */
int mdm_upsert(const char *own_package, const mdm_app *app, uint64_t *row_id, char *err, size_t err_size);
int mdm_remove(const char *own_package, const char *package_name, uint32_t *deleted, char *err, size_t err_size);
int mdm_remote_insert(const char *own_package, const mdm_remote_app *app, uint64_t *row_id, char *err, size_t err_size);
int mdm_hide_app(const char *own_package, const char *package_name, char *err, size_t err_size);
/* Returns a malloc'ed newline-separated package list; caller frees. */
int mdm_packages(const char *own_package, char **packages, size_t *length, char *err, size_t err_size);
/* Modification time in milliseconds and file size of the database this package owns. */
int mdm_mtime(const char *own_package, uint64_t *mtime_ms, uint64_t *size, char *err, size_t err_size);

#endif
