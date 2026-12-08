/*
 * tekrootd: the fixed root anchor. It owns the abstract control socket, forks the file helper
 * tekfiled (uid 2000) and the packaged database helpers (one per package UID), and forwards opaque
 * length-prefixed frames between the controller and those helpers. It runs no system command and
 * contains no Android permission logic; only SHUTDOWN, SIGTERM or 60 s without a controller end its life.
 */
#define _GNU_SOURCE 1

#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "cgroup.h"
#include "filed.h"
#include "log.h"
#include "proto.h"

#define TKU_SOCKET_NAME "tekrootd"
#define TKU_MAX_HELPERS TK_ROLE_COUNT
#define TKU_ACCEPT_BACKLOG 4
#define TKU_HELLO_TIMEOUT_MS 10000
#define TKU_REAP_INTERVAL_MS 250
#define TKU_MIN_APP_UID 10000u
#define TKU_FILED_UID 2000u
#define TKU_REPLACE_TERM_MS 3000
#define TKU_REPLACE_KILL_MS 2000
#define TKU_REPLACE_POLL_MS 50

typedef struct {
    int used;
    uint8_t role;
    int fd;
    pid_t pid;
    uid_t uid;
} tk_helper;

typedef struct {
    int fd;
    int64_t deadline_ms;
    uint8_t header[4];
    size_t header_length;
    uint8_t *payload;
    size_t payload_length;
    size_t payload_capacity;
} tk_pending;

static char g_token[TK_MAX_SMALL_STRING];
static tk_helper g_helpers[TKU_MAX_HELPERS];
static tk_pending g_pending;
static int g_controller = -1;
static int g_listener = -1;
static int g_shutdown = 0;
/* When the controller was last present, or when tekrootd started while there is none. */
static int64_t g_controller_seen_ms;
static volatile sig_atomic_t g_terminate = 0;

static void log_message(const char *format, ...) {
    char buffer[512];
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(buffer, sizeof(buffer), format, arguments);
    va_end(arguments);
    tk_log("%s", buffer);
}

static int64_t now_ms(void) {
    struct timespec time_value;
    clock_gettime(CLOCK_MONOTONIC, &time_value);
    return (int64_t)time_value.tv_sec * 1000 + time_value.tv_nsec / 1000000;
}

static const char *role_name(uint8_t role) {
    switch (role) {
        case TK_ROLE_FILED:
            return "filed";
        case TK_ROLE_MDMSTORE:
            return "mdmstore";
        case TK_ROLE_MDMSERVICE:
            return "mdmservice";
        default:
            return "unknown";
    }
}

static int child_exit_code(int status) {
    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    return -1;
}

static int token_matches(const char *given) {
    size_t expected_length = strlen(g_token);
    size_t given_length = strlen(given);
    if (expected_length == 0 || given_length != expected_length) {
        return 0;
    }
    unsigned char difference = 0;
    for (size_t i = 0; i < expected_length; i++) {
        difference |= (unsigned char)(given[i] ^ g_token[i]);
    }
    return difference == 0;
}

/* teksystemd (uid 1000) is the only controller. */
static int controller_uid_allowed(uid_t uid) {
    return uid == 1000;
}

static int peer_credentials(int fd, uid_t *uid, pid_t *pid) {
    struct ucred credentials;
    socklen_t length = sizeof(credentials);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &credentials, &length) != 0) {
        return -1;
    }
    *uid = credentials.uid;
    *pid = credentials.pid;
    return 0;
}

/* Leaves the child with exactly uid:uid and no supplementary groups, or fails with errno set. */
static int drop_privileges(uid_t uid) {
    if (setgroups(0, NULL) != 0 || setgid((gid_t)uid) != 0 || setuid(uid) != 0) {
        return -1;
    }
    if (getuid() != uid || geteuid() != uid || getgid() != (gid_t)uid || getegid() != (gid_t)uid) {
        errno = EPERM;
        return -1;
    }
    return 0;
}

static tk_helper *find_helper(uint8_t role) {
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        if (g_helpers[i].used && g_helpers[i].role == role) {
            return &g_helpers[i];
        }
    }
    return NULL;
}

/* Closes the transport of a helper that is already unusable and waits for the child. */
static void discard_helper(tk_helper *helper) {
    if (!helper->used) {
        return;
    }
    int fd = helper->fd;
    pid_t pid = helper->pid;
    helper->used = 0;
    helper->fd = -1;
    if (fd >= 0) {
        (void)shutdown(fd, SHUT_RDWR);
        close(fd);
    }
    if (pid > 0) {
        (void)kill(pid, SIGKILL);
        while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {
        }
    }
}

static void notify_controller_lost(void) {
    if (g_controller >= 0) {
        close(g_controller);
        g_controller = -1;
    }
}

/*
 * A forked child must not keep rootd's control or helper sockets open: the controller only sees a
 * disconnect once every copy of its endpoint is closed. keep_fd is the child's own transport end.
 */
