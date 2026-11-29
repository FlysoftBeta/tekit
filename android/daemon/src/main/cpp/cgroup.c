#define _GNU_SOURCE 1

#include "cgroup.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include "log.h"

#define TK_CG_PATH_MAX 512
#define TK_CG_LINE_MAX 1024
#define TK_CG_MOUNT_FIELDS 32

typedef struct {
    const char *root;
    const char *point;
    const char *type;
    char *options;
} tk_cg_mount;

/* Reads a whole procfs file into a NUL-terminated heap buffer; procfs reports no size up front. */
static char *read_text(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        tk_log("cgroup: cannot open %s: %s", path, strerror(errno));
        return NULL;
    }
    size_t capacity = 4096;
    size_t length = 0;
    char *text = malloc(capacity);
    if (text == NULL) {
        tk_log("cgroup: out of memory reading %s", path);
    }
    while (text != NULL) {
        if (length + 1 >= capacity) {
            capacity *= 2;
            char *grown = realloc(text, capacity);
            if (grown == NULL) {
                tk_log("cgroup: out of memory reading %s", path);
                free(text);
                text = NULL;
                break;
            }
            text = grown;
        }
        ssize_t count = read(fd, text + length, capacity - length - 1);
        if (count < 0 && errno == EINTR) {
            continue;
        }
        if (count < 0) {
            tk_log("cgroup: cannot read %s: %s", path, strerror(errno));
            free(text);
            text = NULL;
            break;
        }
        if (count == 0) {
            text[length] = '\0';
            break;
        }
        length += (size_t)count;
    }
    close(fd);
    return text;
}

static int has_option(const char *options, const char *wanted, size_t wanted_length) {
    const char *cursor = options;
    while (*cursor != '\0') {
        const char *end = strchr(cursor, ',');
        size_t length = end == NULL ? strlen(cursor) : (size_t)(end - cursor);
        if (length == wanted_length && memcmp(cursor, wanted, length) == 0) {
            return 1;
        }
        if (end == NULL) {
            break;
        }
        cursor = end + 1;
    }
    return 0;
}

static int mount_serves(const tk_cg_mount *mount, const char *controllers) {
    if (*controllers == '\0') {
        return strcmp(mount->type, "cgroup2") == 0;
    }
    if (strcmp(mount->type, "cgroup") != 0) {
        return 0;
    }
    const char *cursor = controllers;
    while (*cursor != '\0') {
        const char *end = strchr(cursor, ',');
        size_t length = end == NULL ? strlen(cursor) : (size_t)(end - cursor);
        if (!has_option(mount->options, cursor, length)) {
            return 0;
        }
        if (end == NULL) {
            break;
        }
        cursor = end + 1;
    }
    return 1;
}

/* Splits one mountinfo line in place; returns 0 when it is not a well-formed entry. */
static int parse_mount(char *line, tk_cg_mount *mount) {
    char *fields[TK_CG_MOUNT_FIELDS];
    int count = 0;
    char *save = NULL;
    for (char *field = strtok_r(line, " ", &save); field != NULL && count < TK_CG_MOUNT_FIELDS;
         field = strtok_r(NULL, " ", &save)) {
        fields[count++] = field;
    }
    int separator = -1;
    for (int i = 6; i < count; i++) {
        if (strcmp(fields[i], "-") == 0) {
            separator = i;
            break;
        }
    }
    if (separator < 0 || count < separator + 4) {
        return 0;
    }
    mount->root = fields[3];
    mount->point = fields[4];
    mount->type = fields[separator + 1];
    mount->options = fields[separator + 3];
    return 1;
}

static int is_pid_group(const char *path) {
    const char *leaf = strrchr(path, '/');
    leaf = leaf == NULL ? path : leaf + 1;
    if (strncmp(leaf, "pid_", 4) != 0 || leaf[4] == '\0') {
        return 0;
    }
    for (const char *digit = leaf + 4; *digit != '\0'; digit++) {
        if (*digit < '0' || *digit > '9') {
            return 0;
        }
    }
    return 1;
}

/*
 * Builds the current and target group paths of `path` below `mount`. Returns 1 on success, 0 when
 * the mount does not contain the path, -1 when a path does not fit.
 */
