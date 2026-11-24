#define _GNU_SOURCE 1
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#include "ops.h"
#include "proto.h"

#define MAX_PRIVS 16
#define CONTROLLER_DEADLINE_MS 10000
#define PRIV_READY_TIMEOUT_MS 5000
#define FORWARD_TIMEOUT_MS 10000

typedef struct {
    char package_name[256];
    uid_t uid;
    pid_t pid;
    int in_fd;
    int out_fd;
    int online;
} priv_process;

static priv_process privs[MAX_PRIVS];
static int priv_count;
static char self_path[512];
static const char *g_token;
static int g_control = -1;

static void log_line(const char *message) {
    fprintf(stderr, "tekit-cmdsrv: %s\n", message);
    fflush(stderr);
}

static int send_error(int fd, uint32_t id, uint16_t code, const char *message) {
    return tk_write_error(fd, id, code, message);
}

static int send_response_empty(int fd, uint32_t id) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u8(&frame, TK_FRAME_RESPONSE) != 0 || tk_put_u32(&frame, id) != 0) {
        goto done;
    }
    result = tk_write_frame(fd, &frame);
done:
    tk_buf_free(&frame);
    return result;
}

static int send_response_blob(int fd, uint32_t id, const uint8_t *data, uint32_t length) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u8(&frame, TK_FRAME_RESPONSE) != 0 || tk_put_u32(&frame, id) != 0 ||
        tk_put_blob(&frame, data, length) != 0) {
        goto done;
    }
    result = tk_write_frame(fd, &frame);
done:
    tk_buf_free(&frame);
    return result;
}

static priv_process *find_priv(const char *package_name) {
    for (int i = 0; i < priv_count; i++) {
        if (privs[i].online && strcmp(privs[i].package_name, package_name) == 0) {
            return &privs[i];
        }
    }
    return NULL;
}

static void close_priv(priv_process *priv) {
    int in_fd = priv->in_fd;
    int out_fd = priv->out_fd;
    priv->in_fd = -1;
    priv->out_fd = -1;
    if (in_fd >= 0) {
        close(in_fd);
    }
    if (out_fd >= 0 && out_fd != in_fd) {
        close(out_fd);
    }
    priv->online = 0;
}

static void remove_priv(int index) {
    close_priv(&privs[index]);
    for (int i = index; i + 1 < priv_count; i++) {
        privs[i] = privs[i + 1];
    }
    priv_count--;
}

static void reap_children(void) {
    int status;
    pid_t pid;
    while ((pid = waitpid(-1, &status, WNOHANG)) > 0) {
        for (int i = 0; i < priv_count; i++) {
            if (privs[i].pid == pid) {
                int code = WIFEXITED(status) ? WEXITSTATUS(status) : -WTERMSIG(status);
                char pkg[256];
                snprintf(pkg, sizeof(pkg), "%s", privs[i].package_name);
                uid_t priv_uid = privs[i].uid;
                remove_priv(i);
                log_line("cmdsrvpriv exited");
                if (g_control >= 0) {
                    tk_buf payload;
                    tk_buf_init(&payload);
                    if (tk_put_str(&payload, pkg) == 0 && tk_put_u32(&payload, (uint32_t)pid) == 0 &&
                        tk_put_u32(&payload, (uint32_t)priv_uid) == 0 &&
                        tk_put_u32(&payload, (uint32_t)code) == 0) {
                        tk_write_event(g_control, TK_EVT_PRIV_EXIT, &payload);
                    }
                    tk_buf_free(&payload);
                }
                break;
            }
        }
    }
}