static void close_inherited_descriptors(int keep_fd) {
    if (g_listener >= 0 && g_listener != keep_fd) {
        close(g_listener);
    }
    if (g_controller >= 0 && g_controller != keep_fd) {
        close(g_controller);
    }
    if (g_pending.fd >= 0 && g_pending.fd != keep_fd) {
        close(g_pending.fd);
    }
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        if (g_helpers[i].used && g_helpers[i].fd >= 0 && g_helpers[i].fd != keep_fd) {
            close(g_helpers[i].fd);
        }
    }
}

static void send_helper_exit_event(uint8_t role, pid_t pid, uid_t uid, int code) {
    if (g_controller < 0) {
        return;
    }
    tk_buf payload;
    tk_buf_init(&payload);
    if (tk_put_u8(&payload, role) == 0 && tk_put_u32(&payload, (uint32_t)pid) == 0 &&
        tk_put_u32(&payload, (uint32_t)uid) == 0 && tk_put_u32(&payload, (uint32_t)code) == 0) {
        if (tk_write_event(g_controller, TK_EVT_HELPER_EXIT, &payload) != 0) {
            log_message("controller disconnected while reporting an exit event");
            notify_controller_lost();
        }
    }
    tk_buf_free(&payload);
}

static void reap_children(void) {
    for (;;) {
        int status = 0;
        pid_t pid = waitpid(-1, &status, WNOHANG);
        if (pid < 0) {
            if (errno != ECHILD) {
                log_message("waitpid failed: %s", strerror(errno));
            }
            return;
        }
        if (pid == 0) {
            return;
        }
        int code = child_exit_code(status);
        int handled = 0;
        for (int i = 0; i < TKU_MAX_HELPERS; i++) {
            if (!g_helpers[i].used || g_helpers[i].pid != pid) {
                continue;
            }
            uint8_t role = g_helpers[i].role;
            uid_t uid = g_helpers[i].uid;
            int fd = g_helpers[i].fd;
            g_helpers[i].used = 0;
            g_helpers[i].fd = -1;
            if (fd >= 0) {
                close(fd);
            }
            log_message("helper %s (pid %d, uid %u) exited with code %d", role_name(role), (int)pid,
                        (unsigned)uid, code);
            send_helper_exit_event(role, pid, uid, code);
            handled = 1;
            break;
        }
        if (!handled) {
            log_message("child %d exited with code %d", (int)pid, code);
        }
    }
}

static int write_all(int fd, const void *data, size_t length) {
    const uint8_t *bytes = data;
    size_t written = 0;
    while (written < length) {
        ssize_t count = write(fd, bytes + written, length - written);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (count == 0) {
            return -1;
        }
        written += (size_t)count;
    }
    return 0;
}

/* Waits for the child's post-fork status word. EOF before the word means the child died. */
static int read_child_status(int fd, char *err, size_t err_size) {
    struct pollfd pfd = {.fd = fd, .events = POLLIN};
    int ready;
    do {
        ready = poll(&pfd, 1, TK_OPEN_HELPER_TIMEOUT_MS);
    } while (ready < 0 && errno == EINTR);
    if (ready == 0) {
        snprintf(err, err_size, "helper setup timed out");
        return TK_ERR_TIMEOUT;
    }
    if (ready < 0) {
        snprintf(err, err_size, "helper setup poll failed: %s", strerror(errno));
        return TK_ERR_IO;
    }
    int32_t status = 0;
    size_t received = 0;
    while (received < sizeof(status)) {
        ssize_t count = read(fd, (uint8_t *)&status + received, sizeof(status) - received);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            snprintf(err, err_size, "helper setup read failed: %s", strerror(errno));
            return TK_ERR_IO;
        }
        if (count == 0) {
            snprintf(err, err_size, "helper exited during setup");
            return TK_ERR_IO;
        }
        received += (size_t)count;
    }
    if (status != 0) {
        snprintf(err, err_size, "helper setup failed: %s", strerror(status));
        return TK_ERR_IO;
    }
    return TK_OK;
}

/*
 * Starts one helper child. The file helper runs filed_main in the fork; a database helper setuids to
 * the package UID and execs this same static binary in --priv mode. Both share the child end of the
 * socketpair as stdin/stdout, and the ready pipe reports the post-fork setup status word.
 */
