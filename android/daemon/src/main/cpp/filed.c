#include "filed.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

#include "proto.h"

#define TK_FILE_ROOT "/data/local/tmp/tekit"
#define TK_FILE_ROOT_LENGTH (sizeof(TK_FILE_ROOT) - 1)
#define TK_FILE_ROOT_PARENT "/data/local/tmp"
#define TK_FILE_ROOT_NAME "tekit"
#define TK_NAME_MAX 255
#define TK_MAX_COMPONENTS 32
#define TK_MAX_TREE_DEPTH 64
#define TK_MAX_TREE_ENTRIES (64u * 1024u)
/* linux/fs.h RENAME_EXCHANGE; bionic only declares renameat2() from API 30. */
#define TK_RENAME_EXCHANGE (1 << 1)

static int io_error_code(int error) {
    switch (error) {
        case ENOENT:
            return TK_ERR_NOT_FOUND;
        case EACCES:
        case EPERM:
        case ELOOP:
            return TK_ERR_PERMISSION_DENIED;
        default:
            return TK_ERR_IO;
    }
}

/*
 * Validates a path below /data/local/tmp/tekit and opens its parent directory without following a
 * single symlink. The caller owns *parent_fd and passes leaf to the *at() syscalls with O_NOFOLLOW.
 */
