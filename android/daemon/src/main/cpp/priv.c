#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <unistd.h>

#include "mdm.h"
#include "ops.h"
#include "proto.h"

#define MAX_FILE_BYTES (512u * 1024u)

static const char *g_package;

static void log_line(const char *message) {
    fprintf(stderr, "tekit-priv: %s\n", message);
    fflush(stderr);
}

static int send_error(int fd, uint32_t id, uint16_t code, const char *message) {
    return tk_write_error(fd, id, code, message);
}

static int send_response(int fd, uint32_t id, tk_buf *payload) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u8(&frame, TK_FRAME_PRIV_RESPONSE) != 0 || tk_put_u32(&frame, id) != 0 ||
        tk_put_blob(&frame, payload->data, (uint32_t)payload->len) != 0) {
        goto done;
    }
    result = tk_write_frame(fd, &frame);
done:
    tk_buf_free(&frame);
    return result;
}

static int drop_privileges(uid_t uid) {
    // Supplementary groups and gid are best-effort, matching the prototype, which only changed
    // uid. Some engineering-mode domains deny setgid/setgroups even for root.
    (void)setgroups(0, NULL);
    (void)setgid(uid);
    if (setuid(uid) != 0) {
        log_line("setuid failed");
        return -1;
    }
    if (getuid() != uid || geteuid() != uid) {
        log_line("privilege drop did not take effect");
        return -1;
    }
    return 0;
}

static int io_error_code(int error) {
    if (error == EACCES || error == EPERM) {
        return TK_ERR_PERMISSION_DENIED;
    }
    if (error == ENOENT) {
        return TK_ERR_NOT_FOUND;
    }
    return TK_ERR_IO;
}

static int path_is_absolute(const char *path) {
    return path != NULL && path[0] == '/';
}