static int wait_priv_ready(int fd, uid_t expected_uid, pid_t *pid, char *err, size_t err_size) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = TK_ERR_IO;
    int read = tk_read_frame(fd, &frame, PRIV_READY_TIMEOUT_MS);
    if (read <= 0) {
        snprintf(err, err_size, read == 0 ? "cmdsrvpriv handshake timed out" : "cmdsrvpriv closed during handshake");
        goto done;
    }
    const uint8_t *cursor = frame.data;
    size_t remaining = frame.len;
    uint8_t type = 0;
    uint32_t child_pid = 0;
    uint32_t child_uid = 0;
    char context[256];
    if (tk_get_u8(&cursor, &remaining, &type) != 0 || type != TK_FRAME_PRIV_HELLO ||
        tk_get_u32(&cursor, &remaining, &child_pid) != 0 ||
        tk_get_u32(&cursor, &remaining, &child_uid) != 0 ||
        tk_get_str(&cursor, &remaining, context, sizeof(context)) != 0) {
        snprintf(err, err_size, "invalid cmdsrvpriv handshake");
        result = TK_ERR_PROTOCOL;
        goto done;
    }
    if (child_uid != (uint32_t)expected_uid) {
        snprintf(err, err_size, "cmdsrvpriv reported uid %u, expected %u", child_uid, (unsigned)expected_uid);
        result = TK_ERR_PERMISSION_DENIED;
        goto done;
    }
    *pid = (pid_t)child_pid;
    result = TK_OK;
done:
    tk_buf_free(&frame);
    return result;
}

static int open_priv(const char *package_name, uid_t uid, pid_t *pid, char *err, size_t err_size) {
    priv_process *existing = find_priv(package_name);
    if (existing != NULL) {
        if (existing->uid != uid) {
            snprintf(err, err_size, "cmdsrvpriv for %s uses uid %u", package_name, (unsigned)existing->uid);
            return TK_ERR_BAD_REQUEST;
        }
        *pid = existing->pid;
        return TK_OK;
    }
    if (priv_count >= MAX_PRIVS) {
        snprintf(err, err_size, "too many cmdsrvpriv processes");
        return TK_ERR_UNAVAILABLE;
    }
    if (uid < 10000) {
        snprintf(err, err_size, "%s does not run as an application UID", package_name);
        return TK_ERR_BAD_REQUEST;
    }

    int sockets[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sockets) != 0) {
        snprintf(err, err_size, "socketpair failed: %s", strerror(errno));
        return TK_ERR_IO;
    }
    char uid_text[16];
    snprintf(uid_text, sizeof(uid_text), "%u", (unsigned)uid);
    pid_t child = fork();
    if (child < 0) {
        close(sockets[0]);
        close(sockets[1]);
        snprintf(err, err_size, "fork failed: %s", strerror(errno));
        return TK_ERR_IO;
    }
    if (child == 0) {
        close(sockets[0]);
        if (dup2(sockets[1], STDIN_FILENO) < 0 || dup2(sockets[1], STDOUT_FILENO) < 0) {
            _exit(127);
        }
        close(sockets[1]);
        int devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (devnull >= 0) {
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        execl(self_path, self_path, "--priv", package_name, uid_text, (char *)NULL);
        _exit(127);
    }

    close(sockets[1]);
    int ready = wait_priv_ready(sockets[0], uid, pid, err, err_size);
    if (ready != TK_OK) {
        close(sockets[0]);
        kill(child, SIGKILL);
        waitpid(child, NULL, 0);
        return ready;
    }
    priv_process *slot = &privs[priv_count++];
    memset(slot, 0, sizeof(*slot));
    snprintf(slot->package_name, sizeof(slot->package_name), "%s", package_name);
    slot->uid = uid;
    slot->pid = child;
    slot->in_fd = sockets[0];
    slot->out_fd = sockets[0];
    slot->online = 1;
    return TK_OK;
}