static int spawn_helper(uint8_t role, uid_t uid, char *err, size_t err_size) {
    if (role != TK_ROLE_FILED && role != TK_ROLE_MDMSTORE && role != TK_ROLE_MDMSERVICE) {
        snprintf(err, err_size, "unknown helper role %u", (unsigned)role);
        return TK_ERR_BAD_REQUEST;
    }
    if (role != TK_ROLE_FILED && uid < (uid_t)TKU_MIN_APP_UID) {
        snprintf(err, err_size, "helper uid %u is not an application uid", (unsigned)uid);
        return TK_ERR_BAD_REQUEST;
    }
    int sockets[2] = {-1, -1};
    int ready[2] = {-1, -1};
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets) != 0) {
        snprintf(err, err_size, "socketpair failed: %s", strerror(errno));
        return TK_ERR_INTERNAL;
    }
    if (pipe2(ready, O_CLOEXEC) != 0) {
        snprintf(err, err_size, "pipe failed: %s", strerror(errno));
        close(sockets[0]);
        close(sockets[1]);
        return TK_ERR_INTERNAL;
    }
    pid_t child = fork();
    if (child < 0) {
        snprintf(err, err_size, "fork failed: %s", strerror(errno));
        close(sockets[0]);
        close(sockets[1]);
        close(ready[0]);
        close(ready[1]);
        return TK_ERR_INTERNAL;
    }
    if (child == 0) {
        close(sockets[0]);
        close(ready[0]);
        close_inherited_descriptors(sockets[1]);
        int32_t status = 0;
        if (role == TK_ROLE_FILED) {
            (void)prctl(PR_SET_NAME, "tekfiled", 0, 0, 0);
            if (drop_privileges((uid_t)TKU_FILED_UID) != 0) {
                status = errno == 0 ? EPERM : errno;
            }
            if (write_all(ready[1], &status, sizeof(status)) != 0) {
                _exit(1);
            }
            close(ready[1]);
            if (status == 0) {
                filed_main(sockets[1]);
            }
            _exit(status == 0 ? 0 : 1);
        }
        if (dup2(sockets[1], STDIN_FILENO) < 0 || dup2(sockets[1], STDOUT_FILENO) < 0) {
            status = errno == 0 ? EIO : errno;
        }
        if (sockets[1] > STDERR_FILENO) {
            close(sockets[1]);
        }
        if (status == 0 && drop_privileges(uid) != 0) {
            status = errno == 0 ? EPERM : errno;
        }
        if (write_all(ready[1], &status, sizeof(status)) != 0) {
            _exit(1);
        }
        close(ready[1]);
        if (status != 0) {
            _exit(1);
        }
        char role_text[4];
        char uid_text[16];
        snprintf(role_text, sizeof(role_text), "%u", (unsigned)role);
        snprintf(uid_text, sizeof(uid_text), "%lu", (unsigned long)uid);
        execl("/proc/self/exe", "tekrootd", "--priv", role_text, uid_text, (char *)NULL);
        _exit(127);
    }
    close(sockets[1]);
    close(ready[1]);
    int result = read_child_status(ready[0], err, err_size);
    close(ready[0]);
    if (result != TK_OK) {
        close(sockets[0]);
        (void)kill(child, SIGKILL);
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {
        }
        return result;
    }
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        if (g_helpers[i].used) {
            continue;
        }
        g_helpers[i].used = 1;
        g_helpers[i].role = role;
        g_helpers[i].fd = sockets[0];
        g_helpers[i].pid = child;
        g_helpers[i].uid = uid;
        return TK_OK;
    }
    close(sockets[0]);
    (void)kill(child, SIGKILL);
    while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {
    }
    snprintf(err, err_size, "no helper slot available");
    return TK_ERR_UNAVAILABLE;
}

static int ensure_filed_helper(char *err, size_t err_size) {
    if (find_helper(TK_ROLE_FILED) != NULL) {
        return TK_OK;
    }
    return spawn_helper(TK_ROLE_FILED, (uid_t)TKU_FILED_UID, err, err_size);
}

static int handle_ping(tk_buf *response) {
    char process_name[64];
    tk_read_process_name(process_name, sizeof(process_name));
    if (tk_put_u32(response, (uint32_t)getpid()) != 0 || tk_put_u32(response, (uint32_t)getuid()) != 0 ||
        tk_put_str(response, process_name) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_open_helper(const uint8_t **cursor, size_t *remaining, tk_buf *response, char *err,
                              size_t err_size) {
    uint8_t role = 0;
    uint32_t requested_uid = 0;
    if (tk_get_u8(cursor, remaining, &role) != 0 || tk_get_u32(cursor, remaining, &requested_uid) != 0) {
        snprintf(err, err_size, "invalid openHelper params");
        return TK_ERR_BAD_REQUEST;
    }
    if (role >= TK_ROLE_COUNT) {
        snprintf(err, err_size, "unknown helper role %u", (unsigned)role);
        return TK_ERR_BAD_REQUEST;
    }
    uid_t uid;
    if (role == TK_ROLE_FILED) {
        uid = (uid_t)TKU_FILED_UID;
    } else {
        if (requested_uid < TKU_MIN_APP_UID || requested_uid > 0x7fffffffu) {
            snprintf(err, err_size, "helper uid %u is not an application uid", (unsigned)requested_uid);
            return TK_ERR_BAD_REQUEST;
        }
        uid = (uid_t)requested_uid;
    }
    tk_helper *helper = find_helper(role);
    if (helper != NULL && helper->uid != uid) {
        /* The package was reinstalled under a new UID; the controller's UID is current. */
        log_message("helper %s runs as uid %u, replacing it with uid %u", role_name(role),
                    (unsigned)helper->uid, (unsigned)uid);
        discard_helper(helper);
        helper = NULL;
    }
    if (helper == NULL) {
        int code = spawn_helper(role, uid, err, err_size);
        if (code != TK_OK) {
            return code;
        }
        helper = find_helper(role);
        if (helper == NULL) {
            snprintf(err, err_size, "helper %s disappeared", role_name(role));
            return TK_ERR_INTERNAL;
        }
        log_message("started helper %s (pid %d, uid %u)", role_name(role), (int)helper->pid,
                    (unsigned)helper->uid);
    }
    if (tk_put_u32(response, (uint32_t)helper->pid) != 0 ||
        tk_put_u32(response, (uint32_t)helper->uid) != 0) {
        return TK_ERR_INTERNAL;
    }
    return TK_OK;
}

static int handle_close_helper(const uint8_t **cursor, size_t *remaining, char *err, size_t err_size) {
    uint8_t role = 0;
    if (tk_get_u8(cursor, remaining, &role) != 0) {
        snprintf(err, err_size, "invalid closeHelper params");
        return TK_ERR_BAD_REQUEST;
    }
    tk_helper *helper = find_helper(role);
    if (helper == NULL) {
        snprintf(err, err_size, "helper %s is not open", role_name(role));
        return TK_ERR_NOT_FOUND;
    }
    log_message("closing helper %s (pid %d)", role_name(role), (int)helper->pid);
    discard_helper(helper);
    return TK_OK;
}

static int handle_list_helpers(tk_buf *response) {
    uint32_t count = 0;
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        if (g_helpers[i].used) {
            count++;
        }
    }
    if (tk_put_u32(response, count) != 0) {
        return TK_ERR_INTERNAL;
    }
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        if (!g_helpers[i].used) {
            continue;
        }
        if (tk_put_u8(response, g_helpers[i].role) != 0 ||
            tk_put_u32(response, (uint32_t)g_helpers[i].pid) != 0 ||
            tk_put_u32(response, (uint32_t)g_helpers[i].uid) != 0) {
            return TK_ERR_INTERNAL;
        }
    }
    return TK_OK;
}

