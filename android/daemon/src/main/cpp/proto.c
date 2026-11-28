#include "proto.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

void tk_buf_init(tk_buf *buf) {
    buf->data = NULL;
    buf->len = 0;
    buf->cap = 0;
}

void tk_buf_free(tk_buf *buf) {
    free(buf->data);
    tk_buf_init(buf);
}

void tk_buf_clear(tk_buf *buf) {
    buf->len = 0;
}

static int tk_buf_reserve(tk_buf *buf, size_t extra) {
    if (extra > TK_MAX_RESPONSE || buf->len > TK_MAX_RESPONSE - extra) {
        return -1;
    }
    size_t needed = buf->len + extra;
    if (needed <= buf->cap) {
        return 0;
    }
    size_t cap = buf->cap == 0 ? 256 : buf->cap;
    while (cap < needed) {
        if (cap > TK_MAX_RESPONSE / 2) {
            cap = TK_MAX_RESPONSE;
            break;
        }
        cap *= 2;
    }
    uint8_t *next = realloc(buf->data, cap);
    if (next == NULL) {
        return -1;
    }
    buf->data = next;
    buf->cap = cap;
    return 0;
}

int tk_put_bytes(tk_buf *buf, const void *data, size_t length) {
    if (length == 0) {
        return 0;
    }
    if (tk_buf_reserve(buf, length) != 0) {
        return -1;
    }
    memcpy(buf->data + buf->len, data, length);
    buf->len += length;
    return 0;
}

int tk_put_u8(tk_buf *buf, uint8_t value) {
    return tk_put_bytes(buf, &value, 1);
}

int tk_put_u16(tk_buf *buf, uint16_t value) {
    uint8_t bytes[2] = {(uint8_t)(value >> 8), (uint8_t)value};
    return tk_put_bytes(buf, bytes, sizeof(bytes));
}

int tk_put_u32(tk_buf *buf, uint32_t value) {
    uint8_t bytes[4] = {
        (uint8_t)(value >> 24),
        (uint8_t)(value >> 16),
        (uint8_t)(value >> 8),
        (uint8_t)value,
    };
    return tk_put_bytes(buf, bytes, sizeof(bytes));
}

int tk_put_u64(tk_buf *buf, uint64_t value) {
    uint8_t bytes[8] = {
        (uint8_t)(value >> 56),
        (uint8_t)(value >> 48),
        (uint8_t)(value >> 40),
        (uint8_t)(value >> 32),
        (uint8_t)(value >> 24),
        (uint8_t)(value >> 16),
        (uint8_t)(value >> 8),
        (uint8_t)value,
    };
    return tk_put_bytes(buf, bytes, sizeof(bytes));
}

int tk_put_str(tk_buf *buf, const char *value) {
    size_t length = strlen(value);
    if (length > TK_MAX_STRING) {
        return -1;
    }
    if (tk_put_u16(buf, (uint16_t)length) != 0) {
        return -1;
    }
    return tk_put_bytes(buf, value, length);
}

int tk_put_blob(tk_buf *buf, const void *data, uint32_t length) {
    if (tk_put_u32(buf, length) != 0) {
        return -1;
    }
    return tk_put_bytes(buf, data, length);
}

int tk_get_u8(const uint8_t **cursor, size_t *remaining, uint8_t *value) {
    if (*remaining < 1) {
        return -1;
    }
    *value = **cursor;
    *cursor += 1;
    *remaining -= 1;
    return 0;
}

int tk_get_u16(const uint8_t **cursor, size_t *remaining, uint16_t *value) {
    if (*remaining < 2) {
        return -1;
    }
    const uint8_t *p = *cursor;
    *value = (uint16_t)(((uint16_t)p[0] << 8) | p[1]);
    *cursor += 2;
    *remaining -= 2;
    return 0;
}

