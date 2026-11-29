#ifndef TEKIT_HELPER_H
#define TEKIT_HELPER_H

#include <stdint.h>
#include <sys/types.h>

/*
 * Native database helper entrypoint. tekrootd forks itself, drops to the OEM package UID, then execs
 * this binary with `--priv <role> <uid>`. The helper serves the binary frame protocol on stdin/stdout
 * (the other end of the socketpair rootd forwards opaque FORWARD frames over) and writes one OEM
 * SQLite database directly.
 *
 * role is 1 (mdmstore), 2 (mdmservice) or 3 (launcher); uid is the package UID the process already
 * runs as.
 */
int helper_main(uint8_t role, uid_t uid);

#endif