/*
 * Sends one frame to a helper and reads its reply into *reply. A helper that cannot be written,
 * times out, sends an oversized reply or disconnects is discarded; the next request starts it again.
 */
static int helper_round_trip(tk_helper *helper, const uint8_t *request, size_t length, tk_buf *reply,
                             char *err, size_t err_size) {
    const char *name = role_name(helper->role);
    if (tk_send_frame(helper->fd, request, length) != 0) {
        log_message("could not write to helper %s: %s", name, strerror(errno));
        discard_helper(helper);
        snprintf(err, err_size, "helper %s disconnected", name);
        return TK_ERR_DISCONNECTED;
    }
    int read = tk_read_frame_limited(helper->fd, reply, TK_HELPER_TIMEOUT_MS, TK_MAX_HELPER_REPLY);
    if (read == 1) {
        return TK_OK;
    }
    discard_helper(helper);
    if (read == 0) {
        snprintf(err, err_size, "helper %s timed out", name);
        return TK_ERR_TIMEOUT;
    }
    if (read == -2) {
        snprintf(err, err_size, "helper %s reply exceeds %u bytes", name, TK_MAX_HELPER_REPLY);
        return TK_ERR_IO;
    }
    snprintf(err, err_size, "helper %s disconnected", name);
    return TK_ERR_DISCONNECTED;
}

static int handle_forward(const uint8_t **cursor, size_t *remaining, tk_buf *response, char *err,
                          size_t err_size) {
    uint8_t role = 0;
    const uint8_t *request = NULL;
    uint32_t request_length = 0;
    if (tk_get_u8(cursor, remaining, &role) != 0 ||
        tk_get_blob(cursor, remaining, &request, &request_length) != 0) {
        snprintf(err, err_size, "invalid forward params");
        return TK_ERR_BAD_REQUEST;
    }
    tk_helper *helper = find_helper(role);
    if (helper == NULL) {
        snprintf(err, err_size, "helper %s is not open", role_name(role));
        return TK_ERR_UNAVAILABLE;
    }
    tk_buf reply;
    tk_buf_init(&reply);
    int result = helper_round_trip(helper, request, request_length, &reply, err, err_size);
    if (result == TK_OK && tk_put_blob(response, reply.data, (uint32_t)reply.len) != 0) {
        snprintf(err, err_size, "out of memory");
        result = TK_ERR_INTERNAL;
    }
    tk_buf_free(&reply);
    return result;
}

/* A FILE request goes to tekfiled, whose reply is a u16 code, then the result or an error string. */
static int handle_file(const uint8_t **cursor, size_t *remaining, tk_buf *response, char *err,
                       size_t err_size) {
    const uint8_t *body = *cursor;
    size_t body_length = *remaining;
    *cursor = body + body_length;
    *remaining = 0;
    if (body_length == 0) {
        snprintf(err, err_size, "missing file operation");
        return TK_ERR_BAD_REQUEST;
    }
    int code = ensure_filed_helper(err, err_size);
    if (code != TK_OK) {
        return code;
    }
    tk_helper *helper = find_helper(TK_ROLE_FILED);
    if (helper == NULL) {
        snprintf(err, err_size, "filed helper is not open");
        return TK_ERR_UNAVAILABLE;
    }
    tk_buf reply;
    tk_buf_init(&reply);
    int result = helper_round_trip(helper, body, body_length, &reply, err, err_size);
    if (result == TK_OK) {
        const uint8_t *reply_cursor = reply.data;
        size_t reply_remaining = reply.len;
        uint16_t file_code = 0;
        if (tk_get_u16(&reply_cursor, &reply_remaining, &file_code) != 0) {
            snprintf(err, err_size, "invalid filed reply");
            result = TK_ERR_PROTOCOL;
        } else if (file_code != TK_OK) {
            if (tk_get_str(&reply_cursor, &reply_remaining, err, err_size) != 0) {
                snprintf(err, err_size, "file operation failed (%u)", (unsigned)file_code);
            }
            result = file_code > TK_ERR_INTERNAL ? TK_ERR_INTERNAL : (int)file_code;
        } else if (tk_put_bytes(response, reply_cursor, reply_remaining) != 0) {
            snprintf(err, err_size, "out of memory");
            result = TK_ERR_INTERNAL;
        }
    }
    tk_buf_free(&reply);
    return result;
}