static int handle_write_file(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err, size_t err_size) {
    char path[512];
    const uint8_t *content = NULL;
    uint32_t content_length = 0;
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0 ||
        tk_get_blob(cursor, remaining, &content, &content_length) != 0) {
        snprintf(err, err_size, "invalid writeFile params");
        return TK_ERR_BAD_REQUEST;
    }
    if (!path_is_absolute(path)) {
        snprintf(err, err_size, "path must be absolute");
        return TK_ERR_BAD_REQUEST;
    }
    if (content_length > MAX_FILE_BYTES) {
        snprintf(err, err_size, "content exceeds 512 KiB");
        return TK_ERR_BAD_REQUEST;
    }
    int fd = open(path, O_WRONLY | O_TRUNC | O_CLOEXEC);
    if (fd < 0) {
        int error = errno;
        snprintf(err, err_size, "could not open %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    uint32_t written = 0;
    while (written < content_length) {
        ssize_t count = write(fd, content + written, content_length - written);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            int error = errno;
            close(fd);
            snprintf(err, err_size, "could not write %s: %s", path, strerror(error));
            return io_error_code(error);
        }
        written += (uint32_t)count;
    }
    close(fd);
    if (tk_put_u64(result, written) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_read_file(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err, size_t err_size) {
    char path[512];
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0) {
        snprintf(err, err_size, "invalid readFile params");
        return TK_ERR_BAD_REQUEST;
    }
    if (!path_is_absolute(path)) {
        snprintf(err, err_size, "path must be absolute");
        return TK_ERR_BAD_REQUEST;
    }
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        int error = errno;
        snprintf(err, err_size, "could not open %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    struct stat status;
    if (fstat(fd, &status) != 0) {
        int error = errno;
        close(fd);
        snprintf(err, err_size, "could not stat %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (status.st_size < 0 || (uint64_t)status.st_size > MAX_FILE_BYTES) {
        close(fd);
        snprintf(err, err_size, "%s exceeds 512 KiB", path);
        return TK_ERR_BAD_REQUEST;
    }
    uint32_t size = (uint32_t)status.st_size;
    uint8_t *content = malloc(size == 0 ? 1 : size);
    if (content == NULL) {
        close(fd);
        snprintf(err, err_size, "out of memory");
        return TK_ERR_INTERNAL;
    }
    uint32_t read_total = 0;
    while (read_total < size) {
        ssize_t count = read(fd, content + read_total, size - read_total);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            int error = errno;
            free(content);
            close(fd);
            snprintf(err, err_size, "could not read %s: %s", path, strerror(error));
            return io_error_code(error);
        }
        if (count == 0) {
            break;
        }
        read_total += (uint32_t)count;
    }
    close(fd);
    if (tk_put_blob(result, content, read_total) != 0) {
        free(content);
        return TK_ERR_INTERNAL;
    }
    free(content);
    return TK_OK;
}

static int handle_mdm_upsert(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err, size_t err_size) {
    mdm_app app;
    memset(&app, 0, sizeof(app));
    char name[256];
    char package_name[256];
    char download_url[1024];
    char version_name[256];
    char signature[128];
    char md5[128];
    if (tk_get_u32(cursor, remaining, &app.app_id) != 0 ||
        tk_get_str(cursor, remaining, name, sizeof(name)) != 0 ||
        tk_get_str(cursor, remaining, package_name, sizeof(package_name)) != 0 ||
        tk_get_str(cursor, remaining, download_url, sizeof(download_url)) != 0 ||
        tk_get_u32(cursor, remaining, &app.version_code) != 0 ||
        tk_get_str(cursor, remaining, version_name, sizeof(version_name)) != 0 ||
        tk_get_u64(cursor, remaining, &app.size) != 0 ||
        tk_get_u32(cursor, remaining, &app.rating) != 0 ||
        tk_get_str(cursor, remaining, signature, sizeof(signature)) != 0 ||
        tk_get_str(cursor, remaining, md5, sizeof(md5)) != 0) {
        snprintf(err, err_size, "invalid mdmUpsert params");
        return TK_ERR_BAD_REQUEST;
    }
    app.name = name;
    app.package_name = package_name;
    app.download_url = download_url;
    app.version_name = version_name;
    app.signature = signature;
    app.md5 = md5;
    uint64_t row_id = 0;
    int code = mdm_upsert(g_package, &app, &row_id, err, err_size);
    if (code != TK_OK) {
        return code;
    }
    if (tk_put_u64(result, row_id) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_mdm_remove(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err, size_t err_size) {
    char package_name[256];
    if (tk_get_str(cursor, remaining, package_name, sizeof(package_name)) != 0) {
        snprintf(err, err_size, "invalid mdmRemove params");
        return TK_ERR_BAD_REQUEST;
    }
    uint32_t deleted = 0;
    int code = mdm_remove(g_package, package_name, &deleted, err, err_size);
    if (code != TK_OK) {
        return code;
    }
    if (tk_put_u32(result, deleted) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_mdm_packages(tk_buf *result, char *err, size_t err_size) {
    char *packages = NULL;
    size_t length = 0;
    int code = mdm_packages(g_package, &packages, &length, err, err_size);
    if (code != TK_OK) {
        return code;
    }
    uint32_t count = 0;
    if (length > 0) {
        count = 1;
        for (size_t i = 0; i < length; i++) {
            if (packages[i] == '\n') {
                count++;
            }
        }
    }
    if (tk_put_u32(result, count) != 0) {
        free(packages);
        return TK_ERR_INTERNAL;
    }
    size_t start = 0;
    for (uint32_t i = 0; i < count; i++) {
        size_t end = start;
        while (end < length && packages[end] != '\n') {
            end++;
        }
        char item[256];
        size_t item_length = end - start;
        if (item_length >= sizeof(item)) {
            free(packages);
            snprintf(err, err_size, "package name is too long");
            return TK_ERR_IO;
        }
        memcpy(item, packages + start, item_length);
        item[item_length] = '\0';
        if (tk_put_str(result, item) != 0) {
            free(packages);
            return TK_ERR_INTERNAL;
        }
        start = end + 1;
    }
    free(packages);
    return TK_OK;
}

static int handle_mdm_mtime(tk_buf *result, char *err, size_t err_size) {
    uint64_t mtime_ms = 0;
    uint64_t size = 0;
    int code = mdm_mtime(g_package, &mtime_ms, &size, err, err_size);
    if (code != TK_OK) {
        return code;
    }
    if (tk_put_u64(result, mtime_ms) != 0 || tk_put_u64(result, size) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_mdm_remote(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err, size_t err_size) {
    mdm_remote_app app;
    memset(&app, 0, sizeof(app));
    char name[256];
    char package_name[256];
    char icon_url[1024];
    char download_url[1024];
    char version_name[256];
    if (tk_get_u32(cursor, remaining, &app.app_id) != 0 ||
        tk_get_str(cursor, remaining, name, sizeof(name)) != 0 ||
        tk_get_str(cursor, remaining, package_name, sizeof(package_name)) != 0 ||
        tk_get_str(cursor, remaining, icon_url, sizeof(icon_url)) != 0 ||
        tk_get_str(cursor, remaining, download_url, sizeof(download_url)) != 0 ||
        tk_get_u64(cursor, remaining, &app.size) != 0 ||
        tk_get_u32(cursor, remaining, &app.version_code) != 0 ||
        tk_get_str(cursor, remaining, version_name, sizeof(version_name)) != 0 ||
        tk_get_u32(cursor, remaining, &app.rating) != 0 ||
        tk_get_u32(cursor, remaining, &app.app_type) != 0 ||
        tk_get_u32(cursor, remaining, &app.force_install) != 0 ||
        tk_get_u32(cursor, remaining, &app.force_install_rank) != 0 ||
        tk_get_u32(cursor, remaining, &app.type) != 0) {
        snprintf(err, err_size, "invalid mdmRemote params");
        return TK_ERR_BAD_REQUEST;
    }
    app.name = name;
    app.package_name = package_name;
    app.icon_url = icon_url;
    app.download_url = download_url;
    app.version_name = version_name;
    uint64_t row_id = 0;
    int code = mdm_remote_insert(g_package, &app, &row_id, err, err_size);
    if (code != TK_OK) {
        return code;
    }
    if (tk_put_u64(result, row_id) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_mdm_hide_app(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err, size_t err_size) {
    char package_name[256];
    if (tk_get_str(cursor, remaining, package_name, sizeof(package_name)) != 0) {
        snprintf(err, err_size, "invalid mdmHideApp params");
        return TK_ERR_BAD_REQUEST;
    }
    int code = mdm_hide_app(g_package, package_name, err, err_size);
    if (code != TK_OK) {
        return code;
    }
    if (tk_put_u32(result, 1) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int dispatch(const uint8_t *payload, size_t length, tk_buf *result, char *err, size_t err_size, int *shutdown) {
    const uint8_t *cursor = payload;
    size_t remaining = length;
    uint8_t op = 0;
    if (tk_get_u8(&cursor, &remaining, &op) != 0) {
        snprintf(err, err_size, "missing operation");
        return TK_ERR_BAD_REQUEST;
    }
    switch (op) {
        case PRIV_PING: {
            char context[256];
            tk_read_context(context, sizeof(context));
            if (tk_put_u32(result, (uint32_t)getpid()) != 0 ||
                tk_put_u32(result, (uint32_t)getuid()) != 0 ||
                tk_put_str(result, context) != 0) {
                return TK_ERR_INTERNAL;
            }
            return TK_OK;
        }
        case PRIV_WHOAMI: {
            char context[256];
            tk_read_context(context, sizeof(context));
            if (tk_put_u32(result, (uint32_t)getuid()) != 0 ||
                tk_put_u32(result, (uint32_t)getgid()) != 0 ||
                tk_put_u32(result, (uint32_t)getpid()) != 0 ||
                tk_put_str(result, context) != 0) {
                return TK_ERR_INTERNAL;
            }
            return TK_OK;
        }
        case PRIV_WRITE_FILE:
            return handle_write_file(&cursor, &remaining, result, err, err_size);
        case PRIV_READ_FILE:
            return handle_read_file(&cursor, &remaining, result, err, err_size);
        case PRIV_MDM_UPSERT:
            return handle_mdm_upsert(&cursor, &remaining, result, err, err_size);
        case PRIV_MDM_REMOVE:
            return handle_mdm_remove(&cursor, &remaining, result, err, err_size);
        case PRIV_MDM_PACKAGES:
            return handle_mdm_packages(result, err, err_size);
        case PRIV_MDM_MTIME:
            return handle_mdm_mtime(result, err, err_size);
        case PRIV_MDM_REMOTE:
            return handle_mdm_remote(&cursor, &remaining, result, err, err_size);
        case PRIV_MDM_HIDE_APP:
            return handle_mdm_hide_app(&cursor, &remaining, result, err, err_size);
        case PRIV_SHUTDOWN:
            *shutdown = 1;
            return TK_OK;
        default:
            snprintf(err, err_size, "unknown operation %u", op);
            return TK_ERR_UNKNOWN_METHOD;
    }
}

int priv_main(const char *package_name, uid_t uid) {
    g_package = package_name;
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, SIG_IGN);
    prctl(PR_SET_NAME, "tekit-priv", 0, 0, 0);

    if (drop_privileges(uid) != 0) {
        char context[256];
        tk_read_context(context, sizeof(context));
        (void)context;
        return 1;
    }

    char context[256];
    tk_read_context(context, sizeof(context));
    tk_buf frame;
    tk_buf_init(&frame);
    if (tk_put_u8(&frame, TK_FRAME_PRIV_HELLO) != 0 || tk_put_u32(&frame, (uint32_t)getpid()) != 0 ||
        tk_put_u32(&frame, (uint32_t)getuid()) != 0 || tk_put_str(&frame, context) != 0 ||
        tk_write_frame(STDOUT_FILENO, &frame) != 0) {
        tk_buf_free(&frame);
        return 1;
    }
    tk_buf_free(&frame);

    int shutdown = 0;
    while (!shutdown) {
        tk_buf request;
        tk_buf_init(&request);
        int read = tk_read_frame(STDIN_FILENO, &request, -1);
        if (read <= 0) {
            tk_buf_free(&request);
            break;
        }
        const uint8_t *cursor = request.data;
        size_t remaining = request.len;
        uint8_t type = 0;
        uint32_t id = 0;
        const uint8_t *payload = NULL;
        uint32_t payload_length = 0;
        if (tk_get_u8(&cursor, &remaining, &type) != 0 || type != TK_FRAME_PRIV_REQUEST ||
            tk_get_u32(&cursor, &remaining, &id) != 0 ||
            tk_get_blob(&cursor, &remaining, &payload, &payload_length) != 0) {
            tk_buf_free(&request);
            break;
        }
        tk_buf result;
        tk_buf_init(&result);
        char err[512] = "";
        int code = dispatch(payload, payload_length, &result, err, sizeof(err), &shutdown);
        if (code == TK_OK) {
            if (send_response(STDOUT_FILENO, id, &result) != 0) {
                tk_buf_free(&result);
                tk_buf_free(&request);
                break;
            }
        } else {
            send_error(STDOUT_FILENO, id, (uint16_t)code, err);
        }
        tk_buf_free(&result);
        tk_buf_free(&request);
    }
    return 0;
}