static int mount_paths(const tk_cg_mount *mount, const char *path, const char *name, char *source,
                       char *target) {
    const char *relative = path;
    if (strcmp(mount->root, "/") != 0) {
        size_t root_length = strlen(mount->root);
        if (strncmp(path, mount->root, root_length) != 0 || path[root_length] != '/') {
            return 0;
        }
        relative = path + root_length;
    }
    int point_length = (int)strlen(mount->point);
    while (point_length > 0 && mount->point[point_length - 1] == '/') {
        point_length--;
    }
    int parent_length = (int)(strrchr(relative, '/') - relative);
    int source_length =
        snprintf(source, TK_CG_PATH_MAX, "%.*s%s", point_length, mount->point, relative);
    int target_length = snprintf(target, TK_CG_PATH_MAX, "%.*s%.*s/%s", point_length,
                                 mount->point, parent_length, relative, name);
    if (source_length < 0 || source_length >= TK_CG_PATH_MAX || target_length < 0 ||
        target_length >= TK_CG_PATH_MAX) {
        return -1;
    }
    return 1;
}

/*
 * Finds the first mount that serves `controllers` and contains `path`, and builds the paths.
 * Returns 1 on success, 0 when no mount serves the hierarchy, -1 when a path does not fit.
 */
static int resolve(const char *mountinfo, const char *controllers, const char *path,
                   const char *name, char *source, char *target) {
    const char *cursor = mountinfo;
    while (*cursor != '\0') {
        const char *end = strchr(cursor, '\n');
        size_t length = end == NULL ? strlen(cursor) : (size_t)(end - cursor);
        char line[TK_CG_LINE_MAX];
        tk_cg_mount mount;
        if (length < sizeof(line)) {
            memcpy(line, cursor, length);
            line[length] = '\0';
            if (parse_mount(line, &mount) && mount_serves(&mount, controllers)) {
                int built = mount_paths(&mount, path, name, source, target);
                if (built != 0) {
                    return built;
                }
            }
        }
        if (end == NULL) {
            break;
        }
        cursor = end + 1;
    }
    return 0;
}

static int move_self(const char *target) {
    if (mkdir(target, 0755) < 0 && errno != EEXIST) {
        return -1;
    }
    char procs[TK_CG_PATH_MAX + 16];
    snprintf(procs, sizeof(procs), "%s/cgroup.procs", target);
    int fd = open(procs, O_WRONLY | O_CLOEXEC);
    if (fd < 0) {
        return -1;
    }
    char pid[24];
    int length = snprintf(pid, sizeof(pid), "%d", (int)getpid());
    ssize_t written;
    do {
        written = write(fd, pid, (size_t)length);
    } while (written < 0 && errno == EINTR);
    int saved = errno;
    close(fd);
    if (written != length) {
        errno = written < 0 ? saved : EIO;
        return -1;
    }
    return 0;
}

void tk_cgroup_detach(const char *name) {
    char *cgroups = read_text("/proc/self/cgroup");
    char *mountinfo = read_text("/proc/self/mountinfo");
    if (cgroups == NULL || mountinfo == NULL) {
        free(cgroups);
        free(mountinfo);
        return;
    }
    char *save = NULL;
    for (char *line = strtok_r(cgroups, "\n", &save); line != NULL;
         line = strtok_r(NULL, "\n", &save)) {
        char *first = strchr(line, ':');
        char *second = first == NULL ? NULL : strchr(first + 1, ':');
        if (second == NULL) {
            continue;
        }
        *second = '\0';
        const char *controllers = first + 1;
        const char *path = second + 1;
        if (!is_pid_group(path)) {
            continue;
        }
        char source[TK_CG_PATH_MAX];
        char target[TK_CG_PATH_MAX];
        int resolved = resolve(mountinfo, controllers, path, name, source, target);
        if (resolved == 0) {
            continue;
        }
        if (resolved < 0) {
            tk_log("cgroup: path of %s does not fit; staying in that group", path);
            continue;
        }
        if (move_self(target) < 0) {
            tk_log("cgroup: cannot leave %s for %s: %s; the daemon dies with that group", source,
                   target, strerror(errno));
        } else {
            tk_log("cgroup: left %s for %s", source, target);
        }
    }
    free(cgroups);
    free(mountinfo);
}