static int forward_request(const char *package_name, uint32_t id, const uint8_t *request, uint32_t length,
                           int fd, char *err, size_t err_size) {
    priv_process *priv = find_priv(package_name);
    if (priv == NULL) {
        snprintf(err, err_size, "no cmdsrvpriv for %s", package_name);
        return TK_ERR_UNAVAILABLE;
    }
    tk_buf frame;
    tk_buf_init(&frame);
    int result = TK_ERR_IO;
    if (tk_put_u8(&frame, TK_FRAME_PRIV_REQUEST) != 0 || tk_put_u32(&frame, id) != 0 ||
        tk_put_blob(&frame, request, length) != 0) {
        snprintf(err, err_size, "request is too large");
        result = TK_ERR_BAD_REQUEST;
        goto done;
    }
    if (tk_write_frame(priv->out_fd, &frame) != 0) {
        snprintf(err, err_size, "could not write to cmdsrvpriv for %s", package_name);
        goto done;
    }

    tk_buf reply;
    tk_buf_init(&reply);
    int read = tk_read_frame(priv->in_fd, &reply, FORWARD_TIMEOUT_MS);
    if (read <= 0) {
        snprintf(err, err_size, read == 0 ? "cmdsrvpriv timed out" : "cmdsrvpriv disconnected");
        tk_buf_free(&reply);
        result = read == 0 ? TK_ERR_TIMEOUT : TK_ERR_DISCONNECTED;
        goto done;
    }
    const uint8_t *cursor = reply.data;
    size_t remaining = reply.len;
    uint8_t type = 0;
    uint32_t reply_id = 0;
    if (tk_get_u8(&cursor, &remaining, &type) != 0 || tk_get_u32(&cursor, &remaining, &reply_id) != 0) {
        tk_buf_free(&reply);
        snprintf(err, err_size, "invalid cmdsrvpriv reply");
        result = TK_ERR_PROTOCOL;
        goto done;
    }
    if (type == TK_FRAME_ERROR) {
        uint16_t code = TK_ERR_INTERNAL;
        char message[512];
        if (tk_get_u16(&cursor, &remaining, &code) != 0 ||
            tk_get_str(&cursor, &remaining, message, sizeof(message)) != 0) {
            snprintf(err, err_size, "invalid cmdsrvpriv error");
            result = TK_ERR_PROTOCOL;
        } else {
            snprintf(err, err_size, "%s", message);
            result = code;
        }
        tk_buf_free(&reply);
        goto done;
    }
    if (type != TK_FRAME_PRIV_RESPONSE) {
        tk_buf_free(&reply);
        snprintf(err, err_size, "unexpected cmdsrvpriv frame");
        result = TK_ERR_PROTOCOL;
        goto done;
    }
    const uint8_t *payload = NULL;
    uint32_t payload_length = 0;
    if (tk_get_blob(&cursor, &remaining, &payload, &payload_length) != 0) {
        tk_buf_free(&reply);
        snprintf(err, err_size, "invalid cmdsrvpriv response");
        result = TK_ERR_PROTOCOL;
        goto done;
    }
    result = send_response_blob(fd, id, payload, payload_length) == 0 ? TK_OK : TK_ERR_DISCONNECTED;
    tk_buf_free(&reply);
done:
    tk_buf_free(&frame);
    return result;
}