static void handle_request(uint32_t id, uint8_t op, const uint8_t *body, size_t length) {
    const uint8_t *cursor = body;
    size_t remaining = length;
    tk_buf response;
    tk_buf_init(&response);
    char err[TK_MAX_ERROR] = "";
    int code;
    switch (op) {
        case TK_OP_PING:
            code = handle_ping(&response);
            break;
        case TK_OP_OPEN_HELPER:
            code = handle_open_helper(&cursor, &remaining, &response, err, sizeof(err));
            break;
        case TK_OP_CLOSE_HELPER:
            code = handle_close_helper(&cursor, &remaining, err, sizeof(err));
            break;
        case TK_OP_LIST_HELPERS:
            code = handle_list_helpers(&response);
            break;
        case TK_OP_FORWARD:
            code = handle_forward(&cursor, &remaining, &response, err, sizeof(err));
            break;
        case TK_OP_FILE:
            code = handle_file(&cursor, &remaining, &response, err, sizeof(err));
            break;
        case TK_OP_SHUTDOWN:
            g_shutdown = 1;
            code = TK_OK;
            break;
        default:
            snprintf(err, sizeof(err), "unknown operation %u", (unsigned)op);
            code = TK_ERR_UNKNOWN_METHOD;
            break;
    }
    if (code == TK_OK && remaining != 0) {
        snprintf(err, sizeof(err), "trailing bytes in request");
        code = TK_ERR_BAD_REQUEST;
    }
    if (g_controller < 0) {
        tk_buf_free(&response);
        return;
    }
    int written;
    if (code == TK_OK) {
        written = tk_write_response(g_controller, id, response.data, response.len);
    } else {
        written = tk_write_error(g_controller, id, (uint16_t)code, err);
    }
    if (written != 0) {
        log_message("controller disconnected while writing a reply");
        notify_controller_lost();
    }
    tk_buf_free(&response);
}

static void handle_controller_readable(void) {
    tk_buf frame;
    tk_buf_init(&frame);
    int read = tk_read_frame(g_controller, &frame, 0);
    if (read == 0) {
        tk_buf_free(&frame);
        return;
    }
    if (read == -2) {
        log_message("controller sent an oversized frame");
        tk_buf_free(&frame);
        notify_controller_lost();
        return;
    }
    if (read < 0) {
        log_message("controller disconnected");
        tk_buf_free(&frame);
        notify_controller_lost();
        return;
    }
    const uint8_t *cursor = frame.data;
    size_t remaining = frame.len;
    uint8_t type = 0;
    uint32_t id = 0;
    uint8_t op = 0;
    if (tk_get_u8(&cursor, &remaining, &type) != 0 || type != TK_FRAME_REQUEST ||
        tk_get_u32(&cursor, &remaining, &id) != 0 || tk_get_u8(&cursor, &remaining, &op) != 0) {
        if (tk_write_error(g_controller, 0, TK_ERR_PROTOCOL, "invalid request frame") != 0) {
            notify_controller_lost();
        }
        tk_buf_free(&frame);
        return;
    }
    handle_request(id, op, cursor, remaining);
    tk_buf_free(&frame);
}

static void pending_reset(void) {
    if (g_pending.fd >= 0) {
        close(g_pending.fd);
    }
    free(g_pending.payload);
    memset(&g_pending, 0, sizeof(g_pending));
    g_pending.fd = -1;
}

static void pending_start(int fd) {
    pending_reset();
    g_pending.fd = fd;
    g_pending.deadline_ms = now_ms() + TKU_HELLO_TIMEOUT_MS;
}

