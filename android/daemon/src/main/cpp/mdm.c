#include "mdm.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "proto.h"
#include "third_party/sqlite3.h"

#define STORE_PACKAGE "com.iflytek.mdmstore"
#define SERVICE_PACKAGE "com.iflytek.mdmservice"
#define STORE_DB "/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db"
#define SERVICE_DB "/data/user/0/com.iflytek.mdmservice/databases/mdm_db"

typedef struct {
    const char *package_name;
    const char *path;
    int has_inner_url;
    int rating_is_real;
} db_target;

static const db_target targets[] = {
    {STORE_PACKAGE, STORE_DB, 1, 0},
    {SERVICE_PACKAGE, SERVICE_DB, 0, 1},
};

static void set_error(char *err, size_t err_size, const char *message) {
    if (err != NULL && err_size > 0) {
        snprintf(err, err_size, "%s", message == NULL ? "" : message);
    }
}

static void set_sqlite_error(char *err, size_t err_size, sqlite3 *db, const char *what) {
    set_error(err, err_size, what);
    if (err == NULL || err_size == 0) {
        return;
    }
    size_t used = strlen(err);
    if (used + 3 < err_size) {
        snprintf(err + used, err_size - used, ": %s", sqlite3_errmsg(db));
    }
}

static const db_target *find_target(const char *own_package) {
    for (size_t i = 0; i < sizeof(targets) / sizeof(targets[0]); i++) {
        if (strcmp(targets[i].package_name, own_package) == 0) {
            return &targets[i];
        }
    }
    return NULL;
}

static int configure_database(sqlite3 *db, const db_target *target, char *err, size_t err_size) {
    char wal_path[512];
    snprintf(wal_path, sizeof(wal_path), "%s-wal", target->path);
    int has_wal = access(wal_path, F_OK) == 0;
    char *message = NULL;
    int rc = sqlite3_exec(db, "PRAGMA locking_mode=EXCLUSIVE;", NULL, NULL, &message);
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not set locking_mode");
        sqlite3_free(message);
        return TK_ERR_IO;
    }
    if (!has_wal) {
        rc = sqlite3_exec(db, "PRAGMA journal_mode=MEMORY;", NULL, NULL, &message);
        if (rc != SQLITE_OK) {
            set_sqlite_error(err, err_size, db, "could not set journal_mode");
            sqlite3_free(message);
            return TK_ERR_IO;
        }
    }
    sqlite3_busy_timeout(db, 5000);
    return TK_OK;
}

static int open_database(const db_target *target, sqlite3 **out, char *err, size_t err_size) {
    if (access(target->path, R_OK | W_OK) != 0) {
        if (errno == ENOENT) {
            set_error(err, err_size, "MDM database does not exist");
            return TK_ERR_NOT_FOUND;
        }
        if (errno == EACCES || errno == EPERM) {
            set_error(err, err_size, "MDM database is not accessible");
            return TK_ERR_PERMISSION_DENIED;
        }
        set_error(err, err_size, "could not stat the MDM database");
        return TK_ERR_IO;
    }
    sqlite3 *db = NULL;
    int rc = sqlite3_open_v2(target->path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_NOMUTEX, NULL);
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not open the MDM database");
        if (db != NULL) {
            sqlite3_close(db);
        }
        return TK_ERR_IO;
    }
    rc = configure_database(db, target, err, err_size);
    if (rc != TK_OK) {
        sqlite3_close(db);
        return rc;
    }
    *out = db;
    return TK_OK;
}

