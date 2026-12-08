#ifndef TEKIT_PROTO_H
#define TEKIT_PROTO_H

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

/*
 * The tekrootd control protocol: a 4-byte big-endian length followed by the payload. The first
 * payload byte is the frame type. All integers are big-endian; str is a u16 length plus UTF-8;
 * blob is a u32 length plus bytes.
 *
 * tekrootd is only the fixed root anchor: the abstract control socket, the file helper it forks as
 * uid 2000, and the database helpers it forks as the two OEM MDM package UIDs. It runs no system
 * command and owns no Android permission logic; everything else is opaque helper forwarding.
 */

/* Must equal app.tekit.daemon.core.RootdProtocol.VERSION (rootd wire version 4). */
#define TK_PROTOCOL_VERSION 4

/* Inbound frames are capped at 1 MiB. A FILE read reply carries at most a 4 MiB file body, and
 * every outbound frame, envelope included, stays at or below 8 MiB. A helper reply is wrapped in a
 * response frame, so it must leave room for that envelope. */
#define TK_MAX_FRAME (1u << 20)
#define TK_MAX_FILE_BYTES (4u << 20)
#define TK_MAX_RESPONSE (8u << 20)
#define TK_MAX_HELPER_REPLY (TK_MAX_RESPONSE - 64u)
#define TK_MAX_STRING 65535u
#define TK_MAX_PATH 1024u
#define TK_MAX_SMALL_STRING 512u
#define TK_MAX_ERROR 4096u

enum {
    TK_FRAME_HELLO = 1,
    TK_FRAME_HELLO_ACK = 2,
    TK_FRAME_REQUEST = 3,
    TK_FRAME_RESPONSE = 4,
    TK_FRAME_ERROR = 5,
    TK_FRAME_EVENT = 6,
};

enum {
    TK_EVT_HELPER_EXIT = 1,
};

enum {
    TK_OP_PING = 0,
    TK_OP_OPEN_HELPER = 1,
    TK_OP_CLOSE_HELPER = 2,
    TK_OP_LIST_HELPERS = 3,
    TK_OP_FORWARD = 4,
    TK_OP_FILE = 5,
    TK_OP_SHUTDOWN = 6,
};

enum {
    TK_ROLE_FILED = 0,
    TK_ROLE_MDMSTORE = 1,
    TK_ROLE_MDMSERVICE = 2,
    TK_ROLE_COUNT = 3,
};

enum {
    TK_FILE_WRITE = 0,
    TK_FILE_READ = 1,
    TK_FILE_MKDIR = 2,
    TK_FILE_RENAME = 3,
    TK_FILE_REMOVE = 4,
    TK_FILE_CHMOD = 5,
    TK_FILE_STAT = 6,
    TK_FILE_EXCHANGE = 7,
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
int tk_put_bytes(tk_buf *buf, const void *data, size_t length);

int tk_get_u8(const uint8_t **cursor, size_t *remaining, uint8_t *value);
int tk_get_u16(const uint8_t **cursor, size_t *remaining, uint16_t *value);
int tk_get_u32(const uint8_t **cursor, size_t *remaining, uint32_t *value);
int tk_get_u64(const uint8_t **cursor, size_t *remaining, uint64_t *value);
int tk_get_str(const uint8_t **cursor, size_t *remaining, char *out, size_t out_size);
int tk_get_blob(const uint8_t **cursor, size_t *remaining, const uint8_t **data, uint32_t *length);

/* A frame that has started must be complete within this many milliseconds (see tk_read_frame). */
#define TK_FRAME_COMPLETE_MS 10000

/*
 * tekrootd answers every request within TK_OPEN_HELPER_TIMEOUT_MS + TK_HELPER_TIMEOUT_MS: starting a
 * helper waits at most the first, one FILE or FORWARD round trip with a helper at most the second.
 * RootdProtocol.REPLY_TIMEOUT_MS waits a little longer than their sum.
 */
#define TK_OPEN_HELPER_TIMEOUT_MS 5000

/* tekrootd exits once it has had no controller for this long (also counted from its start). It
 * covers the controller handover of a self-update (lock wait of up to 20 s plus 3 s of stability)
 * and the 45 s lock wait of a boot entrypoint. Mirrors RootdProtocol.NO_CONTROLLER_EXIT_MS. */
#define TK_NO_CONTROLLER_EXIT_MS 60000
#define TK_HELPER_TIMEOUT_MS 30000

/* Read one length-prefixed frame: 1 on a frame, 0 when no frame started within timeout_ms (< 0:
 * wait forever), -1 on EOF/error/a frame left incomplete, -2 when the declared length exceeds
 * max_length. After -1 or -2 the stream must be dropped. */
int tk_read_frame(int fd, tk_buf *buf, int timeout_ms);
int tk_read_frame_limited(int fd, tk_buf *buf, int timeout_ms, size_t max_length);

/* Write a frame; every write is one 4-byte length plus the buffer contents. */
int tk_write_frame(int fd, const tk_buf *buf);
int tk_send_frame(int fd, const void *data, size_t length);

int tk_write_error(int fd, uint32_t id, uint16_t code, const char *message);
int tk_write_response(int fd, uint32_t id, const void *body, size_t length);
int tk_write_event(int fd, uint8_t event, const tk_buf *payload);

/* Reads /proc/self/comm, e.g. "tekrootd". */
void tk_read_process_name(char *out, size_t out_size);

#endif