/* Reads everything available without blocking: 1 complete, 0 more needed, -1 failed. */
static int pending_pump(void) {
    for (;;) {
        if (g_pending.header_length < sizeof(g_pending.header)) {
            ssize_t count = recv(g_pending.fd, g_pending.header + g_pending.header_length,
                                 sizeof(g_pending.header) - g_pending.header_length, 0);
            if (count > 0) {
                g_pending.header_length += (size_t)count;
                continue;
            }
            if (count == 0) {
                return -1;
            }
            if (errno == EINTR) {
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                return 0;
            }
            return -1;
        }
        if (g_pending.payload == NULL) {
            const uint8_t *header = g_pending.header;
            uint32_t length = ((uint32_t)header[0] << 24) | ((uint32_t)header[1] << 16) |
                              ((uint32_t)header[2] << 8) | header[3];
            if (length == 0 || length > TK_MAX_FRAME) {
                return -1;
            }
            g_pending.payload = malloc(length);
            if (g_pending.payload == NULL) {
                return -1;
            }
            g_pending.payload_capacity = length;
        }
        ssize_t count = recv(g_pending.fd, g_pending.payload + g_pending.payload_length,
                             g_pending.payload_capacity - g_pending.payload_length, 0);
        if (count > 0) {
            g_pending.payload_length += (size_t)count;
            if (g_pending.payload_length == g_pending.payload_capacity) {
                return 1;
            }
            continue;
        }
        if (count == 0) {
            return -1;
        }
        if (errno == EINTR) {
            continue;
        }
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            return 0;
        }
        return -1;
    }
}

/*
 * The HELLO layout (type, u16 version, str token, u32 pid, u32 uid) is frozen across releases, so
 * a controller of any release can be authenticated before its version is looked at.
 */
static int hello_parse(const uint8_t *data, size_t length, uint16_t *version, char *token,
                       size_t token_size, uint32_t *pid, uint32_t *uid, char *err, size_t err_size) {
    const uint8_t *cursor = data;
    size_t remaining = length;
    uint8_t type = 0;
    if (tk_get_u8(&cursor, &remaining, &type) != 0 || type != TK_FRAME_HELLO) {
        snprintf(err, err_size, "expected a hello frame");
        return TK_ERR_PROTOCOL;
    }
    if (tk_get_u16(&cursor, &remaining, version) != 0 ||
        tk_get_str(&cursor, &remaining, token, token_size) != 0 ||
        tk_get_u32(&cursor, &remaining, pid) != 0 || tk_get_u32(&cursor, &remaining, uid) != 0) {
        snprintf(err, err_size, "hello frame is malformed");
        return TK_ERR_PROTOCOL;
    }
    if (remaining != 0) {
        snprintf(err, err_size, "hello frame has trailing bytes");
        return TK_ERR_PROTOCOL;
    }
    return TK_OK;
}

/* Authenticates the pending connection and makes it the controller. */
static int controller_adopt(void) {
    int fd = g_pending.fd;
    char err[TK_MAX_SMALL_STRING] = "";
    uid_t peer_uid = 0;
    pid_t peer_pid = 0;
    if (peer_credentials(fd, &peer_uid, &peer_pid) != 0) {
        snprintf(err, sizeof(err), "could not read peer credentials");
        (void)tk_write_error(fd, 0, TK_ERR_PERMISSION_DENIED, err);
        return -1;
    }
    if (!controller_uid_allowed(peer_uid)) {
        snprintf(err, sizeof(err), "controller uid %u is not allowed", (unsigned)peer_uid);
        (void)tk_write_error(fd, 0, TK_ERR_PERMISSION_DENIED, err);
        return -1;
    }
    char token[TK_MAX_SMALL_STRING];
    uint16_t version = 0;
    uint32_t claimed_pid = 0;
    uint32_t claimed_uid = 0;
    int code = hello_parse(g_pending.payload, g_pending.payload_length, &version, token,
                           sizeof(token), &claimed_pid, &claimed_uid, err, sizeof(err));
    if (code != TK_OK) {
        (void)tk_write_error(fd, 0, (uint16_t)code, err);
        return -1;
    }
    if (!token_matches(token)) {
        (void)tk_write_error(fd, 0, TK_ERR_PERMISSION_DENIED, "invalid controller token");
        return -1;
    }
    if (claimed_pid != (uint32_t)peer_pid || claimed_uid != (uint32_t)peer_uid) {
        (void)tk_write_error(fd, 0, TK_ERR_PERMISSION_DENIED,
                             "claimed pid or uid does not match the peer credentials");
        return -1;
    }
    if (version != TK_PROTOCOL_VERSION) {
        /* Yield rule: an authenticated controller of another release replaces this tekrootd. It
         * exits so that release can launch its own binary on the freed socket. */
        snprintf(err, sizeof(err), "tekrootd speaks protocol %u, not %u; exiting for the controller",
                 (unsigned)TK_PROTOCOL_VERSION, (unsigned)version);
        log_message("%s", err);
        (void)tk_write_error(fd, 0, TK_ERR_UNAVAILABLE, err);
        g_shutdown = 1;
        return -1;
    }
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0 || fcntl(fd, F_SETFL, flags & ~O_NONBLOCK) != 0) {
        return -1;
    }
    char process_name[64];
    tk_read_process_name(process_name, sizeof(process_name));
    tk_buf ack;
    tk_buf_init(&ack);
    int ack_written = -1;
    if (tk_put_u8(&ack, TK_FRAME_HELLO_ACK) == 0 && tk_put_u32(&ack, (uint32_t)getpid()) == 0 &&
        tk_put_u32(&ack, (uint32_t)getuid()) == 0 && tk_put_str(&ack, process_name) == 0) {
        ack_written = tk_write_frame(fd, &ack);
    }
    tk_buf_free(&ack);
    if (ack_written != 0) {
        return -1;
    }
    if (g_controller >= 0) {
        log_message("replacing the previous controller connection");
        close(g_controller);
    }
    g_controller = fd;
    g_pending.fd = -1;
    free(g_pending.payload);
    memset(&g_pending, 0, sizeof(g_pending));
    g_pending.fd = -1;
    log_message("controller connected (pid %d, uid %u)", (int)peer_pid, (unsigned)peer_uid);
    return 0;
}