int mdm_upsert(const char *own_package, const mdm_app *app, uint64_t *row_id, char *err, size_t err_size) {
    const db_target *target = find_target(own_package);
    if (target == NULL) {
        set_error(err, err_size, "unknown MDM package");
        return TK_ERR_NOT_FOUND;
    }
    sqlite3 *db = NULL;
    int result = open_database(target, &db, err, err_size);
    if (result != TK_OK) {
        return result;
    }

    char *message = NULL;
    if (sqlite3_exec(db, "BEGIN EXCLUSIVE;", NULL, NULL, &message) != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not begin a transaction");
        sqlite3_free(message);
        sqlite3_close(db);
        return TK_ERR_IO;
    }

    sqlite3_stmt *statement = NULL;
    int rc = sqlite3_prepare_v2(db, "DELETE FROM APP_INFO WHERE PACKAGE_NAME=?;", -1, &statement, NULL);
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the delete");
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_bind_text(statement, 1, app->package_name, -1, SQLITE_TRANSIENT);
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    statement = NULL;
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not delete the previous row");
        result = TK_ERR_IO;
        goto rollback;
    }

    const char *columns =
        "APP_ID, NAME, PACKAGE_NAME, DOWNLOAD_URL, TYPE, SOURCE, APP_SIGNATURE, MD5, SIZE, "
        "VERSION_CODE, VERSION_NAME, RATING, CATEGORY, APP_TYPE, FORCE_INSTALL, "
        "FORCE_INSTALL_RANK, FIREWALL, STATUS, IS_DYNAMIC_AUTHORIZE, IS_RECOMMEND, "
        "AUTH_SCOPE, COMMENT_COUNT, DOWNLOAD_COUNT, SHOW_HIDING";
    const char *values =
        "?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, ?";
    char sql[1024];
    if (target->has_inner_url) {
        snprintf(sql, sizeof(sql), "INSERT INTO APP_INFO (%s, INNER_URL) VALUES (%s, NULL);", columns, values);
    } else {
        snprintf(sql, sizeof(sql), "INSERT INTO APP_INFO (%s) VALUES (%s);", columns, values);
    }
    rc = sqlite3_prepare_v2(db, sql, -1, &statement, NULL);
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the insert");
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_bind_int(statement, 1, (int)app->app_id);
    sqlite3_bind_text(statement, 2, app->name, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 3, app->package_name, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 4, app->download_url, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 5, app->signature, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 6, app->md5, -1, SQLITE_TRANSIENT);
    sqlite3_bind_int64(statement, 7, (sqlite3_int64)app->size);
    sqlite3_bind_int(statement, 8, (int)app->version_code);
    sqlite3_bind_text(statement, 9, app->version_name, -1, SQLITE_TRANSIENT);
    sqlite3_bind_int(statement, 11, strcmp(app->package_name, "app.tekit") == 0 ? 1 : 0);
    if (target->rating_is_real) {
        sqlite3_bind_double(statement, 10, (double)app->rating);
    } else {
        sqlite3_bind_int(statement, 10, (int)app->rating);
    }
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    statement = NULL;
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not insert the row");
        result = TK_ERR_IO;
        goto rollback;
    }
    if (row_id != NULL) {
        *row_id = (uint64_t)sqlite3_last_insert_rowid(db);
    }
    if (sqlite3_exec(db, "COMMIT;", NULL, NULL, &message) != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not commit");
        sqlite3_free(message);
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_close(db);
    return TK_OK;

rollback:
    if (statement != NULL) {
        sqlite3_finalize(statement);
    }
    sqlite3_exec(db, "ROLLBACK;", NULL, NULL, NULL);
    sqlite3_close(db);
    return result;
}

