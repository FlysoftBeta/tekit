#ifndef TEKIT_OPS_H
#define TEKIT_OPS_H

/* cmdsrvpriv operations carried inside an opaque blob between cmdsrv and cmdsrvpriv. */
enum {
    PRIV_PING = 0,
    PRIV_WHOAMI = 1,
    PRIV_WRITE_FILE = 2,
    PRIV_READ_FILE = 3,
    PRIV_MDM_UPSERT = 4,
    PRIV_MDM_REMOVE = 5,
    PRIV_MDM_PACKAGES = 6,
    PRIV_SHUTDOWN = 7,
    PRIV_MDM_MTIME = 8,
    PRIV_MDM_REMOTE = 9,
    PRIV_MDM_HIDE_APP = 10,
};

#endif