static int run_root_program(char *const argv[], char *err, size_t err_size) {
    pid_t child = fork();
    if (child < 0) {
        snprintf(err, err_size, "fork failed: %s", strerror(errno));
        return TK_ERR_IO;
    }
    if (child == 0) {
        int devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (devnull >= 0) {
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        execv(argv[0], argv);
        _exit(127);
    }
    int status = 0;
    for (int attempt = 0; attempt < 50; attempt++) {
        pid_t result = waitpid(child, &status, WNOHANG);
        if (result == child) {
            if (WIFEXITED(status) && WEXITSTATUS(status) == 0) {
                return TK_OK;
            }
            snprintf(err, err_size, "%s exited with %d", argv[0],
                     WIFEXITED(status) ? WEXITSTATUS(status) : -1);
            return TK_ERR_IO;
        }
        if (result < 0) {
            snprintf(err, err_size, "waitpid failed: %s", strerror(errno));
            return TK_ERR_IO;
        }
        usleep(100000);
    }
    kill(child, SIGKILL);
    waitpid(child, NULL, 0);
    snprintf(err, err_size, "%s timed out", argv[0]);
    return TK_ERR_TIMEOUT;
}

static int handle_request(int control, uint32_t id, uint8_t op, const uint8_t *cursor, size_t remaining,
                          int *shutdown) {
    char err[512] = "";
    switch (op) {
        case 0: { /* PING */
            char context[256];
            tk_read_context(context, sizeof(context));
            tk_buf frame;
            tk_buf_init(&frame);
            int result = TK_ERR_INTERNAL;
            if (tk_put_u8(&frame, TK_FRAME_RESPONSE) == 0 && tk_put_u32(&frame, id) == 0 &&
                tk_put_u32(&frame, (uint32_t)getpid()) == 0 && tk_put_u32(&frame, (uint32_t)getuid()) == 0 &&
                tk_put_str(&frame, context) == 0 && tk_write_frame(control, &frame) == 0) {
                result = TK_OK;
            }
            tk_buf_free(&frame);
            return result;
        }
        case 1: { /* OPEN: package, uid */
            char package_name[256];
            uint32_t uid = 0;
            pid_t pid = 0;
            if (tk_get_str(&cursor, &remaining, package_name, sizeof(package_name)) != 0 ||
                tk_get_u32(&cursor, &remaining, &uid) != 0) {
                send_error(control, id, TK_ERR_BAD_REQUEST, "invalid openPriv params");
                return TK_OK;
            }
            int code = open_priv(package_name, (uid_t)uid, &pid, err, sizeof(err));
            if (code != TK_OK) {
                send_error(control, id, (uint16_t)code, err);
                return TK_OK;
            }
            tk_buf frame;
            tk_buf_init(&frame);
            if (tk_put_u8(&frame, TK_FRAME_RESPONSE) == 0 && tk_put_u32(&frame, id) == 0 &&
                tk_put_u32(&frame, (uint32_t)pid) == 0 && tk_put_u32(&frame, uid) == 0) {
                tk_write_frame(control, &frame);
            }
            tk_buf_free(&frame);
            return TK_OK;
        }
        case 2: { /* CLOSE: package */
            char package_name[256];
            if (tk_get_str(&cursor, &remaining, package_name, sizeof(package_name)) != 0) {
                send_error(control, id, TK_ERR_BAD_REQUEST, "invalid closePriv params");
                return TK_OK;
            }
            priv_process *priv = find_priv(package_name);
            if (priv != NULL) {
                pid_t pid = priv->pid;
                /* Ask the child to exit, then never wait on a stuck child. */
                tk_buf request;
                tk_buf_init(&request);
                uint8_t op_shutdown = PRIV_SHUTDOWN;
                if (tk_put_u8(&request, TK_FRAME_PRIV_REQUEST) == 0 && tk_put_u32(&request, 0) == 0 &&
                    tk_put_blob(&request, &op_shutdown, 1) == 0) {
                    tk_write_frame(priv->out_fd, &request);
                }
                tk_buf_free(&request);
                close_priv(priv);
                for (int i = 0; i < priv_count; i++) {
                    if (strcmp(privs[i].package_name, package_name) == 0) {
                        remove_priv(i);
                        break;
                    }
                }
                for (int attempt = 0; attempt < 20; attempt++) {
                    pid_t result = waitpid(pid, NULL, WNOHANG);
                    if (result == pid || result < 0) {
                        break;
                    }
                    usleep(100000);
                }
                kill(pid, SIGKILL);
            }
            send_response_empty(control, id);
            return TK_OK;
        }
        case 3: { /* FORWARD: package, blob */
            char package_name[256];
            const uint8_t *payload = NULL;
            uint32_t payload_length = 0;
            if (tk_get_str(&cursor, &remaining, package_name, sizeof(package_name)) != 0 ||
                tk_get_blob(&cursor, &remaining, &payload, &payload_length) != 0) {
                send_error(control, id, TK_ERR_BAD_REQUEST, "invalid forward params");
                return TK_OK;
            }
            int code = forward_request(package_name, id, payload, payload_length, control, err, sizeof(err));
            if (code != TK_OK) {
                send_error(control, id, (uint16_t)code, err);
            }
            return TK_OK;
        }
        case 4: { /* LIST */
            tk_buf frame;
            tk_buf_init(&frame);
            uint32_t online = 0;
            for (int i = 0; i < priv_count; i++) {
                if (privs[i].online) {
                    online++;
                }
            }
            if (tk_put_u8(&frame, TK_FRAME_RESPONSE) == 0 && tk_put_u32(&frame, id) == 0 &&
                tk_put_u32(&frame, online) == 0) {
                for (int i = 0; i < priv_count; i++) {
                    if (!privs[i].online) {
                        continue;
                    }
                    tk_put_str(&frame, privs[i].package_name);
                    tk_put_u32(&frame, (uint32_t)privs[i].pid);
                    tk_put_u32(&frame, (uint32_t)privs[i].uid);
                }
                tk_write_frame(control, &frame);
            }
            tk_buf_free(&frame);
            return TK_OK;
        }
        case 5: { /* SHUTDOWN */
            *shutdown = 1;
            send_response_empty(control, id);
            return TK_OK;
        }
        case 6: { /* SET_ASSISTANT: component */
            char component[256];
            if (tk_get_str(&cursor, &remaining, component, sizeof(component)) != 0 ||
                component[0] == '\0' || strchr(component, ' ') != NULL) {
                send_error(control, id, TK_ERR_BAD_REQUEST, "invalid setAssistant component");
                return TK_OK;
            }
            char *argv[] = {
                "/system/bin/settings", "put", "secure", "assistant", component, NULL,
            };
            int code = run_root_program(argv, err, sizeof(err));
            if (code != TK_OK) {
                send_error(control, id, (uint16_t)code, err);
                return TK_OK;
            }
            send_response_empty(control, id);
            return TK_OK;
        }
        case 7: { /* START_REMOTE_DOWNLOAD: fixed MDM service intent */
            char *argv[] = {
                "/system/bin/am", "startservice",
                "-n", "com.iflytek.mdmservice/com.iflytek.mdmservice.service.RemoteDownloadService",
                "--ei", "remotedownloadappinfo_now", "1",
                NULL,
            };
            int code = run_root_program(argv, err, sizeof(err));
            if (code != TK_OK) {
                send_error(control, id, (uint16_t)code, err);
                return TK_OK;
            }
            send_response_empty(control, id);
            return TK_OK;
        }
        default:
            send_error(control, id, TK_ERR_UNKNOWN_METHOD, "unknown cmdsrv method");
            return TK_OK;
    }
}

static int controller_allowed(uid_t uid) {
    // The normal App activation runs eng as the engineering app (uid 1000). The ADB bootstrap
    // path uses shell (2000), and debugging can use root. The random token and the SELinux socket
    // rules remain the access boundary; this only removes the accidental root-only assumption.
    return uid == 0 || uid == 1000 || uid == 2000;
}

static int controller_hello(int fd) {
    tk_buf frame;
    tk_buf_init(&frame);
    int read = tk_read_frame(fd, &frame, CONTROLLER_DEADLINE_MS);
    if (read <= 0) {
        tk_buf_free(&frame);
        return -1;
    }
    const uint8_t *cursor = frame.data;
    size_t remaining = frame.len;
    uint8_t type = 0;
    uint16_t version = 0;
    char token[256];
    uint32_t pid = 0;
    uint32_t uid = 0;
    if (tk_get_u8(&cursor, &remaining, &type) != 0 || type != TK_FRAME_HELLO ||
        tk_get_u16(&cursor, &remaining, &version) != 0 || version != 1 ||
        tk_get_str(&cursor, &remaining, token, sizeof(token)) != 0 ||
        tk_get_u32(&cursor, &remaining, &pid) != 0 || tk_get_u32(&cursor, &remaining, &uid) != 0) {
        tk_buf_free(&frame);
        send_error(fd, 0, TK_ERR_PROTOCOL, "invalid hello");
        return -1;
    }
    tk_buf_free(&frame);
    struct ucred credentials;
    socklen_t length = sizeof(credentials);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &credentials, &length) != 0 ||
        !controller_allowed(credentials.uid)) {
        send_error(fd, 0, TK_ERR_PERMISSION_DENIED, "controller uid is not allowed");
        return -1;
    }
    if (g_token == NULL || strcmp(token, g_token) != 0) {
        send_error(fd, 0, TK_ERR_PERMISSION_DENIED, "invalid controller token");
        return -1;
    }
    char context[256];
    tk_read_context(context, sizeof(context));
    tk_buf ack;
    tk_buf_init(&ack);
    int result = -1;
    if (tk_put_u8(&ack, TK_FRAME_HELLO_ACK) == 0 && tk_put_u32(&ack, (uint32_t)getpid()) == 0 &&
        tk_put_u32(&ack, (uint32_t)getuid()) == 0 && tk_put_str(&ack, context) == 0 &&
        tk_write_frame(fd, &ack) == 0) {
        result = 0;
    }
    tk_buf_free(&ack);
    return result;
}

