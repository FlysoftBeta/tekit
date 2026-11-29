#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>

#include "helper.h"
#include "log.h"
#include "proto.h"

int rootd_main(const char *token);

static void usage(void) {
    fprintf(stderr, "usage: tekrootd --token <hex>\n");
    fprintf(stderr, "       tekrootd --priv <role 1|2|3> <uid>\n");
}

static int is_hex_string(const char *value) {
    size_t length = strlen(value);
    if (length == 0 || length >= TK_MAX_SMALL_STRING) {
        return 0;
    }
    for (size_t i = 0; i < length; i++) {
        char character = value[i];
        int is_digit = character >= '0' && character <= '9';
        int is_lower = character >= 'a' && character <= 'f';
        int is_upper = character >= 'A' && character <= 'F';
        if (!is_digit && !is_lower && !is_upper) {
            return 0;
        }
    }
    return 1;
}

static int parse_role(const char *value, uint8_t *role) {
    if (strcmp(value, "1") == 0) {
        *role = TK_ROLE_MDMSTORE;
        return 0;
    }
    if (strcmp(value, "2") == 0) {
        *role = TK_ROLE_MDMSERVICE;
        return 0;
    }
    if (strcmp(value, "3") == 0) {
        *role = TK_ROLE_LAUNCHER;
        return 0;
    }
    return -1;
}

static int parse_uid(const char *value, uid_t *uid) {
    if (value[0] == '\0') {
        return -1;
    }
    char *end = NULL;
    errno = 0;
    unsigned long parsed = strtoul(value, &end, 10);
    if (errno != 0 || end == value || *end != '\0' || parsed < 10000UL || parsed > 0x7fffffffUL) {
        return -1;
    }
    *uid = (uid_t)parsed;
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 3 && strcmp(argv[1], "--token") == 0) {
        if (!is_hex_string(argv[2])) {
            tk_log("--token must be a non-empty hex string");
            usage();
            return 2;
        }
        return rootd_main(argv[2]);
    }
    if (argc == 4 && strcmp(argv[1], "--priv") == 0) {
        uint8_t role = 0;
        uid_t uid = 0;
        if (parse_role(argv[2], &role) != 0) {
            tk_log("--priv role must be 1, 2 or 3");
            usage();
            return 2;
        }
        if (parse_uid(argv[3], &uid) != 0) {
            tk_log("--priv uid must be a decimal application uid");
            usage();
            return 2;
        }
        return helper_main(role, uid);
    }
    tk_log("invalid arguments");
    usage();
    return 2;
}