int tk_get_u32(const uint8_t **cursor, size_t *remaining, uint32_t *value) {
    if (*remaining < 4) {
        return -1;
    }
    const uint8_t *p = *cursor;
    *value = ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
    *cursor += 4;
    *remaining -= 4;
    return 0;
}

int tk_get_u64(const uint8_t **cursor, size_t *remaining, uint64_t *value) {
    if (*remaining < 8) {
        return -1;
    }
    const uint8_t *p = *cursor;
    *value = ((uint64_t)p[0] << 56) | ((uint64_t)p[1] << 48) | ((uint64_t)p[2] << 40) |
             ((uint64_t)p[3] << 32) | ((uint64_t)p[4] << 24) | ((uint64_t)p[5] << 16) |
             ((uint64_t)p[6] << 8) | p[7];
    *cursor += 8;
    *remaining -= 8;
    return 0;
}

int tk_get_str(const uint8_t **cursor, size_t *remaining, char *out, size_t out_size) {
    uint16_t length = 0;
    if (tk_get_u16(cursor, remaining, &length) != 0) {
        return -1;
    }
    if (*remaining < length || (size_t)length + 1 > out_size) {
        return -1;
    }
    memcpy(out, *cursor, length);
    out[length] = '\0';
    *cursor += length;
    *remaining -= length;
    return 0;
}

int tk_get_blob(const uint8_t **cursor, size_t *remaining, const uint8_t **data, uint32_t *length) {
    if (tk_get_u32(cursor, remaining, length) != 0) {
        return -1;
    }
    if (*remaining < *length) {
        return -1;
    }
    *data = *cursor;
    *cursor += *length;
    *remaining -= *length;
    return 0;
}