int mdm_remote_insert(const char *own_package, const mdm_remote_app *app, uint64_t *row_id, char *err, size_t err_size) {
    const db_target *target = find_target(own_package);
    if (target == NULL) {
        set_error(err, err_size, "unknown MDM package");
        return TK_ERR_NOT_FOUND;
    }
    if (strcmp(own_package, SERVICE_PACKAGE) != 0) {
        set_error(err, err_size, "REMOTE_APP_INFO is owned by mdmservice");
        return TK_ERR_BAD_REQUEST;
    }
    sqlite3 *db = NULL;
    int result = open_database(target, &db, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    char *message = NULL;
    if (sqlite3_exec(db, "BEGIN EXCLUSIVE;", NULL, NULL, &message) != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not begin a transaction");
        sqlite3_free(message);
        sqlite3_close(db);
        return TK_ERR_IO;
    }
    sqlite3_stmt *statement = NULL;
    int rc = sqlite3_prepare_v2(
        db,
        "DELETE FROM REMOTE_APP_INFO WHERE PACKAGE_NAME=?;",
        -1,
        &statement,
        NULL
    );
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the remote delete");
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_bind_text(statement, 1, app->package_name, -1, SQLITE_TRANSIENT);
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    statement = NULL;
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not delete the previous remote row");
        result = TK_ERR_IO;
        goto rollback;
    }
    rc = sqlite3_prepare_v2(
        db,
        "INSERT INTO REMOTE_APP_INFO (APP_ID, APP_NAME, PACKAGE_NAME, ICON_URL, DOWNLOAD_URL, "
        "SIZE, VERSION_CODE, VERSION_NAME, RATING, APP_TYPE, FORCE_INSTALL, FORCE_INSTALL_RANK, TYPE) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);",
        -1,
        &statement,
        NULL
    );
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the remote insert");
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_bind_int(statement, 1, (int)app->app_id);
    sqlite3_bind_text(statement, 2, app->name, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 3, app->package_name, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 4, app->icon_url, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(statement, 5, app->download_url, -1, SQLITE_TRANSIENT);
    sqlite3_bind_int64(statement, 6, (sqlite3_int64)app->size);
    sqlite3_bind_int(statement, 7, (int)app->version_code);
    sqlite3_bind_text(statement, 8, app->version_name, -1, SQLITE_TRANSIENT);
    sqlite3_bind_int(statement, 9, (int)app->rating);
    sqlite3_bind_int(statement, 10, (int)app->app_type);
    sqlite3_bind_int(statement, 11, (int)app->force_install);
    sqlite3_bind_int(statement, 12, (int)app->force_install_rank);
    sqlite3_bind_int(statement, 13, (int)app->type);
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    statement = NULL;
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not insert the remote row");
        result = TK_ERR_IO;
        goto rollback;
    }
    if (row_id != NULL) {
        *row_id = (uint64_t)sqlite3_last_insert_rowid(db);
    }
    if (sqlite3_exec(db, "COMMIT;", NULL, NULL, &message) != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not commit");
        sqlite3_free(message);
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_close(db);
    return TK_OK;

rollback:
    if (statement != NULL) {
        sqlite3_finalize(statement);
    }
    sqlite3_exec(db, "ROLLBACK;", NULL, NULL, NULL);
    sqlite3_close(db);
    return result;
}

int mdm_hide_app(const char *own_package, const char *package_name, char *err, size_t err_size) {
    const db_target *target = find_target(own_package);
    if (target == NULL) {
        set_error(err, err_size, "unknown MDM package");
        return TK_ERR_NOT_FOUND;
    }
    if (strcmp(own_package, STORE_PACKAGE) != 0) {
        set_error(err, err_size, "HIDE_APP_DB is owned by mdmstore");
        return TK_ERR_BAD_REQUEST;
    }
    sqlite3 *db = NULL;
    int result = open_database(target, &db, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    char *message = NULL;
    if (sqlite3_exec(db, "BEGIN EXCLUSIVE;", NULL, NULL, &message) != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not begin a transaction");
        sqlite3_free(message);
        sqlite3_close(db);
        return TK_ERR_IO;
    }
    sqlite3_stmt *statement = NULL;
    int rc = sqlite3_prepare_v2(
        db,
        "DELETE FROM HIDE_APP_DB WHERE PACKAGE_NAME=? AND LEVEL=1;",
        -1,
        &statement,
        NULL
    );
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the hide delete");
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_bind_text(statement, 1, package_name, -1, SQLITE_TRANSIENT);
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    statement = NULL;
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not delete the previous hide rule");
        result = TK_ERR_IO;
        goto rollback;
    }
    rc = sqlite3_prepare_v2(
        db,
        "INSERT INTO HIDE_APP_DB (LEVEL, PACKAGE_NAME, HIDING_FLAG) VALUES (1, ?, 1);",
        -1,
        &statement,
        NULL
    );
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the hide insert");
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_bind_text(statement, 1, package_name, -1, SQLITE_TRANSIENT);
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    statement = NULL;
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not insert the hide rule");
        result = TK_ERR_IO;
        goto rollback;
    }
    if (sqlite3_exec(db, "COMMIT;", NULL, NULL, &message) != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not commit");
        sqlite3_free(message);
        result = TK_ERR_IO;
        goto rollback;
    }
    sqlite3_close(db);
    return TK_OK;

rollback:
    if (statement != NULL) {
        sqlite3_finalize(statement);
    }
    sqlite3_exec(db, "ROLLBACK;", NULL, NULL, NULL);
    sqlite3_close(db);
    return result;
}

int mdm_remove(const char *own_package, const char *package_name, uint32_t *deleted, char *err, size_t err_size) {
    const db_target *target = find_target(own_package);
    if (target == NULL) {
        set_error(err, err_size, "unknown MDM package");
        return TK_ERR_NOT_FOUND;
    }
    sqlite3 *db = NULL;
    int result = open_database(target, &db, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    sqlite3_stmt *statement = NULL;
    int rc = sqlite3_prepare_v2(db, "DELETE FROM APP_INFO WHERE PACKAGE_NAME=?;", -1, &statement, NULL);
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the delete");
        sqlite3_close(db);
        return TK_ERR_IO;
    }
    sqlite3_bind_text(statement, 1, package_name, -1, SQLITE_TRANSIENT);
    rc = sqlite3_step(statement);
    sqlite3_finalize(statement);
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not delete the row");
        sqlite3_close(db);
        return TK_ERR_IO;
    }
    if (deleted != NULL) {
        *deleted = (uint32_t)sqlite3_changes(db);
    }
    sqlite3_close(db);
    return TK_OK;
}