/*
 * Peers are filtered by SO_PEERCRED before they may occupy the single handshake slot, so another
 * process connecting in a loop cannot keep teksystemd from completing its handshake.
 */
static void accept_connection(int listener) {
    int fd = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) {
        log_message("accept failed: %s", strerror(errno));
        return;
    }
    uid_t peer_uid = 0;
    pid_t peer_pid = 0;
    if (peer_credentials(fd, &peer_uid, &peer_pid) != 0 || !controller_uid_allowed(peer_uid)) {
        log_message("rejected a connection from uid %u (pid %d)", (unsigned)peer_uid, (int)peer_pid);
        close(fd);
        return;
    }
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) != 0) {
        close(fd);
        return;
    }
    pending_start(fd);
}

static void shutdown_helpers(void) {
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        if (!g_helpers[i].used) {
            continue;
        }
        pid_t pid = g_helpers[i].pid;
        int fd = g_helpers[i].fd;
        g_helpers[i].used = 0;
        g_helpers[i].fd = -1;
        if (pid > 0) {
            (void)kill(pid, SIGKILL);
        }
        if (fd >= 0) {
            close(fd);
        }
        while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {
        }
    }
}

static socklen_t control_socket_address(struct sockaddr_un *address) {
    memset(address, 0, sizeof(*address));
    address->sun_family = AF_UNIX;
    size_t name_length = strlen(TKU_SOCKET_NAME);
    address->sun_path[0] = '\0';
    memcpy(address->sun_path + 1, TKU_SOCKET_NAME, name_length);
    return (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_length);
}

_Static_assert(sizeof(TKU_SOCKET_NAME) < sizeof(((struct sockaddr_un *)0)->sun_path),
               "the control socket name must fit sun_path");

/* Binds and listens on the abstract control socket; on failure *error holds the errno. */
static int bind_control_socket(int *error) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        *error = errno;
        return -1;
    }
    struct sockaddr_un address;
    socklen_t address_length = control_socket_address(&address);
    if (bind(fd, (struct sockaddr *)&address, address_length) != 0 || listen(fd, TKU_ACCEPT_BACKLOG) != 0) {
        *error = errno;
        close(fd);
        return -1;
    }
    return fd;
}

/* The pid of the root process listening on the control socket; SO_PEERCRED of a connecting
 * client reports the listener's credentials. */
static pid_t control_socket_holder(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) {
        return -1;
    }
    struct sockaddr_un address;
    socklen_t address_length = control_socket_address(&address);
    pid_t holder = -1;
    uid_t uid = 0;
    pid_t pid = 0;
    if (connect(fd, (struct sockaddr *)&address, address_length) == 0 &&
        peer_credentials(fd, &uid, &pid) == 0 && uid == 0 && pid > 0 && pid != getpid()) {
        holder = pid;
    }
    close(fd);
    return holder;
}

static int process_is_tekrootd(pid_t pid) {
    char path[64];
    char name[32];
    snprintf(path, sizeof(path), "/proc/%d/comm", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return 0;
    }
    ssize_t length = read(fd, name, sizeof(name) - 1);
    close(fd);
    if (length <= 0) {
        return 0;
    }
    name[length] = '\0';
    if (name[length - 1] == '\n') {
        name[length - 1] = '\0';
    }
    return strcmp(name, "tekrootd") == 0;
}

/*
 * Takes the control socket. A tekrootd is only launched when teksystemd cannot use the one that is
 * running (its token is lost or it stopped answering), so a launch replaces the holder: it is asked
 * to exit with SIGTERM and killed if it still holds the socket after TKU_REPLACE_TERM_MS.
 */
static int acquire_control_socket(void) {
    int error = 0;
    int fd = bind_control_socket(&error);
    if (fd >= 0 || error != EADDRINUSE) {
        if (fd < 0) {
            log_message("could not bind abstract socket %s: %s", TKU_SOCKET_NAME, strerror(error));
        }
        return fd;
    }
    pid_t holder = control_socket_holder();
    if (holder <= 0 || !process_is_tekrootd(holder)) {
        log_message("abstract socket %s is held by a process that is not tekrootd", TKU_SOCKET_NAME);
        return -1;
    }
    log_message("replacing the running tekrootd (pid %d)", (int)holder);
    (void)kill(holder, SIGTERM);
    int64_t kill_at = now_ms() + TKU_REPLACE_TERM_MS;
    int64_t give_up = kill_at + TKU_REPLACE_KILL_MS;
    int killed = 0;
    for (;;) {
        fd = bind_control_socket(&error);
        if (fd >= 0 || error != EADDRINUSE) {
            if (fd < 0) {
                log_message("could not bind abstract socket %s: %s", TKU_SOCKET_NAME, strerror(error));
            }
            return fd;
        }
        int64_t now = now_ms();
        if (now >= give_up) {
            log_message("tekrootd pid %d did not release %s", (int)holder, TKU_SOCKET_NAME);
            return -1;
        }
        if (!killed && now >= kill_at) {
            log_message("tekrootd pid %d ignored SIGTERM; killing it", (int)holder);
            (void)kill(holder, SIGKILL);
            killed = 1;
        }
        struct timespec pause = {.tv_sec = 0, .tv_nsec = TKU_REPLACE_POLL_MS * 1000000L};
        (void)nanosleep(&pause, NULL);
    }
}

