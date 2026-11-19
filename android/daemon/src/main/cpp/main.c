#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>

int cmdsrv_main(const char *token);
int priv_main(const char *package_name, uid_t uid);

static void usage(void) {
    fprintf(stderr, "usage: tekit-cmdsrv --token <token>\n");
    fprintf(stderr, "       tekit-cmdsrv --priv <package> <uid>\n");
}

int main(int argc, char **argv) {
    if (argc == 3 && strcmp(argv[1], "--token") == 0 && argv[2][0] != '\0') {
        return cmdsrv_main(argv[2]);
    }
    if (argc == 4 && strcmp(argv[1], "--priv") == 0 && argv[2][0] != '\0') {
        char *end = NULL;
        errno = 0;
        unsigned long uid = strtoul(argv[3], &end, 10);
        if (errno != 0 || end == argv[3] || *end != '\0' || uid < 10000 || uid > 0x7fffffffUL) {
            fprintf(stderr, "invalid uid: %s\n", argv[3]);
            return 2;
        }
        return priv_main(argv[2], (uid_t)uid);
    }
    usage();
    return 2;
}