int mdm_packages(const char *own_package, char **packages, size_t *length, char *err, size_t err_size) {
    const db_target *target = find_target(own_package);
    if (target == NULL) {
        set_error(err, err_size, "unknown MDM package");
        return TK_ERR_NOT_FOUND;
    }
    sqlite3 *db = NULL;
    int result = open_database(target, &db, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    sqlite3_stmt *statement = NULL;
    int rc = sqlite3_prepare_v2(
        db,
        "SELECT DISTINCT PACKAGE_NAME FROM APP_INFO "
        "WHERE PACKAGE_NAME IS NOT NULL ORDER BY PACKAGE_NAME;",
        -1,
        &statement,
        NULL
    );
    if (rc != SQLITE_OK) {
        set_sqlite_error(err, err_size, db, "could not prepare the package query");
        sqlite3_close(db);
        return TK_ERR_IO;
    }
    char *buffer = NULL;
    size_t used = 0;
    size_t capacity = 0;
    while ((rc = sqlite3_step(statement)) == SQLITE_ROW) {
        const unsigned char *value = sqlite3_column_text(statement, 0);
        if (value == NULL) {
            continue;
        }
        size_t item = strlen((const char *)value);
        size_t needed = used + item + (used == 0 ? 0 : 1) + 1;
        if (needed > TK_MAX_STRING) {
            set_error(err, err_size, "package list is too large");
            result = TK_ERR_IO;
            goto done;
        }
        if (needed > capacity) {
            size_t next = capacity == 0 ? 256 : capacity * 2;
            while (next < needed) {
                next *= 2;
            }
            char *grown = realloc(buffer, next);
            if (grown == NULL) {
                set_error(err, err_size, "out of memory");
                result = TK_ERR_INTERNAL;
                goto done;
            }
            buffer = grown;
            capacity = next;
        }
        if (used != 0) {
            buffer[used++] = '\n';
        }
        memcpy(buffer + used, value, item);
        used += item;
        buffer[used] = '\0';
    }
    if (rc != SQLITE_DONE) {
        set_sqlite_error(err, err_size, db, "could not read the package list");
        result = TK_ERR_IO;
        goto done;
    }
    if (buffer == NULL) {
        buffer = calloc(1, 1);
        if (buffer == NULL) {
            set_error(err, err_size, "out of memory");
            result = TK_ERR_INTERNAL;
            goto done;
        }
    }
    *packages = buffer;
    *length = used;
    buffer = NULL;
    result = TK_OK;

done:
    free(buffer);
    sqlite3_finalize(statement);
    sqlite3_close(db);
    return result;
}

static uint64_t stat_mtime_ms(const struct stat *status) {
    return (uint64_t)status->st_mtim.tv_sec * 1000u + (uint64_t)status->st_mtim.tv_nsec / 1000000u;
}

int mdm_mtime(const char *own_package, uint64_t *mtime_ms, uint64_t *size, char *err, size_t err_size) {
    const db_target *target = find_target(own_package);
    if (target == NULL) {
        set_error(err, err_size, "unknown MDM package");
        return TK_ERR_NOT_FOUND;
    }
    struct stat status;
    if (stat(target->path, &status) != 0) {
        int error = errno;
        if (error == ENOENT) {
            set_error(err, err_size, "MDM database does not exist");
            return TK_ERR_NOT_FOUND;
        }
        if (error == EACCES || error == EPERM) {
            set_error(err, err_size, "MDM database is not accessible");
            return TK_ERR_PERMISSION_DENIED;
        }
        set_error(err, err_size, "could not stat the MDM database");
        return TK_ERR_IO;
    }
    uint64_t mtime = stat_mtime_ms(&status);
    /* In WAL mode a writer changes the -wal file before the main database file itself. */
    char wal_path[512];
    snprintf(wal_path, sizeof(wal_path), "%s-wal", target->path);
    struct stat wal_status;
    if (stat(wal_path, &wal_status) == 0) {
        uint64_t wal_mtime = stat_mtime_ms(&wal_status);
        if (wal_mtime > mtime) {
            mtime = wal_mtime;
        }
    }
    if (mtime_ms != NULL) {
        *mtime_ms = mtime;
    }
    if (size != NULL) {
        *size = (uint64_t)status.st_size;
    }
    return TK_OK;
}