static void handle_signal(int signal_number) {
    (void)signal_number;
    g_terminate = 1;
}

static void install_signal_handlers(void) {
    struct sigaction action;
    memset(&action, 0, sizeof(action));
    action.sa_handler = handle_signal;
    sigemptyset(&action.sa_mask);
    (void)sigaction(SIGTERM, &action, NULL);
    (void)sigaction(SIGINT, &action, NULL);
    (void)signal(SIGPIPE, SIG_IGN);
    (void)signal(SIGHUP, SIG_IGN);
}

int rootd_main(const char *token) {
    snprintf(g_token, sizeof(g_token), "%s", token);
    for (int i = 0; i < TKU_MAX_HELPERS; i++) {
        g_helpers[i].fd = -1;
    }
    g_pending.fd = -1;
    install_signal_handlers();
    /* Files written by tekfiled must be readable by teksystemd and the installer whatever umask the
     * vendor command service passed down; secrets are protected by explicit modes instead. */
    umask(022);
    (void)prctl(PR_SET_NAME, "tekrootd", 0, 0, 0);
    /*
     * The engineering-mode command service is a one-shot init service: it reclaims a finished
     * command's session and process group, and init kills the service's process cgroup when it
     * stops it. The daemon leaves both before it can outlive the command that started it.
     */
    tk_cgroup_detach("tekrootd");
    if (setsid() < 0) {
        int saved = errno;
        if (saved == EPERM) {
            log_message("setsid: already a process-group leader; continuing detached");
        } else {
            log_message("setsid failed: %s (continuing in the launcher's session)", strerror(saved));
        }
    } else {
        log_message("detached from the launcher's session");
    }
    log_message("starting as uid %u (pid %d)", (unsigned)getuid(), (int)getpid());
    int listener = acquire_control_socket();
    if (listener < 0) {
        return 1;
    }
    g_listener = listener;
    log_message("listening for controllers");
    g_controller_seen_ms = now_ms();

    while (!g_shutdown && !g_terminate) {
        reap_children();
        int timeout = TKU_REAP_INTERVAL_MS;
        if (g_controller >= 0 || g_pending.fd >= 0) {
            g_controller_seen_ms = now_ms();
        } else if (now_ms() - g_controller_seen_ms >= TK_NO_CONTROLLER_EXIT_MS) {
            log_message("no controller for %d ms; exiting", TK_NO_CONTROLLER_EXIT_MS);
            break;
        }
        struct pollfd fds[3];
        nfds_t count = 0;
        int controller_index = -1;
        int listener_index = -1;
        int pending_index = -1;
        if (g_controller >= 0) {
            controller_index = (int)count;
            fds[count].fd = g_controller;
            fds[count].events = POLLIN;
            fds[count].revents = 0;
            count++;
        }
        listener_index = (int)count;
        fds[count].fd = listener;
        fds[count].events = POLLIN;
        fds[count].revents = 0;
        count++;
        if (g_pending.fd >= 0) {
            int64_t remaining = g_pending.deadline_ms - now_ms();
            if (remaining <= 0) {
                log_message("controller handshake timed out");
                pending_reset();
            } else {
                if (remaining < timeout) {
                    timeout = (int)remaining;
                }
                pending_index = (int)count;
                fds[count].fd = g_pending.fd;
                fds[count].events = POLLIN;
                fds[count].revents = 0;
                count++;
            }
        }
        int ready;
        do {
            ready = poll(fds, count, timeout);
        } while (ready < 0 && errno == EINTR);
        if (ready < 0) {
            log_message("poll failed: %s", strerror(errno));
            break;
        }
        if (ready == 0) {
            continue;
        }
        if (pending_index >= 0 &&
            (fds[pending_index].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            int pump = pending_pump();
            if (pump < 0) {
                pending_reset();
            } else if (pump > 0) {
                if (controller_adopt() != 0) {
                    pending_reset();
                }
            }
        }
        if (g_controller >= 0 && controller_index >= 0 &&
            fds[controller_index].fd == g_controller &&
            (fds[controller_index].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            handle_controller_readable();
        }
        if ((fds[listener_index].revents & POLLIN) != 0) {
            accept_connection(listener);
        }
    }

    log_message("shutting down");
    pending_reset();
    shutdown_helpers();
    if (g_controller >= 0) {
        close(g_controller);
        g_controller = -1;
    }
    close(listener);
    log_message("exited");
    return 0;
}