static int tk_send(int fd, const void *data, size_t length) {
    const uint8_t *p = data;
    while (length > 0) {
        ssize_t written = send(fd, p, length, MSG_NOSIGNAL);
        if (written < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        p += written;
        length -= (size_t)written;
    }
    return 0;
}

static int64_t tk_now_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

/*
 * Waits until fd is readable: 1 ready, 0 deadline passed, -1 error. deadline_ms < 0 waits forever;
 * a deadline that already passed still polls once, so a zero timeout checks without blocking.
 */
static int tk_wait_readable(int fd, int64_t deadline_ms) {
    for (;;) {
        int timeout = -1;
        if (deadline_ms >= 0) {
            int64_t remaining = deadline_ms - tk_now_ms();
            if (remaining < 0) {
                remaining = 0;
            }
            timeout = remaining > 0x7fffffff ? 0x7fffffff : (int)remaining;
        }
        struct pollfd pfd = {.fd = fd, .events = POLLIN};
        int ready = poll(&pfd, 1, timeout);
        if (ready < 0 && errno == EINTR) {
            continue;
        }
        if (ready < 0) {
            return -1;
        }
        if (ready == 0) {
            return 0;
        }
        return (pfd.revents & (POLLIN | POLLHUP | POLLERR)) != 0 ? 1 : -1;
    }
}

/* Reads exactly length bytes before deadline_ms (< 0: no deadline); -1 on EOF, error or timeout. */
static int tk_recv(int fd, void *data, size_t length, int64_t deadline_ms) {
    uint8_t *p = data;
    while (length > 0) {
        if (tk_wait_readable(fd, deadline_ms) != 1) {
            return -1;
        }
        ssize_t count = recv(fd, p, length, 0);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (count == 0) {
            return -1;
        }
        p += count;
        length -= (size_t)count;
    }
    return 0;
}

int tk_send_frame(int fd, const void *data, size_t length) {
    if (length == 0 || length > TK_MAX_RESPONSE) {
        return -1;
    }
    uint8_t header[4] = {
        (uint8_t)(length >> 24),
        (uint8_t)(length >> 16),
        (uint8_t)(length >> 8),
        (uint8_t)length,
    };
    if (tk_send(fd, header, sizeof(header)) != 0) {
        return -1;
    }
    return tk_send(fd, data, length);
}

int tk_write_frame(int fd, const tk_buf *buf) {
    return tk_send_frame(fd, buf->data, buf->len);
}

/*
 * timeout_ms bounds the wait for the first byte (< 0: forever). Once a frame has started, the rest
 * must arrive within max(timeout_ms, TK_FRAME_COMPLETE_MS), so a peer that stalls mid-frame cannot
 * block the single-threaded caller.
 */
static int tk_read_frame_header(int fd, int timeout_ms, size_t max_length, tk_buf *buf) {
    int64_t start = tk_now_ms();
    int ready = tk_wait_readable(fd, timeout_ms < 0 ? -1 : start + timeout_ms);
    if (ready == 0) {
        return 0;
    }
    if (ready < 0) {
        return -1;
    }
    int64_t deadline = -1;
    if (timeout_ms >= 0) {
        deadline = start + (timeout_ms > TK_FRAME_COMPLETE_MS ? timeout_ms : TK_FRAME_COMPLETE_MS);
    }
    uint8_t header[4];
    if (tk_recv(fd, header, sizeof(header), deadline) != 0) {
        return -1;
    }
    uint32_t length = ((uint32_t)header[0] << 24) | ((uint32_t)header[1] << 16) |
                      ((uint32_t)header[2] << 8) | header[3];
    if (length == 0) {
        return -1;
    }
    if (length > max_length) {
        return -2;
    }
    tk_buf_clear(buf);
    if (tk_buf_reserve(buf, length) != 0) {
        return -1;
    }
    if (tk_recv(fd, buf->data, length, deadline) != 0) {
        return -1;
    }
    buf->len = length;
    return 1;
}

int tk_read_frame_limited(int fd, tk_buf *buf, int timeout_ms, size_t max_length) {
    size_t limit = max_length < TK_MAX_RESPONSE ? max_length : TK_MAX_RESPONSE;
    return tk_read_frame_header(fd, timeout_ms, limit, buf);
}

int tk_read_frame(int fd, tk_buf *buf, int timeout_ms) {
    return tk_read_frame_header(fd, timeout_ms, TK_MAX_FRAME, buf);
}

int tk_write_error(int fd, uint32_t id, uint16_t code, const char *message) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u8(&frame, TK_FRAME_ERROR) != 0 || tk_put_u32(&frame, id) != 0 ||
        tk_put_u16(&frame, code) != 0 || tk_put_str(&frame, message == NULL ? "" : message) != 0) {
        goto done;
    }
    result = tk_write_frame(fd, &frame);
done:
    tk_buf_free(&frame);
    return result;
}

int tk_write_response(int fd, uint32_t id, const void *body, size_t length) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u8(&frame, TK_FRAME_RESPONSE) != 0 || tk_put_u32(&frame, id) != 0 ||
        tk_put_bytes(&frame, body, length) != 0) {
        goto done;
    }
    result = tk_write_frame(fd, &frame);
done:
    tk_buf_free(&frame);
    return result;
}

int tk_write_event(int fd, uint8_t event, const tk_buf *payload) {
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u8(&frame, TK_FRAME_EVENT) != 0 || tk_put_u32(&frame, 0) != 0 ||
        tk_put_u8(&frame, event) != 0 ||
        tk_put_blob(&frame, payload->data, (uint32_t)payload->len) != 0) {
        goto done;
    }
    result = tk_write_frame(fd, &frame);
done:
    tk_buf_free(&frame);
    return result;
}

void tk_read_process_name(char *out, size_t out_size) {
    out[0] = '\0';
    if (out_size < 2) {
        return;
    }
    int fd = open("/proc/self/comm", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return;
    }
    ssize_t length = read(fd, out, out_size - 1);
    close(fd);
    if (length <= 0) {
        out[0] = '\0';
        return;
    }
    out[length] = '\0';
    while (length > 0 && (out[length - 1] == '\n' || out[length - 1] == '\0')) {
        out[--length] = '\0';
    }
}
