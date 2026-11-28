#define _GNU_SOURCE 1

#include "log.h"

#include <errno.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define TK_LOG_TAG "tekrootd"
#define TK_LOG_MESSAGE_MAX 512
#define TK_LOGD_SOCKET "/dev/socket/logdw"
#define TK_LOG_PRIORITY_INFO 4

/*
 * logd's datagram payload is the legacy android_log_header_t followed by the priority byte, the
 * NUL-terminated tag and the NUL-terminated message. This is the format logd still accepts from
 * static binaries; liblog's logger_entry_v4 is only an internal wrapper around it.
 */
struct tk_log_header {
    uint8_t id;
    uint16_t tid;
    uint32_t sec;
    uint32_t nsec;
} __attribute__((packed));

_Static_assert(sizeof(struct tk_log_header) == 11, "android_log_header_t must be 11 bytes");

static int g_log_fd = -1;

static int logd_connect(void) {
    if (g_log_fd >= 0) {
        return g_log_fd;
    }
    int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) {
        return -1;
    }
    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    memcpy(address.sun_path, TK_LOGD_SOCKET, sizeof(TK_LOGD_SOCKET));
    if (connect(fd, (struct sockaddr *)&address, sizeof(address)) != 0) {
        close(fd);
        return -1;
    }
    g_log_fd = fd;
    return fd;
}

static void logd_write(const char *message) {
    int fd = logd_connect();
    if (fd < 0) {
        return;
    }
    uint8_t packet[sizeof(struct tk_log_header) + 1 + sizeof(TK_LOG_TAG) + TK_LOG_MESSAGE_MAX];
    size_t tag_length = strlen(TK_LOG_TAG);
    size_t message_length = strnlen(message, TK_LOG_MESSAGE_MAX - 1);
    struct timespec now;
    if (clock_gettime(CLOCK_REALTIME, &now) != 0) {
        now.tv_sec = 0;
        now.tv_nsec = 0;
    }
    struct tk_log_header header;
    header.id = 0; /* LOG_ID_MAIN */
    header.tid = (uint16_t)syscall(SYS_gettid);
    header.sec = (uint32_t)now.tv_sec;
    header.nsec = (uint32_t)now.tv_nsec;
    size_t offset = 0;
    memcpy(packet + offset, &header, sizeof(header));
    offset += sizeof(header);
    packet[offset++] = TK_LOG_PRIORITY_INFO;
    memcpy(packet + offset, TK_LOG_TAG, tag_length + 1);
    offset += tag_length + 1;
    memcpy(packet + offset, message, message_length);
    offset += message_length;
    packet[offset++] = '\0';
    ssize_t sent = send(fd, packet, offset, MSG_NOSIGNAL);
    if (sent < 0) {
        close(fd);
        g_log_fd = -1;
    }
}

void tk_log(const char *format, ...) {
    char buffer[TK_LOG_MESSAGE_MAX];
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(buffer, sizeof(buffer), format, arguments);
    va_end(arguments);
    fprintf(stderr, "%s: %s\n", TK_LOG_TAG, buffer);
    fflush(stderr);
    logd_write(buffer);
}
