#include <stdio.h>
#include <string.h>

#include "proto.h"

int rootd_main(const char *token, const char *apk);

static void usage(void) {
    fprintf(stderr, "usage: tekrootd --token <hex> --apk <absolute-path>\n");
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

static int is_absolute_path(const char *value) {
    size_t length = strlen(value);
    if (length < 2 || length >= TK_MAX_PATH || value[0] != '/') {
        return 0;
    }
    for (size_t i = 0; i < length; i++) {
        unsigned char byte = (unsigned char)value[i];
        if (byte < 0x20 || byte == 0x7f) {
            return 0;
        }
    }
    return 1;
}

int main(int argc, char **argv) {
    if (argc != 5 || strcmp(argv[1], "--token") != 0 || strcmp(argv[3], "--apk") != 0) {
        usage();
        return 2;
    }
    if (!is_hex_string(argv[2])) {
        fprintf(stderr, "tekrootd: --token must be a non-empty hex string\n");
        return 2;
    }
    if (!is_absolute_path(argv[4])) {
        fprintf(stderr, "tekrootd: --apk must be an absolute path\n");
        return 2;
    }
    return rootd_main(argv[2], argv[4]);
}