static int bind_control_socket(const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        return -1;
    }
    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    size_t name_length = strlen(name);
    if (name_length + 1 > sizeof(address.sun_path)) {
        close(fd);
        return -1;
    }
    address.sun_path[0] = '\0';
    memcpy(address.sun_path + 1, name, name_length);
    socklen_t length = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_length);
    if (bind(fd, (struct sockaddr *)&address, length) != 0 || listen(fd, 4) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

int cmdsrv_main(const char *token) {
    g_token = token;
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, SIG_IGN);
    prctl(PR_SET_NAME, "tekit-cmdsrv", 0, 0, 0);
    ssize_t self_length = readlink("/proc/self/exe", self_path, sizeof(self_path) - 1);
    if (self_length <= 0) {
        log_line("could not resolve /proc/self/exe");
        return 1;
    }
    self_path[self_length] = '\0';

    if (getuid() != 0) {
        log_line("cmdsrv must run as root");
        return 1;
    }

    int listener = bind_control_socket("tekit-cmdsrv");
    if (listener < 0) {
        log_line("could not bind tekit-cmdsrv (already running?)");
        return 1;
    }

    struct pollfd pfd = {.fd = listener, .events = POLLIN};
    int ready = poll(&pfd, 1, CONTROLLER_DEADLINE_MS);
    if (ready <= 0) {
        log_line("no controller connected within 10 seconds");
        close(listener);
        return 1;
    }
    int control = accept(listener, NULL, NULL);
    close(listener);
    if (control < 0) {
        log_line("accept failed");
        return 1;
    }
    (void)fcntl(control, F_SETFD, FD_CLOEXEC);
    if (controller_hello(control) != 0) {
        close(control);
        return 1;
    }
    g_control = control;

    int shutdown = 0;
    while (!shutdown) {
        reap_children();
        tk_buf frame;
        tk_buf_init(&frame);
        int read = tk_read_frame(control, &frame, 250);
        if (read < 0) {
            tk_buf_free(&frame);
            break;
        }
        if (read == 0) {
            tk_buf_free(&frame);
            continue;
        }
        const uint8_t *cursor = frame.data;
        size_t remaining = frame.len;
        uint8_t type = 0;
        uint32_t id = 0;
        uint8_t op = 0;
        if (tk_get_u8(&cursor, &remaining, &type) != 0 || type != TK_FRAME_REQUEST ||
            tk_get_u32(&cursor, &remaining, &id) != 0 || tk_get_u8(&cursor, &remaining, &op) != 0) {
            tk_buf_free(&frame);
            send_error(control, 0, TK_ERR_PROTOCOL, "invalid request");
            continue;
        }
        handle_request(control, id, op, cursor, remaining, &shutdown);
        tk_buf_free(&frame);
    }

    for (int i = 0; i < priv_count; i++) {
        kill(privs[i].pid, SIGKILL);
        close_priv(&privs[i]);
    }
    close(control);
    return 0;
}
