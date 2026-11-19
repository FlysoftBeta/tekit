#ifndef TEKIT_PROTO_H
#define TEKIT_PROTO_H

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#define TK_MAX_FRAME (1u << 20)
#define TK_MAX_STRING 65535u

/* Frame types. A frame is a 4-byte big-endian length followed by this payload. */
enum {
    TK_FRAME_HELLO = 1,
    TK_FRAME_HELLO_ACK = 2,
    TK_FRAME_REQUEST = 3,
    TK_FRAME_RESPONSE = 4,
    TK_FRAME_ERROR = 5,
    TK_FRAME_EVENT = 6,
    TK_FRAME_PRIV_HELLO = 7,
    TK_FRAME_PRIV_REQUEST = 8,
    TK_FRAME_PRIV_RESPONSE = 9,
};

enum {
    TK_EVT_PRIV_EXIT = 1,
};

/* Error codes are shared with the Kotlin protocol.ErrorCode enum by name; keep the order. */
enum {
    TK_OK = 0,
    TK_ERR_UNAVAILABLE = 1,
    TK_ERR_BAD_REQUEST = 2,
    TK_ERR_UNKNOWN_METHOD = 3,
    TK_ERR_NOT_FOUND = 4,
    TK_ERR_PERMISSION_DENIED = 5,
    TK_ERR_PROTOCOL = 6,
    TK_ERR_TIMEOUT = 7,
    TK_ERR_DISCONNECTED = 8,
    TK_ERR_IO = 9,
    TK_ERR_INTERNAL = 10,
};

typedef struct {
    uint8_t *data;
    size_t len;
    size_t cap;
} tk_buf;

void tk_buf_init(tk_buf *buf);
void tk_buf_free(tk_buf *buf);
void tk_buf_clear(tk_buf *buf);

int tk_put_u8(tk_buf *buf, uint8_t value);
int tk_put_u16(tk_buf *buf, uint16_t value);
int tk_put_u32(tk_buf *buf, uint32_t value);
int tk_put_u64(tk_buf *buf, uint64_t value);
int tk_put_str(tk_buf *buf, const char *value);
int tk_put_blob(tk_buf *buf, const void *data, uint32_t length);

int tk_get_u8(const uint8_t **cursor, size_t *remaining, uint8_t *value);
int tk_get_u16(const uint8_t **cursor, size_t *remaining, uint16_t *value);
int tk_get_u32(const uint8_t **cursor, size_t *remaining, uint32_t *value);
int tk_get_u64(const uint8_t **cursor, size_t *remaining, uint64_t *value);
int tk_get_str(const uint8_t **cursor, size_t *remaining, char *out, size_t out_size);
int tk_get_blob(const uint8_t **cursor, size_t *remaining, const uint8_t **data, uint32_t *length);

/* Read one frame. Returns 1 on a frame, 0 on timeout, -1 on EOF/error. */
int tk_read_frame(int fd, tk_buf *buf, int timeout_ms);
int tk_write_frame(int fd, const tk_buf *buf);
int tk_write_error(int fd, uint32_t id, uint16_t code, const char *message);
int tk_write_event(int fd, uint8_t event, const tk_buf *payload);

/* Reads /proc/self/attr/current without libselinux. */
void tk_read_context(char *out, size_t out_size);
int tk_frame_start(tk_buf *buf, uint8_t type, uint32_t id);
int tk_send(int fd, const void *data, size_t length);
int tk_recv(int fd, void *data, size_t length);

#endif