static int path_resolve(const char *path, int *parent_fd, char *leaf, size_t leaf_size, char *err,
                        size_t err_size) {
    size_t length = strlen(path);
    if (length == 0 || length >= TK_MAX_PATH) {
        snprintf(err, err_size, "path is empty or longer than %u bytes", TK_MAX_PATH - 1);
        return TK_ERR_BAD_REQUEST;
    }
    if (strncmp(path, TK_FILE_ROOT, TK_FILE_ROOT_LENGTH) != 0) {
        snprintf(err, err_size, "path must start with %s", TK_FILE_ROOT);
        return TK_ERR_BAD_REQUEST;
    }
    if (path[TK_FILE_ROOT_LENGTH] != '/') {
        snprintf(err, err_size, "refusing to operate on the %s root", TK_FILE_ROOT);
        return TK_ERR_BAD_REQUEST;
    }
    const char *cursor = path + TK_FILE_ROOT_LENGTH + 1;
    if (*cursor == '\0') {
        snprintf(err, err_size, "refusing to operate on the %s root", TK_FILE_ROOT);
        return TK_ERR_BAD_REQUEST;
    }

    char tokens[TK_MAX_COMPONENTS][TK_NAME_MAX + 1];
    int count = 0;
    for (;;) {
        const char *start = cursor;
        while (*cursor != '\0' && *cursor != '/') {
            cursor++;
        }
        size_t token_length = (size_t)(cursor - start);
        if (token_length == 0) {
            snprintf(err, err_size, "path %s has an empty component", path);
            return TK_ERR_BAD_REQUEST;
        }
        if (token_length > TK_NAME_MAX) {
            snprintf(err, err_size, "path %s has a component longer than %d bytes", path, TK_NAME_MAX);
            return TK_ERR_BAD_REQUEST;
        }
        if (token_length == 1 && start[0] == '.') {
            snprintf(err, err_size, "path %s contains a dot component", path);
            return TK_ERR_BAD_REQUEST;
        }
        if (token_length == 2 && start[0] == '.' && start[1] == '.') {
            snprintf(err, err_size, "path %s contains a dot-dot component", path);
            return TK_ERR_BAD_REQUEST;
        }
        if (count >= TK_MAX_COMPONENTS) {
            snprintf(err, err_size, "path %s is nested too deeply", path);
            return TK_ERR_BAD_REQUEST;
        }
        memcpy(tokens[count], start, token_length);
        tokens[count][token_length] = '\0';
        count++;
        if (*cursor == '\0') {
            break;
        }
        cursor++;
        if (*cursor == '\0') {
            snprintf(err, err_size, "path %s has a trailing slash", path);
            return TK_ERR_BAD_REQUEST;
        }
    }

    int dir = open(TK_FILE_ROOT, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dir < 0) {
        int error = errno;
        snprintf(err, err_size, "could not open %s: %s", TK_FILE_ROOT, strerror(error));
        return io_error_code(error);
    }
    for (int i = 0; i + 1 < count; i++) {
        int next = openat(dir, tokens[i], O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        int error = errno;
        if (next < 0) {
            int code = io_error_code(error);
            if (error == ENOTDIR || error == ELOOP) {
                struct stat link_status;
                if (fstatat(dir, tokens[i], &link_status, AT_SYMLINK_NOFOLLOW) == 0 &&
                    S_ISLNK(link_status.st_mode)) {
                    close(dir);
                    snprintf(err, err_size, "path %s traverses symlink %s", path, tokens[i]);
                    return TK_ERR_PERMISSION_DENIED;
                }
                code = TK_ERR_BAD_REQUEST;
            }
            close(dir);
            snprintf(err, err_size, "could not open %s/%s: %s", TK_FILE_ROOT, tokens[i],
                     strerror(error));
            return code;
        }
        close(dir);
        dir = next;
    }
    if (strlen(tokens[count - 1]) + 1 > leaf_size) {
        close(dir);
        snprintf(err, err_size, "path %s has a component that is too long", path);
        return TK_ERR_BAD_REQUEST;
    }
    snprintf(leaf, leaf_size, "%s", tokens[count - 1]);
    *parent_fd = dir;
    return TK_OK;
}

static int handle_write(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err,
                        size_t err_size) {
    char path[TK_MAX_PATH];
    uint64_t offset = 0;
    uint8_t truncate = 0;
    const uint8_t *data = NULL;
    uint32_t length = 0;
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0 ||
        tk_get_u64(cursor, remaining, &offset) != 0 ||
        tk_get_u8(cursor, remaining, &truncate) != 0 ||
        tk_get_blob(cursor, remaining, &data, &length) != 0) {
        snprintf(err, err_size, "invalid writeFile params");
        return TK_ERR_BAD_REQUEST;
    }
    int parent_fd = -1;
    char leaf[TK_NAME_MAX + 1];
    int code = path_resolve(path, &parent_fd, leaf, sizeof(leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    int flags = O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW;
    if (offset == 0 && truncate != 0) {
        flags |= O_TRUNC;
    }
    int fd = openat(parent_fd, leaf, flags, 0666);
    int error = errno;
    close(parent_fd);
    if (fd < 0) {
        snprintf(err, err_size, "could not open %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (offset > 0 && lseek(fd, (off_t)offset, SEEK_SET) < 0) {
        error = errno;
        close(fd);
        snprintf(err, err_size, "could not seek %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    uint32_t written = 0;
    while (written < length) {
        ssize_t count = write(fd, data + written, length - written);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            error = errno;
            close(fd);
            snprintf(err, err_size, "could not write %s: %s", path, strerror(error));
            return io_error_code(error);
        }
        written += (uint32_t)count;
    }
    /* State records and staged releases are renamed into place next; their data must be durable. */
    if (fsync(fd) != 0) {
        error = errno;
        close(fd);
        snprintf(err, err_size, "could not sync %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (close(fd) != 0) {
        error = errno;
        snprintf(err, err_size, "could not close %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (tk_put_u64(result, (uint64_t)written) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_read(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err,
                       size_t err_size) {
    char path[TK_MAX_PATH];
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0) {
        snprintf(err, err_size, "invalid readFile params");
        return TK_ERR_BAD_REQUEST;
    }
    int parent_fd = -1;
    char leaf[TK_NAME_MAX + 1];
    int code = path_resolve(path, &parent_fd, leaf, sizeof(leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    int fd = openat(parent_fd, leaf, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    int error = errno;
    close(parent_fd);
    if (fd < 0) {
        snprintf(err, err_size, "could not open %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    struct stat status;
    if (fstat(fd, &status) != 0) {
        error = errno;
        close(fd);
        snprintf(err, err_size, "could not stat %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (!S_ISREG(status.st_mode)) {
        close(fd);
        snprintf(err, err_size, "%s is not a regular file", path);
        return TK_ERR_BAD_REQUEST;
    }
    if (status.st_size < 0 || (uint64_t)status.st_size > TK_MAX_FILE_BYTES) {
        close(fd);
        snprintf(err, err_size, "%s exceeds %u bytes", path, TK_MAX_FILE_BYTES);
        return TK_ERR_BAD_REQUEST;
    }
    uint32_t size = (uint32_t)status.st_size;
    uint8_t *content = malloc(size == 0 ? 1 : size);
    if (content == NULL) {
        close(fd);
        snprintf(err, err_size, "out of memory");
        return TK_ERR_INTERNAL;
    }
    uint32_t total = 0;
    while (total < size) {
        ssize_t count = read(fd, content + total, size - total);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            error = errno;
            free(content);
            close(fd);
            snprintf(err, err_size, "could not read %s: %s", path, strerror(error));
            return io_error_code(error);
        }
        if (count == 0) {
            break;
        }
        total += (uint32_t)count;
    }
    close(fd);
    if (tk_put_blob(result, content, total) != 0) {
        free(content);
        return TK_ERR_INTERNAL;
    }
    free(content);
    return TK_OK;
}

static int handle_mkdir(const uint8_t **cursor, size_t *remaining, char *err, size_t err_size) {
    char path[TK_MAX_PATH];
    uint32_t mode = 0;
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0 ||
        tk_get_u32(cursor, remaining, &mode) != 0) {
        snprintf(err, err_size, "invalid mkdir params");
        return TK_ERR_BAD_REQUEST;
    }
    int parent_fd = -1;
    char leaf[TK_NAME_MAX + 1];
    int code = path_resolve(path, &parent_fd, leaf, sizeof(leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    if (mkdirat(parent_fd, leaf, mode & 07777) != 0) {
        int error = errno;
        close(parent_fd);
        snprintf(err, err_size, "could not create %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    close(parent_fd);
    return TK_OK;
}

static int handle_rename(const uint8_t **cursor, size_t *remaining, char *err, size_t err_size) {
    char from[TK_MAX_PATH];
    char to[TK_MAX_PATH];
    if (tk_get_str(cursor, remaining, from, sizeof(from)) != 0 ||
        tk_get_str(cursor, remaining, to, sizeof(to)) != 0) {
        snprintf(err, err_size, "invalid rename params");
        return TK_ERR_BAD_REQUEST;
    }
    int from_fd = -1;
    int to_fd = -1;
    char from_leaf[TK_NAME_MAX + 1];
    char to_leaf[TK_NAME_MAX + 1];
    int code = path_resolve(from, &from_fd, from_leaf, sizeof(from_leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    code = path_resolve(to, &to_fd, to_leaf, sizeof(to_leaf), err, err_size);
    if (code != TK_OK) {
        close(from_fd);
        return code;
    }
    int result = renameat(from_fd, from_leaf, to_fd, to_leaf);
    int error = errno;
    /* Persist the directory entries so the rename survives a power loss. */
    if (result == 0 && (fsync(to_fd) != 0 || fsync(from_fd) != 0)) {
        result = -1;
        error = errno;
    }
    close(from_fd);
    close(to_fd);
    if (result != 0) {
        snprintf(err, err_size, "could not rename %s to %s: %s", from, to, strerror(error));
        return io_error_code(error);
    }
    return TK_OK;
}

/*
 * Swaps two existing paths in one step (renameat2 RENAME_EXCHANGE), so a release switch never
 * leaves a moment without a complete current/.
 */
static int handle_exchange(const uint8_t **cursor, size_t *remaining, char *err, size_t err_size) {
    char first[TK_MAX_PATH];
    char second[TK_MAX_PATH];
    if (tk_get_str(cursor, remaining, first, sizeof(first)) != 0 ||
        tk_get_str(cursor, remaining, second, sizeof(second)) != 0) {
        snprintf(err, err_size, "invalid exchange params");
        return TK_ERR_BAD_REQUEST;
    }
    int first_fd = -1;
    int second_fd = -1;
    char first_leaf[TK_NAME_MAX + 1];
    char second_leaf[TK_NAME_MAX + 1];
    int code = path_resolve(first, &first_fd, first_leaf, sizeof(first_leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    code = path_resolve(second, &second_fd, second_leaf, sizeof(second_leaf), err, err_size);
    if (code != TK_OK) {
        close(first_fd);
        return code;
    }
    long result = syscall(__NR_renameat2, first_fd, first_leaf, second_fd, second_leaf, TK_RENAME_EXCHANGE);
    int error = errno;
    if (result == 0 && (fsync(first_fd) != 0 || fsync(second_fd) != 0)) {
        result = -1;
        error = errno;
    }
    close(first_fd);
    close(second_fd);
    if (result != 0) {
        snprintf(err, err_size, "could not exchange %s and %s: %s", first, second, strerror(error));
        return io_error_code(error);
    }
    return TK_OK;
}

static int remove_tree(int parent_fd, const char *name, int depth, char *err, size_t err_size) {
    if (depth > TK_MAX_TREE_DEPTH) {
        snprintf(err, err_size, "directory tree at %s is too deep", name);
        return TK_ERR_IO;
    }
    struct stat status;
    if (fstatat(parent_fd, name, &status, AT_SYMLINK_NOFOLLOW) != 0) {
        int error = errno;
        snprintf(err, err_size, "could not stat %s: %s", name, strerror(error));
        return io_error_code(error);
    }
    if (!S_ISDIR(status.st_mode)) {
        if (unlinkat(parent_fd, name, 0) != 0) {
            int error = errno;
            snprintf(err, err_size, "could not remove %s: %s", name, strerror(error));
            return io_error_code(error);
        }
        return TK_OK;
    }
    int dir_fd = openat(parent_fd, name, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dir_fd < 0) {
        int error = errno;
        snprintf(err, err_size, "could not open %s: %s", name, strerror(error));
        return io_error_code(error);
    }
    DIR *dir = fdopendir(dir_fd);
    if (dir == NULL) {
        int error = errno;
        close(dir_fd);
        snprintf(err, err_size, "could not read %s: %s", name, strerror(error));
        return io_error_code(error);
    }
    int tree_fd = dirfd(dir);
    if (tree_fd < 0) {
        int error = errno;
        closedir(dir);
        snprintf(err, err_size, "could not read %s: %s", name, strerror(error));
        return io_error_code(error);
    }
    char **names = NULL;
    size_t count = 0;
    size_t capacity = 0;
    int result = TK_OK;
    struct dirent *entry;
    while ((entry = readdir(dir)) != NULL) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) {
            continue;
        }
        if (count == capacity) {
            size_t next_capacity = capacity == 0 ? 16 : capacity * 2;
            if (next_capacity > TK_MAX_TREE_ENTRIES) {
                snprintf(err, err_size, "directory %s has too many entries", name);
                result = TK_ERR_IO;
                break;
            }
            char **next = realloc(names, next_capacity * sizeof(*next));
            if (next == NULL) {
                snprintf(err, err_size, "out of memory");
                result = TK_ERR_INTERNAL;
                break;
            }
            names = next;
            capacity = next_capacity;
        }
        names[count] = strdup(entry->d_name);
        if (names[count] == NULL) {
            snprintf(err, err_size, "out of memory");
            result = TK_ERR_INTERNAL;
            break;
        }
        count++;
    }
    if (result == TK_OK) {
        for (size_t i = 0; i < count; i++) {
            result = remove_tree(tree_fd, names[i], depth + 1, err, err_size);
            if (result != TK_OK) {
                break;
            }
        }
    }
    closedir(dir);
    for (size_t i = 0; i < count; i++) {
        free(names[i]);
    }
    free(names);
    if (result != TK_OK) {
        return result;
    }
    if (unlinkat(parent_fd, name, AT_REMOVEDIR) != 0) {
        int error = errno;
        snprintf(err, err_size, "could not remove directory %s: %s", name, strerror(error));
        return io_error_code(error);
    }
    return TK_OK;
}

static int handle_remove(const uint8_t **cursor, size_t *remaining, char *err, size_t err_size) {
    char path[TK_MAX_PATH];
    uint8_t recursive = 0;
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0 ||
        tk_get_u8(cursor, remaining, &recursive) != 0) {
        snprintf(err, err_size, "invalid remove params");
        return TK_ERR_BAD_REQUEST;
    }
    if (strcmp(path, TK_FILE_ROOT) == 0) {
        /* Removing the whole deployment is the last file operation of uninstalling tekit. */
        if (recursive == 0) {
            snprintf(err, err_size, "%s can only be removed recursively", TK_FILE_ROOT);
            return TK_ERR_BAD_REQUEST;
        }
        int root_parent = open(TK_FILE_ROOT_PARENT, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (root_parent < 0) {
            int error = errno;
            snprintf(err, err_size, "could not open %s: %s", TK_FILE_ROOT_PARENT, strerror(error));
            return io_error_code(error);
        }
        int removed = remove_tree(root_parent, TK_FILE_ROOT_NAME, 0, err, err_size);
        close(root_parent);
        return removed;
    }
    int parent_fd = -1;
    char leaf[TK_NAME_MAX + 1];
    int code = path_resolve(path, &parent_fd, leaf, sizeof(leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    int result = TK_OK;
    if (recursive != 0) {
        result = remove_tree(parent_fd, leaf, 0, err, err_size);
    } else if (unlinkat(parent_fd, leaf, 0) != 0) {
        int error = errno;
        snprintf(err, err_size, "could not remove %s: %s", path, strerror(error));
        result = io_error_code(error);
    }
    close(parent_fd);
    return result;
}

static int handle_chmod(const uint8_t **cursor, size_t *remaining, char *err, size_t err_size) {
    char path[TK_MAX_PATH];
    uint32_t mode = 0;
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0 ||
        tk_get_u32(cursor, remaining, &mode) != 0) {
        snprintf(err, err_size, "invalid chmod params");
        return TK_ERR_BAD_REQUEST;
    }
    int parent_fd = -1;
    char leaf[TK_NAME_MAX + 1];
    int code = path_resolve(path, &parent_fd, leaf, sizeof(leaf), err, err_size);
    if (code != TK_OK) {
        return code;
    }
    int fd = openat(parent_fd, leaf, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    int error = errno;
    close(parent_fd);
    if (fd < 0) {
        snprintf(err, err_size, "could not open %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (fchmod(fd, mode & 07777) != 0) {
        error = errno;
        close(fd);
        snprintf(err, err_size, "could not chmod %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    close(fd);
    return TK_OK;
}

static int handle_stat(const uint8_t **cursor, size_t *remaining, tk_buf *result, char *err,
                       size_t err_size) {
    char path[TK_MAX_PATH];
    if (tk_get_str(cursor, remaining, path, sizeof(path)) != 0) {
        snprintf(err, err_size, "invalid stat params");
        return TK_ERR_BAD_REQUEST;
    }
    int parent_fd = -1;
    char leaf[TK_NAME_MAX + 1];
    int code = path_resolve(path, &parent_fd, leaf, sizeof(leaf), err, err_size);
    if (code == TK_ERR_NOT_FOUND) {
        if (tk_put_u8(result, 0) != 0 || tk_put_u64(result, 0) != 0 || tk_put_u32(result, 0) != 0) {
            return TK_ERR_INTERNAL;
        }
        return TK_OK;
    }
    if (code != TK_OK) {
        return code;
    }
    struct stat status;
    int result_code = fstatat(parent_fd, leaf, &status, AT_SYMLINK_NOFOLLOW);
    int error = errno;
    close(parent_fd);
    if (result_code != 0 && error != ENOENT) {
        snprintf(err, err_size, "could not stat %s: %s", path, strerror(error));
        return io_error_code(error);
    }
    if (result_code != 0) {
        if (tk_put_u8(result, 0) != 0 || tk_put_u64(result, 0) != 0 || tk_put_u32(result, 0) != 0) {
            return TK_ERR_INTERNAL;
        }
        return TK_OK;
    }
    uint32_t mode = (uint32_t)status.st_mode;
    uint64_t size = status.st_size < 0 ? 0 : (uint64_t)status.st_size;
    if (tk_put_u8(result, 1) != 0 || tk_put_u64(result, size) != 0 || tk_put_u32(result, mode) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int filed_dispatch(uint8_t op, const uint8_t **cursor, size_t *remaining, tk_buf *result,
                          char *err, size_t err_size) {
    switch (op) {
        case TK_FILE_WRITE:
            return handle_write(cursor, remaining, result, err, err_size);
        case TK_FILE_READ:
            return handle_read(cursor, remaining, result, err, err_size);
        case TK_FILE_MKDIR:
            return handle_mkdir(cursor, remaining, err, err_size);
        case TK_FILE_RENAME:
            return handle_rename(cursor, remaining, err, err_size);
        case TK_FILE_REMOVE:
            return handle_remove(cursor, remaining, err, err_size);
        case TK_FILE_CHMOD:
            return handle_chmod(cursor, remaining, err, err_size);
        case TK_FILE_STAT:
            return handle_stat(cursor, remaining, result, err, err_size);
        case TK_FILE_EXCHANGE:
            return handle_exchange(cursor, remaining, err, err_size);
        default:
            snprintf(err, err_size, "unknown file operation %u", (unsigned)op);
            return TK_ERR_UNKNOWN_METHOD;
    }
}

void filed_main(int fd) {
    for (;;) {
        tk_buf request;
        tk_buf_init(&request);
        int read = tk_read_frame(fd, &request, -1);
        if (read <= 0) {
            tk_buf_free(&request);
            break;
        }
        const uint8_t *cursor = request.data;
        size_t remaining = request.len;
        uint8_t op = 0;
        char err[TK_MAX_ERROR] = "";
        tk_buf body;
        tk_buf_init(&body);
        int code;
        if (tk_get_u8(&cursor, &remaining, &op) != 0) {
            snprintf(err, sizeof(err), "missing file operation");
            code = TK_ERR_BAD_REQUEST;
        } else {
            code = filed_dispatch(op, &cursor, &remaining, &body, err, sizeof(err));
            if (code == TK_OK && remaining != 0) {
                snprintf(err, sizeof(err), "trailing bytes in file request");
                code = TK_ERR_BAD_REQUEST;
            }
        }
        tk_buf reply;
        tk_buf_init(&reply);
        int built = -1;
        if (code == TK_OK) {
            if (tk_put_u16(&reply, TK_OK) == 0 && tk_put_bytes(&reply, body.data, body.len) == 0) {
                built = 0;
            }
        } else if (tk_put_u16(&reply, (uint16_t)code) == 0 && tk_put_str(&reply, err) == 0) {
            built = 0;
        }
        int sent = built == 0 ? tk_send_frame(fd, reply.data, reply.len) : -1;
        tk_buf_free(&body);
        tk_buf_free(&reply);
        tk_buf_free(&request);
        if (sent != 0) {
            break;
        }
    }
}
