/*
 * Native database helper. tekrootd execs this same static binary with `--priv <role> <uid>` after
 * fork(); the helper owns the helper wire protocol below and the SQLite work for exactly one
 * package database (the two OEM MDM databases or the OEM launcher database). rootd only forwards
 * opaque FORWARD bytes, so the frame envelope travels inside rootd's transport frame: stdin holds
 * one rootd frame whose payload is one helper frame.
 *
 * Helper frame (big-endian): u32 payload_length, payload; payload is u8 type, u32 id, body.
 * Types: 1 REQUEST, 2 REPLY, 3 ERROR. Strings are u16 byte length + UTF-8, errors u16 code + string.
 */
#define _GNU_SOURCE 1

#include "helper.h"

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "log.h"
#include "proto.h"
#include "third_party/sqlite3.h"

#define TK_HELPER_MAX_FRAME (8u << 20)
#define TK_HELPER_MAX_ROWS 20000u
#define TK_HELPER_BUSY_TIMEOUT_MS 5000

enum {
    TK_HELPER_TYPE_REQUEST = 1,
    TK_HELPER_TYPE_REPLY = 2,
    TK_HELPER_TYPE_ERROR = 3,
};

enum {
    TK_HELPER_OP_LIST_ROWS = 1,
    TK_HELPER_OP_SYNC = 2,
    TK_HELPER_OP_HIDE_PACKAGE = 3,
    TK_HELPER_OP_LAUNCHER_ENSURE = 4,
    TK_HELPER_OP_LAUNCHER_REMOVE = 5,
};

/* Wire fields of one MdmAppRow; strings point into the request buffer. */
typedef struct {
    const uint8_t *data;
    uint16_t length;
} tk_wire_string;

typedef struct {
    uint64_t app_id;
    tk_wire_string name;
    tk_wire_string icon;
    tk_wire_string package_name;
    tk_wire_string download_url;
    tk_wire_string signature;
    tk_wire_string md5;
    uint64_t size;
    uint32_t version_code;
    tk_wire_string version_name;
    double rating;
    uint32_t show_hiding;
    uint32_t source;
} tk_mdm_row;

typedef struct {
    const char *path;
    int is_store;
    int is_launcher;
} tk_db_target;

static const tk_db_target TK_MDMSTORE_DATABASE = {
    "/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db",
    1,
    0,
};
static const tk_db_target TK_MDMSERVICE_DATABASE = {
    "/data/user/0/com.iflytek.mdmservice/databases/mdm_db",
    0,
    0,
};
static const tk_db_target TK_LAUNCHER_DATABASE = {
    "/data/user/0/com.android.iflylauncher3/databases/stu_launcher.db",
    0,
    1,
};

/* Columns written for every row; the store database additionally has INNER_URL. */
#define TK_APP_INFO_COLUMNS                                                                      \
    "APP_ID,NAME,ICON,PACKAGE_NAME,DOWNLOAD_URL,TYPE,SOURCE,IS_LIMIT_VERSION,"                   \
    "APP_SIGNATURE,MD5,SIZE,VERSION_CODE,VERSION_NAME,RATING,CATEGORY,APP_TYPE,"                 \
    "FORCE_INSTALL,FORCE_INSTALL_RANK,FIREWALL,INSTALL_TIME,DOWNLOAD_TIME,"                      \
    "UNINSTALL_TIME,STATUS,IS_DYNAMIC_AUTHORIZE,IS_RECOMMEND,USING_TIME_LIMIT,"                  \
    "AUTH_SCOPE,COMMENT_COUNT,DOWNLOAD_COUNT,SCREENSHOTS,INTRODUCTION,SHOW_HIDING,"              \
    "DISABLE_COMPONENTS"

#define TK_APP_INFO_VALUES                                                                       \
    "?,?,?,?,?,?,?,NULL,?,?,?,?,?,?,0,0,0,0,0,NULL,NULL,NULL,0,0,0,NULL,0,0,0,NULL,NULL,?,NULL"

#define TK_APP_INFO_UPDATE_VALUES                                                                \
    "APP_ID=?,NAME=?,ICON=?,PACKAGE_NAME=?,DOWNLOAD_URL=?,TYPE=?,SOURCE=?,"                      \
    "IS_LIMIT_VERSION=NULL,APP_SIGNATURE=?,MD5=?,SIZE=?,VERSION_CODE=?,VERSION_NAME=?,"          \
    "RATING=?,CATEGORY=0,APP_TYPE=0,FORCE_INSTALL=0,FORCE_INSTALL_RANK=0,FIREWALL=0,"            \
    "INSTALL_TIME=NULL,DOWNLOAD_TIME=NULL,UNINSTALL_TIME=NULL,STATUS=0,"                         \
    "IS_DYNAMIC_AUTHORIZE=0,IS_RECOMMEND=0,USING_TIME_LIMIT=NULL,AUTH_SCOPE=0,"                  \
    "COMMENT_COUNT=0,DOWNLOAD_COUNT=0,SCREENSHOTS=NULL,INTRODUCTION=NULL,SHOW_HIDING=?,"         \
    "DISABLE_COMPONENTS=NULL"

#define TK_APP_INFO_STORE_COLUMNS ",INNER_URL"
#define TK_APP_INFO_STORE_VALUES ",NULL"
#define TK_APP_INFO_STORE_UPDATE_VALUES ",INNER_URL=NULL"

static const char TK_LIST_ROWS_SQL[] =
    "SELECT APP_ID,NAME,ICON,PACKAGE_NAME,DOWNLOAD_URL,APP_SIGNATURE,MD5,SIZE,VERSION_CODE,"
    "VERSION_NAME,RATING,SHOW_HIDING,SOURCE FROM APP_INFO ORDER BY PACKAGE_NAME;";
static const char TK_DELETE_SQL[] = "DELETE FROM APP_INFO WHERE PACKAGE_NAME=?;";
static const char TK_INSERT_SQL[] =
    "INSERT INTO APP_INFO (" TK_APP_INFO_COLUMNS ") VALUES (" TK_APP_INFO_VALUES ");";
static const char TK_INSERT_STORE_SQL[] =
    "INSERT INTO APP_INFO (" TK_APP_INFO_COLUMNS TK_APP_INFO_STORE_COLUMNS ") VALUES (" TK_APP_INFO_VALUES
    TK_APP_INFO_STORE_VALUES ");";
static const char TK_UPDATE_SQL[] =
    "UPDATE APP_INFO SET " TK_APP_INFO_UPDATE_VALUES " WHERE PACKAGE_NAME=?;";
static const char TK_UPDATE_STORE_SQL[] =
    "UPDATE APP_INFO SET " TK_APP_INFO_UPDATE_VALUES TK_APP_INFO_STORE_UPDATE_VALUES
    " WHERE PACKAGE_NAME=?;";
static const char TK_COUNT_SQL[] = "SELECT COUNT(*) FROM APP_INFO;";
static const char TK_HIDE_UPDATE_SQL[] =
    "UPDATE HIDE_APP_DB SET LEVEL=1,HIDING_FLAG=1 WHERE PACKAGE_NAME=?;";
static const char TK_HIDE_INSERT_SQL[] =
    "INSERT INTO HIDE_APP_DB (LEVEL,PACKAGE_NAME,HIDING_FLAG) VALUES (1,?,1);";

/*
 * The launcher's own per-user table. Columns are exactly the ones the OEM launcher reads; tekit's
 * rows always carry hidingFlag=1 so the desktop hides the managed app.
 */
static const char TK_LAUNCHER_CREATE_SQL[] =
    "CREATE TABLE IF NOT EXISTS `mdm_appInfo` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
    "`userId` TEXT, `appName` TEXT, `packageName` TEXT, `hidingFlag` INTEGER NOT NULL);";
static const char TK_LAUNCHER_UPDATE_SQL[] =
    "UPDATE mdm_appInfo SET appName=?, hidingFlag=1 WHERE userId=? AND packageName=?;";
static const char TK_LAUNCHER_INSERT_SQL[] =
    "INSERT INTO mdm_appInfo (userId, appName, packageName, hidingFlag) VALUES (?,?,?,1);";
static const char TK_LAUNCHER_DELETE_SQL[] = "DELETE FROM mdm_appInfo WHERE packageName=?;";

_Static_assert(sizeof(double) == sizeof(uint64_t), "helper wire doubles must be IEEE-754 binary64");

static void set_error(char *err, size_t err_size, const char *message) {
    if (err == NULL || err_size == 0) {
        return;
    }
    snprintf(err, err_size, "%s", message == NULL ? "" : message);
}

static void set_sqlite_error(sqlite3 *database, char *err, size_t err_size, const char *message) {
    set_error(err, err_size, message);
    if (database == NULL || err == NULL || err_size == 0) {
        return;
    }
    size_t used = strlen(err);
    if (used + 3 < err_size) {
        snprintf(err + used, err_size - used, ": %s", sqlite3_errmsg(database));
    }
}

static const tk_db_target *find_target(uint8_t role) {
    switch (role) {
        case TK_ROLE_MDMSTORE:
            return &TK_MDMSTORE_DATABASE;
        case TK_ROLE_MDMSERVICE:
            return &TK_MDMSERVICE_DATABASE;
        case TK_ROLE_LAUNCHER:
            return &TK_LAUNCHER_DATABASE;
        default:
            return NULL;
    }
}

static const char *target_name(const tk_db_target *target) {
    if (target->is_launcher) {
        return "launcher";
    }
    return target->is_store ? "mdmstore" : "mdmservice";
}

static int open_database(const tk_db_target *target, sqlite3 **database, char *err, size_t err_size) {
    if (access(target->path, R_OK | W_OK) != 0) {
        if (errno == ENOENT) {
            set_error(err, err_size, "the database does not exist");
            return TK_ERR_NOT_FOUND;
        }
        if (errno == EACCES || errno == EPERM) {
            set_error(err, err_size, "the database is not accessible");
            return TK_ERR_PERMISSION_DENIED;
        }
        set_error(err, err_size, "could not stat the database");
        return TK_ERR_IO;
    }
    sqlite3 *opened = NULL;
    int rc = sqlite3_open_v2(target->path, &opened, SQLITE_OPEN_READWRITE | SQLITE_OPEN_NOMUTEX, NULL);
    if (rc != SQLITE_OK) {
        set_sqlite_error(opened, err, err_size, "could not open the database");
        if (opened != NULL) {
            (void)sqlite3_close(opened);
        }
        return TK_ERR_IO;
    }
    (void)sqlite3_busy_timeout(opened, TK_HELPER_BUSY_TIMEOUT_MS);
    *database = opened;
    return TK_OK;
}

static int begin_transaction(sqlite3 *database, char *err, size_t err_size) {
    char *message = NULL;
    int rc = sqlite3_exec(database, "BEGIN IMMEDIATE;", NULL, NULL, &message);
    sqlite3_free(message);
    if (rc != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not begin the transaction");
        return TK_ERR_IO;
    }
    return TK_OK;
}

static int commit_transaction(sqlite3 *database, char *err, size_t err_size) {
    char *message = NULL;
    int rc = sqlite3_exec(database, "COMMIT;", NULL, NULL, &message);
    sqlite3_free(message);
    if (rc != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not commit the transaction");
        return TK_ERR_IO;
    }
    return TK_OK;
}

static void rollback_transaction(sqlite3 *database) {
    char *message = NULL;
    (void)sqlite3_exec(database, "ROLLBACK;", NULL, NULL, &message);
    sqlite3_free(message);
}

static void reset_statement(sqlite3_stmt *statement) {
    (void)sqlite3_reset(statement);
    (void)sqlite3_clear_bindings(statement);
}

static int wire_get_string(const uint8_t **cursor, size_t *remaining, tk_wire_string *value) {
    uint16_t length = 0;
    if (tk_get_u16(cursor, remaining, &length) != 0) {
        return -1;
    }
    if (*remaining < length) {
        return -1;
    }
    value->data = *cursor;
    value->length = length;
    *cursor += length;
    *remaining -= length;
    return 0;
}

static int wire_get_double(const uint8_t **cursor, size_t *remaining, double *value) {
    uint64_t bits = 0;
    if (tk_get_u64(cursor, remaining, &bits) != 0) {
        return -1;
    }
    memcpy(value, &bits, sizeof(bits));
    return 0;
}

static int wire_get_row(const uint8_t **cursor, size_t *remaining, tk_mdm_row *row) {
    memset(row, 0, sizeof(*row));
    if (tk_get_u64(cursor, remaining, &row->app_id) != 0 ||
        wire_get_string(cursor, remaining, &row->name) != 0 ||
        wire_get_string(cursor, remaining, &row->icon) != 0 ||
        wire_get_string(cursor, remaining, &row->package_name) != 0 ||
        wire_get_string(cursor, remaining, &row->download_url) != 0 ||
        wire_get_string(cursor, remaining, &row->signature) != 0 ||
        wire_get_string(cursor, remaining, &row->md5) != 0 ||
        tk_get_u64(cursor, remaining, &row->size) != 0 ||
        tk_get_u32(cursor, remaining, &row->version_code) != 0 ||
        wire_get_string(cursor, remaining, &row->version_name) != 0 ||
        wire_get_double(cursor, remaining, &row->rating) != 0 ||
        tk_get_u32(cursor, remaining, &row->show_hiding) != 0 ||
        tk_get_u32(cursor, remaining, &row->source) != 0) {
        return -1;
    }
    return 0;
}

static int put_string(tk_buf *buf, const tk_wire_string *value) {
    if (tk_put_u16(buf, value->length) != 0) {
        return -1;
    }
    return tk_put_bytes(buf, value->data, value->length);
}

static int put_double(tk_buf *buf, double value) {
    uint64_t bits = 0;
    memcpy(&bits, &value, sizeof(bits));
    return tk_put_u64(buf, bits);
}

static int put_row(tk_buf *buf, const tk_mdm_row *row) {
    if (tk_put_u64(buf, row->app_id) != 0 || put_string(buf, &row->name) != 0 ||
        put_string(buf, &row->icon) != 0 || put_string(buf, &row->package_name) != 0 ||
        put_string(buf, &row->download_url) != 0 || put_string(buf, &row->signature) != 0 ||
        put_string(buf, &row->md5) != 0 || tk_put_u64(buf, row->size) != 0 ||
        tk_put_u32(buf, row->version_code) != 0 || put_string(buf, &row->version_name) != 0 ||
        put_double(buf, row->rating) != 0 || tk_put_u32(buf, row->show_hiding) != 0 ||
        tk_put_u32(buf, row->source) != 0) {
        return -1;
    }
    return 0;
}

static int column_text(sqlite3_stmt *statement, int index, tk_wire_string *value) {
    const unsigned char *text = sqlite3_column_text(statement, index);
    if (text == NULL) {
        value->data = NULL;
        value->length = 0;
        return 0;
    }
    int length = sqlite3_column_bytes(statement, index);
    if (length < 0 || length > 0xffff) {
        return -1;
    }
    value->data = text;
    value->length = (uint16_t)length;
    return 0;
}

static int is_blank(const tk_wire_string *value) {
    for (uint16_t i = 0; i < value->length; i++) {
        uint8_t byte = value->data[i];
        int whitespace = byte == ' ' || byte == '\t' || byte == '\n' || byte == '\r' ||
                         byte == '\f' || byte == '\v';
        if (!whitespace) {
            return 0;
        }
    }
    return 1;
}

static int bind_text(sqlite3_stmt *statement, int index, const tk_wire_string *value) {
    return sqlite3_bind_text(statement, index, (const char *)value->data, (int)value->length,
                             SQLITE_TRANSIENT) == SQLITE_OK
               ? 0
               : -1;
}

/*
 * Binds the row columns shared by INSERT and UPDATE, in TK_APP_INFO_COLUMNS order. The store
 * database's RATING is an INTEGER column holding the truncated rating; the service database's is
 * REAL, matching the two OEM schemas.
 */
static int bind_row(sqlite3_stmt *statement, const tk_mdm_row *row, int is_store, int *index) {
    int position = *index;
    if (sqlite3_bind_int64(statement, position++, (sqlite3_int64)row->app_id) != SQLITE_OK) {
        return -1;
    }
    if (bind_text(statement, position++, &row->name) != 0) {
        return -1;
    }
    if (is_blank(&row->icon)) {
        if (sqlite3_bind_null(statement, position++) != SQLITE_OK) {
            return -1;
        }
    } else if (bind_text(statement, position++, &row->icon) != 0) {
        return -1;
    }
    if (bind_text(statement, position++, &row->package_name) != 0) {
        return -1;
    }
    if (bind_text(statement, position++, &row->download_url) != 0) {
        return -1;
    }
    if (sqlite3_bind_int(statement, position++, (int)row->source) != SQLITE_OK) {
        return -1;
    }
    if (sqlite3_bind_int(statement, position++, (int)row->source) != SQLITE_OK) {
        return -1;
    }
    if (bind_text(statement, position++, &row->signature) != 0) {
        return -1;
    }
    if (bind_text(statement, position++, &row->md5) != 0) {
        return -1;
    }
    if (sqlite3_bind_int64(statement, position++, (sqlite3_int64)row->size) != SQLITE_OK) {
        return -1;
    }
    if (sqlite3_bind_int(statement, position++, (int)row->version_code) != SQLITE_OK) {
        return -1;
    }
    if (bind_text(statement, position++, &row->version_name) != 0) {
        return -1;
    }
    if (is_store) {
        if (sqlite3_bind_int64(statement, position++, (sqlite3_int64)row->rating) != SQLITE_OK) {
            return -1;
        }
    } else if (sqlite3_bind_double(statement, position++, row->rating) != SQLITE_OK) {
        return -1;
    }
    if (sqlite3_bind_int(statement, position++, (int)row->show_hiding) != SQLITE_OK) {
        return -1;
    }
    *index = position;
    return 0;
}

static int column_row(sqlite3_stmt *statement, const tk_db_target *target, tk_mdm_row *row) {
    memset(row, 0, sizeof(*row));
    row->app_id = (uint64_t)sqlite3_column_int64(statement, 0);
    if (column_text(statement, 1, &row->name) != 0 || column_text(statement, 2, &row->icon) != 0 ||
        column_text(statement, 3, &row->package_name) != 0 ||
        column_text(statement, 4, &row->download_url) != 0 ||
        column_text(statement, 5, &row->signature) != 0 ||
        column_text(statement, 6, &row->md5) != 0) {
        return -1;
    }
    row->size = (uint64_t)sqlite3_column_int64(statement, 7);
    row->version_code = (uint32_t)sqlite3_column_int(statement, 8);
    if (column_text(statement, 9, &row->version_name) != 0) {
        return -1;
    }
    row->rating = target->is_store ? (double)sqlite3_column_int(statement, 10)
                                   : sqlite3_column_double(statement, 10);
    row->show_hiding = (uint32_t)sqlite3_column_int(statement, 11);
    row->source = (uint32_t)sqlite3_column_int(statement, 12);
    return 0;
}

static int list_rows(const tk_db_target *target, tk_buf *reply, char *err, size_t err_size) {
    sqlite3 *database = NULL;
    int result = open_database(target, &database, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    sqlite3_stmt *statement = NULL;
    if (sqlite3_prepare_v2(database, TK_LIST_ROWS_SQL, -1, &statement, NULL) != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not prepare the row query");
        (void)sqlite3_close(database);
        return TK_ERR_IO;
    }
    size_t count_offset = reply->len;
    if (tk_put_u32(reply, 0) != 0) {
        set_error(err, err_size, "out of memory");
        (void)sqlite3_finalize(statement);
        (void)sqlite3_close(database);
        return TK_ERR_INTERNAL;
    }
    uint32_t count = 0;
    int rc = SQLITE_ROW;
    while ((rc = sqlite3_step(statement)) == SQLITE_ROW) {
        tk_mdm_row row;
        if (column_row(statement, target, &row) != 0) {
            set_error(err, err_size, "a row value is too large to encode");
            result = TK_ERR_IO;
            goto done;
        }
        if (count >= TK_HELPER_MAX_ROWS) {
            set_error(err, err_size, "the row count exceeds the limit");
            result = TK_ERR_IO;
            goto done;
        }
        if (put_row(reply, &row) != 0) {
            set_error(err, err_size, "the row reply exceeds the frame limit");
            result = TK_ERR_IO;
            goto done;
        }
        count++;
    }
    if (rc != SQLITE_DONE) {
        set_sqlite_error(database, err, err_size, "could not read the rows");
        result = TK_ERR_IO;
        goto done;
    }
    uint8_t *field = reply->data + count_offset;
    field[0] = (uint8_t)(count >> 24);
    field[1] = (uint8_t)(count >> 16);
    field[2] = (uint8_t)(count >> 8);
    field[3] = (uint8_t)count;
    result = TK_OK;

done:
    (void)sqlite3_finalize(statement);
    (void)sqlite3_close(database);
    return result;
}

typedef struct {
    tk_wire_string *packages;
    uint32_t package_count;
    tk_mdm_row *updates;
    uint32_t update_count;
    tk_mdm_row *inserts;
    uint32_t insert_count;
    tk_mdm_row ensure_row;
    int has_ensure_row;
} tk_sync_params;

static void sync_params_free(tk_sync_params *params) {
    free(params->packages);
    free(params->updates);
    free(params->inserts);
    memset(params, 0, sizeof(*params));
}

/* Returns 0, -1 for a malformed body, -2 when out of memory. */
static int parse_string_list(const uint8_t **cursor, size_t *remaining, tk_wire_string **values,
                             uint32_t *count) {
    uint32_t value_count = 0;
    if (tk_get_u32(cursor, remaining, &value_count) != 0) {
        return -1;
    }
    *values = NULL;
    *count = 0;
    if (value_count == 0) {
        return 0;
    }
    if (*remaining / 2 < value_count) {
        return -1;
    }
    tk_wire_string *items = calloc(value_count, sizeof(*items));
    if (items == NULL) {
        return -2;
    }
    for (uint32_t i = 0; i < value_count; i++) {
        if (wire_get_string(cursor, remaining, &items[i]) != 0) {
            free(items);
            return -1;
        }
    }
    *values = items;
    *count = value_count;
    return 0;
}

#define TK_ROW_MIN_WIRE_SIZE 46u

/* Returns 0, -1 for a malformed body, -2 when out of memory. */
static int parse_row_list(const uint8_t **cursor, size_t *remaining, tk_mdm_row **rows,
                          uint32_t *count) {
    uint32_t value_count = 0;
    if (tk_get_u32(cursor, remaining, &value_count) != 0) {
        return -1;
    }
    *rows = NULL;
    *count = 0;
    if (value_count == 0) {
        return 0;
    }
    if (*remaining / TK_ROW_MIN_WIRE_SIZE < value_count) {
        return -1;
    }
    tk_mdm_row *items = calloc(value_count, sizeof(*items));
    if (items == NULL) {
        return -2;
    }
    for (uint32_t i = 0; i < value_count; i++) {
        if (wire_get_row(cursor, remaining, &items[i]) != 0) {
            free(items);
            return -1;
        }
    }
    *rows = items;
    *count = value_count;
    return 0;
}

static int parse_sync_body(const uint8_t *body, size_t length, tk_sync_params *params, char *err,
                           size_t err_size) {
    const uint8_t *cursor = body;
    size_t remaining = length;
    int parsed = parse_string_list(&cursor, &remaining, &params->packages, &params->package_count);
    if (parsed == -2) {
        set_error(err, err_size, "out of memory");
        return TK_ERR_INTERNAL;
    }
    if (parsed != 0) {
        set_error(err, err_size, "invalid sync delete list");
        return TK_ERR_BAD_REQUEST;
    }
    parsed = parse_row_list(&cursor, &remaining, &params->updates, &params->update_count);
    if (parsed == -2) {
        set_error(err, err_size, "out of memory");
        return TK_ERR_INTERNAL;
    }
    if (parsed != 0) {
        set_error(err, err_size, "invalid sync update list");
        return TK_ERR_BAD_REQUEST;
    }
    parsed = parse_row_list(&cursor, &remaining, &params->inserts, &params->insert_count);
    if (parsed == -2) {
        set_error(err, err_size, "out of memory");
        return TK_ERR_INTERNAL;
    }
    if (parsed != 0) {
        set_error(err, err_size, "invalid sync insert list");
        return TK_ERR_BAD_REQUEST;
    }
    uint8_t ensure_present = 0;
    if (tk_get_u8(&cursor, &remaining, &ensure_present) != 0) {
        set_error(err, err_size, "invalid sync ensure flag");
        return TK_ERR_BAD_REQUEST;
    }
    if (ensure_present == 1) {
        if (wire_get_row(&cursor, &remaining, &params->ensure_row) != 0) {
            set_error(err, err_size, "invalid sync ensure row");
            return TK_ERR_BAD_REQUEST;
        }
        params->has_ensure_row = 1;
    } else if (ensure_present != 0) {
        set_error(err, err_size, "invalid sync ensure flag");
        return TK_ERR_BAD_REQUEST;
    }
    if (remaining != 0) {
        set_error(err, err_size, "trailing bytes in the sync request");
        return TK_ERR_BAD_REQUEST;
    }
    return TK_OK;
}

static int sync_transaction(sqlite3 *database, const tk_db_target *target, const tk_sync_params *params,
                            tk_buf *reply, char *err, size_t err_size) {
    int result = begin_transaction(database, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    sqlite3_stmt *delete_statement = NULL;
    sqlite3_stmt *update_statement = NULL;
    sqlite3_stmt *insert_statement = NULL;
    sqlite3_stmt *count_statement = NULL;
    int failed = 0;
    uint32_t updated = 0;
    uint32_t inserted = 0;
    uint32_t deleted = 0;
    uint32_t total = 0;

    const char *update_sql = target->is_store ? TK_UPDATE_STORE_SQL : TK_UPDATE_SQL;
    const char *insert_sql = target->is_store ? TK_INSERT_STORE_SQL : TK_INSERT_SQL;
    if (sqlite3_prepare_v2(database, TK_DELETE_SQL, -1, &delete_statement, NULL) != SQLITE_OK ||
        sqlite3_prepare_v2(database, update_sql, -1, &update_statement, NULL) != SQLITE_OK ||
        sqlite3_prepare_v2(database, insert_sql, -1, &insert_statement, NULL) != SQLITE_OK ||
        sqlite3_prepare_v2(database, TK_COUNT_SQL, -1, &count_statement, NULL) != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not prepare a sync statement");
        failed = 1;
        goto finish;
    }

    for (uint32_t i = 0; i < params->package_count; i++) {
        reset_statement(delete_statement);
        if (bind_text(delete_statement, 1, &params->packages[i]) != 0 ||
            sqlite3_step(delete_statement) != SQLITE_DONE) {
            set_sqlite_error(database, err, err_size, "could not delete a package");
            failed = 1;
            goto finish;
        }
        deleted += (uint32_t)sqlite3_changes(database);
    }

    for (uint32_t i = 0; i < params->update_count; i++) {
        const tk_mdm_row *row = &params->updates[i];
        int index = 1;
        reset_statement(update_statement);
        if (bind_row(update_statement, row, target->is_store, &index) != 0 ||
            bind_text(update_statement, index, &row->package_name) != 0 ||
            sqlite3_step(update_statement) != SQLITE_DONE) {
            set_sqlite_error(database, err, err_size, "could not update a row");
            failed = 1;
            goto finish;
        }
        updated += (uint32_t)sqlite3_changes(database);
    }

    for (uint32_t i = 0; i < params->insert_count; i++) {
        int index = 1;
        reset_statement(insert_statement);
        if (bind_row(insert_statement, &params->inserts[i], target->is_store, &index) != 0 ||
            sqlite3_step(insert_statement) != SQLITE_DONE) {
            set_sqlite_error(database, err, err_size, "could not insert a row");
            failed = 1;
            goto finish;
        }
        inserted++;
    }

    if (params->has_ensure_row) {
        const tk_mdm_row *row = &params->ensure_row;
        int index = 1;
        reset_statement(update_statement);
        if (bind_row(update_statement, row, target->is_store, &index) != 0 ||
            bind_text(update_statement, index, &row->package_name) != 0 ||
            sqlite3_step(update_statement) != SQLITE_DONE) {
            set_sqlite_error(database, err, err_size, "could not update the ensure row");
            failed = 1;
            goto finish;
        }
        uint32_t changed = (uint32_t)sqlite3_changes(database);
        if (changed == 0) {
            index = 1;
            reset_statement(insert_statement);
            if (bind_row(insert_statement, row, target->is_store, &index) != 0 ||
                sqlite3_step(insert_statement) != SQLITE_DONE) {
                set_sqlite_error(database, err, err_size, "could not insert the ensure row");
                failed = 1;
                goto finish;
            }
            inserted++;
        } else {
            updated += changed;
        }
    }

    if (sqlite3_step(count_statement) != SQLITE_ROW) {
        set_sqlite_error(database, err, err_size, "could not count the rows");
        failed = 1;
        goto finish;
    }
    total = (uint32_t)sqlite3_column_int(count_statement, 0);
    if (sqlite3_step(count_statement) != SQLITE_DONE) {
        set_sqlite_error(database, err, err_size, "could not finish the row count");
        failed = 1;
        goto finish;
    }
    if (tk_put_u32(reply, updated) != 0 || tk_put_u32(reply, inserted) != 0 ||
        tk_put_u32(reply, deleted) != 0 || tk_put_u32(reply, total) != 0) {
        set_error(err, err_size, "out of memory");
        failed = 1;
        goto finish;
    }
    if (commit_transaction(database, err, err_size) != TK_OK) {
        failed = 1;
        goto finish;
    }
    result = TK_OK;

finish:
    if (failed) {
        rollback_transaction(database);
        result = TK_ERR_IO;
    }
    if (delete_statement != NULL) {
        (void)sqlite3_finalize(delete_statement);
    }
    if (update_statement != NULL) {
        (void)sqlite3_finalize(update_statement);
    }
    if (insert_statement != NULL) {
        (void)sqlite3_finalize(insert_statement);
    }
    if (count_statement != NULL) {
        (void)sqlite3_finalize(count_statement);
    }
    return result;
}

static int sync_rows(const tk_db_target *target, const uint8_t *body, size_t length, tk_buf *reply,
                     char *err, size_t err_size) {
    tk_sync_params params;
    memset(&params, 0, sizeof(params));
    int result = parse_sync_body(body, length, &params, err, err_size);
    if (result == TK_OK) {
        sqlite3 *database = NULL;
        result = open_database(target, &database, err, err_size);
        if (result == TK_OK) {
            result = sync_transaction(database, target, &params, reply, err, err_size);
            (void)sqlite3_close(database);
        }
    }
    sync_params_free(&params);
    return result;
}

static int hide_package(const tk_db_target *target, const uint8_t *body, size_t length, tk_buf *reply,
                        char *err, size_t err_size) {
    if (!target->is_store) {
        set_error(err, err_size, "hidePackage is only valid for the store database");
        return TK_ERR_BAD_REQUEST;
    }
    const uint8_t *cursor = body;
    size_t remaining = length;
    tk_wire_string package_name;
    if (wire_get_string(&cursor, &remaining, &package_name) != 0) {
        set_error(err, err_size, "invalid hidePackage parameters");
        return TK_ERR_BAD_REQUEST;
    }
    if (remaining != 0) {
        set_error(err, err_size, "trailing bytes in the hidePackage request");
        return TK_ERR_BAD_REQUEST;
    }
    sqlite3 *database = NULL;
    int result = open_database(target, &database, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    if (begin_transaction(database, err, err_size) != TK_OK) {
        (void)sqlite3_close(database);
        return TK_ERR_IO;
    }
    sqlite3_stmt *update_statement = NULL;
    sqlite3_stmt *insert_statement = NULL;
    int failed = 0;
    uint32_t updated = 0;
    if (sqlite3_prepare_v2(database, TK_HIDE_UPDATE_SQL, -1, &update_statement, NULL) != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not prepare the hide update");
        failed = 1;
        goto finish;
    }
    if (bind_text(update_statement, 1, &package_name) != 0 ||
        sqlite3_step(update_statement) != SQLITE_DONE) {
        set_sqlite_error(database, err, err_size, "could not update the hide row");
        failed = 1;
        goto finish;
    }
    updated = (uint32_t)sqlite3_changes(database);
    if (updated == 0) {
        if (sqlite3_prepare_v2(database, TK_HIDE_INSERT_SQL, -1, &insert_statement, NULL) != SQLITE_OK) {
            set_sqlite_error(database, err, err_size, "could not prepare the hide insert");
            failed = 1;
            goto finish;
        }
        if (bind_text(insert_statement, 1, &package_name) != 0 ||
            sqlite3_step(insert_statement) != SQLITE_DONE) {
            set_sqlite_error(database, err, err_size, "could not insert the hide row");
            failed = 1;
            goto finish;
        }
        updated = 1;
    }
    if (tk_put_u32(reply, updated) != 0) {
        set_error(err, err_size, "out of memory");
        failed = 1;
        goto finish;
    }
    if (commit_transaction(database, err, err_size) != TK_OK) {
        failed = 1;
        goto finish;
    }
    result = TK_OK;

finish:
    if (failed) {
        rollback_transaction(database);
        result = TK_ERR_IO;
    }
    if (update_statement != NULL) {
        (void)sqlite3_finalize(update_statement);
    }
    if (insert_statement != NULL) {
        (void)sqlite3_finalize(insert_statement);
    }
    (void)sqlite3_close(database);
    return result;
}

#define TK_LAUNCHER_MAX_ROWS 2048u

typedef struct {
    tk_wire_string package_name;
    tk_wire_string app_name;
} tk_launcher_row;

typedef struct {
    tk_wire_string user_id;
    tk_launcher_row *rows;
    uint32_t row_count;
} tk_launcher_ensure_params;

static void launcher_params_free(tk_launcher_ensure_params *params) {
    free(params->rows);
    memset(params, 0, sizeof(*params));
}

static int parse_launcher_ensure_body(const uint8_t *body, size_t length,
                                      tk_launcher_ensure_params *params, char *err,
                                      size_t err_size) {
    const uint8_t *cursor = body;
    size_t remaining = length;
    if (wire_get_string(&cursor, &remaining, &params->user_id) != 0) {
        set_error(err, err_size, "invalid launcher user id");
        return TK_ERR_BAD_REQUEST;
    }
    uint32_t row_count = 0;
    if (tk_get_u32(&cursor, &remaining, &row_count) != 0) {
        set_error(err, err_size, "invalid launcher row count");
        return TK_ERR_BAD_REQUEST;
    }
    if (row_count > TK_LAUNCHER_MAX_ROWS) {
        set_error(err, err_size, "the launcher row count exceeds the limit");
        return TK_ERR_BAD_REQUEST;
    }
    if (row_count > 0) {
        params->rows = calloc(row_count, sizeof(*params->rows));
        if (params->rows == NULL) {
            set_error(err, err_size, "out of memory");
            return TK_ERR_INTERNAL;
        }
        for (uint32_t i = 0; i < row_count; i++) {
            if (wire_get_string(&cursor, &remaining, &params->rows[i].package_name) != 0 ||
                wire_get_string(&cursor, &remaining, &params->rows[i].app_name) != 0) {
                set_error(err, err_size, "invalid launcher row");
                return TK_ERR_BAD_REQUEST;
            }
        }
    }
    if (remaining != 0) {
        set_error(err, err_size, "trailing bytes in the launcher ensure request");
        return TK_ERR_BAD_REQUEST;
    }
    params->row_count = row_count;
    return TK_OK;
}

/*
 * Inserts the missing rows and updates the existing ones in one transaction, so an existing row
 * keeps its `id` and the autoincrement sequence stays stable. The table is created on first use
 * because the launcher creates its database before it ever creates this table.
 */
static int launcher_ensure_transaction(sqlite3 *database, const tk_launcher_ensure_params *params,
                                       tk_buf *reply, char *err, size_t err_size) {
    int result = begin_transaction(database, err, err_size);
    if (result != TK_OK) {
        return result;
    }
    sqlite3_stmt *create_statement = NULL;
    sqlite3_stmt *update_statement = NULL;
    sqlite3_stmt *insert_statement = NULL;
    int failed = 0;
    uint32_t inserted = 0;
    uint32_t updated = 0;
    if (sqlite3_prepare_v2(database, TK_LAUNCHER_CREATE_SQL, -1, &create_statement, NULL) != SQLITE_OK ||
        sqlite3_prepare_v2(database, TK_LAUNCHER_UPDATE_SQL, -1, &update_statement, NULL) != SQLITE_OK ||
        sqlite3_prepare_v2(database, TK_LAUNCHER_INSERT_SQL, -1, &insert_statement, NULL) != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not prepare a launcher statement");
        failed = 1;
        goto finish;
    }
    if (sqlite3_step(create_statement) != SQLITE_DONE) {
        set_sqlite_error(database, err, err_size, "could not create the launcher table");
        failed = 1;
        goto finish;
    }
    for (uint32_t i = 0; i < params->row_count; i++) {
        const tk_launcher_row *row = &params->rows[i];
        reset_statement(update_statement);
        if (bind_text(update_statement, 1, &row->app_name) != 0 ||
            bind_text(update_statement, 2, &params->user_id) != 0 ||
            bind_text(update_statement, 3, &row->package_name) != 0 ||
            sqlite3_step(update_statement) != SQLITE_DONE) {
            set_sqlite_error(database, err, err_size, "could not update a launcher row");
            failed = 1;
            goto finish;
        }
        uint32_t changed = (uint32_t)sqlite3_changes(database);
        if (changed == 0) {
            reset_statement(insert_statement);
            if (bind_text(insert_statement, 1, &params->user_id) != 0 ||
                bind_text(insert_statement, 2, &row->app_name) != 0 ||
                bind_text(insert_statement, 3, &row->package_name) != 0 ||
                sqlite3_step(insert_statement) != SQLITE_DONE) {
                set_sqlite_error(database, err, err_size, "could not insert a launcher row");
                failed = 1;
                goto finish;
            }
            inserted++;
        } else {
            updated += changed;
        }
    }
    if (tk_put_u32(reply, inserted) != 0 || tk_put_u32(reply, updated) != 0) {
        set_error(err, err_size, "out of memory");
        failed = 1;
        goto finish;
    }
    if (commit_transaction(database, err, err_size) != TK_OK) {
        failed = 1;
        goto finish;
    }
    result = TK_OK;

finish:
    if (failed) {
        rollback_transaction(database);
        result = TK_ERR_IO;
    }
    if (create_statement != NULL) {
        (void)sqlite3_finalize(create_statement);
    }
    if (update_statement != NULL) {
        (void)sqlite3_finalize(update_statement);
    }
    if (insert_statement != NULL) {
        (void)sqlite3_finalize(insert_statement);
    }
    return result;
}

static int launcher_ensure(const tk_db_target *target, const uint8_t *body, size_t length,
                           tk_buf *reply, char *err, size_t err_size) {
    tk_launcher_ensure_params params;
    memset(&params, 0, sizeof(params));
    int result = parse_launcher_ensure_body(body, length, &params, err, err_size);
    if (result == TK_OK) {
        sqlite3 *database = NULL;
        result = open_database(target, &database, err, err_size);
        if (result == TK_OK) {
            result = launcher_ensure_transaction(database, &params, reply, err, err_size);
            (void)sqlite3_close(database);
        }
    }
    launcher_params_free(&params);
    return result;
}

static int launcher_remove(const tk_db_target *target, const uint8_t *body, size_t length,
                           tk_buf *reply, char *err, size_t err_size) {
    const uint8_t *cursor = body;
    size_t remaining = length;
    tk_wire_string package_name;
    if (wire_get_string(&cursor, &remaining, &package_name) != 0) {
        set_error(err, err_size, "invalid launcher remove parameters");
        return TK_ERR_BAD_REQUEST;
    }
    if (remaining != 0) {
        set_error(err, err_size, "trailing bytes in the launcher remove request");
        return TK_ERR_BAD_REQUEST;
    }
    sqlite3 *database = NULL;
    int result = open_database(target, &database, err, err_size);
    if (result == TK_ERR_NOT_FOUND) {
        /* No database means the launcher never ran for this user: nothing is hidden. */
        if (tk_put_u32(reply, 0) != 0) {
            set_error(err, err_size, "out of memory");
            return TK_ERR_INTERNAL;
        }
        return TK_OK;
    }
    if (result != TK_OK) {
        return result;
    }
    result = begin_transaction(database, err, err_size);
    if (result != TK_OK) {
        (void)sqlite3_close(database);
        return result;
    }
    sqlite3_stmt *create_statement = NULL;
    sqlite3_stmt *delete_statement = NULL;
    int failed = 0;
    uint32_t deleted = 0;
    if (sqlite3_prepare_v2(database, TK_LAUNCHER_CREATE_SQL, -1, &create_statement, NULL) != SQLITE_OK ||
        sqlite3_prepare_v2(database, TK_LAUNCHER_DELETE_SQL, -1, &delete_statement, NULL) != SQLITE_OK) {
        set_sqlite_error(database, err, err_size, "could not prepare a launcher statement");
        failed = 1;
        goto finish;
    }
    if (sqlite3_step(create_statement) != SQLITE_DONE) {
        set_sqlite_error(database, err, err_size, "could not create the launcher table");
        failed = 1;
        goto finish;
    }
    if (bind_text(delete_statement, 1, &package_name) != 0 ||
        sqlite3_step(delete_statement) != SQLITE_DONE) {
        set_sqlite_error(database, err, err_size, "could not delete the launcher rows");
        failed = 1;
        goto finish;
    }
    deleted = (uint32_t)sqlite3_changes(database);
    if (tk_put_u32(reply, deleted) != 0) {
        set_error(err, err_size, "out of memory");
        failed = 1;
        goto finish;
    }
    if (commit_transaction(database, err, err_size) != TK_OK) {
        failed = 1;
        goto finish;
    }
    result = TK_OK;

finish:
    if (failed) {
        rollback_transaction(database);
        result = TK_ERR_IO;
    }
    if (create_statement != NULL) {
        (void)sqlite3_finalize(create_statement);
    }
    if (delete_statement != NULL) {
        (void)sqlite3_finalize(delete_statement);
    }
    (void)sqlite3_close(database);
    return result;
}

static int dispatch_request(const tk_db_target *target, uint8_t op, const uint8_t *body,
                            size_t length, tk_buf *reply, char *err, size_t err_size) {
    if (target->is_launcher) {
        switch (op) {
            case TK_HELPER_OP_LAUNCHER_ENSURE:
                return launcher_ensure(target, body, length, reply, err, err_size);
            case TK_HELPER_OP_LAUNCHER_REMOVE:
                return launcher_remove(target, body, length, reply, err, err_size);
            case TK_HELPER_OP_LIST_ROWS:
            case TK_HELPER_OP_SYNC:
            case TK_HELPER_OP_HIDE_PACKAGE:
                set_error(err, err_size, "operation is not valid for the launcher database");
                return TK_ERR_BAD_REQUEST;
            default:
                set_error(err, err_size, "unknown helper operation");
                return TK_ERR_UNKNOWN_METHOD;
        }
    }
    switch (op) {
        case TK_HELPER_OP_LIST_ROWS:
            if (length != 0) {
                set_error(err, err_size, "listRows takes no parameters");
                return TK_ERR_BAD_REQUEST;
            }
            return list_rows(target, reply, err, err_size);
        case TK_HELPER_OP_SYNC:
            return sync_rows(target, body, length, reply, err, err_size);
        case TK_HELPER_OP_HIDE_PACKAGE:
            return hide_package(target, body, length, reply, err, err_size);
        case TK_HELPER_OP_LAUNCHER_ENSURE:
        case TK_HELPER_OP_LAUNCHER_REMOVE:
            set_error(err, err_size, "operation is not valid for an MDM database");
            return TK_ERR_BAD_REQUEST;
        default:
            set_error(err, err_size, "unknown helper operation");
            return TK_ERR_UNKNOWN_METHOD;
    }
}

/*
 * Sends one helper frame as the payload of one rootd transport frame. tk_send_frame adds rootd's
 * 4-byte length in front of the buffer, so the buffer itself must start with the helper frame's own
 * length: rootd strips the transport envelope and the controller then decodes the helper frame.
 */
static int send_helper_frame(const void *payload, size_t payload_length) {
    if (payload_length > TK_MAX_HELPER_REPLY - 4) {
        return -1;
    }
    tk_buf frame;
    tk_buf_init(&frame);
    int result = -1;
    if (tk_put_u32(&frame, (uint32_t)payload_length) == 0 &&
        tk_put_bytes(&frame, payload, payload_length) == 0) {
        result = tk_send_frame(STDOUT_FILENO, frame.data, frame.len);
    }
    tk_buf_free(&frame);
    return result;
}

static int send_error_frame(uint32_t id, uint16_t code, const char *message) {
    tk_buf payload;
    tk_buf_init(&payload);
    int result = -1;
    if (tk_put_u8(&payload, TK_HELPER_TYPE_ERROR) == 0 && tk_put_u32(&payload, id) == 0 &&
        tk_put_u16(&payload, code) == 0 &&
        tk_put_str(&payload, message == NULL ? "" : message) == 0) {
        result = send_helper_frame(payload.data, payload.len);
    }
    tk_buf_free(&payload);
    return result;
}

static int send_reply_frame(uint32_t id, const tk_buf *body) {
    /* rootd reads the helper's transport frame with an 8 MiB minus envelope cap. */
    if (body->len > TK_MAX_HELPER_REPLY - 9) {
        return send_error_frame(id, TK_ERR_IO, "helper reply exceeds the frame limit");
    }
    tk_buf payload;
    tk_buf_init(&payload);
    int result = -1;
    if (tk_put_u8(&payload, TK_HELPER_TYPE_REPLY) == 0 && tk_put_u32(&payload, id) == 0 &&
        tk_put_bytes(&payload, body->data, body->len) == 0) {
        result = send_helper_frame(payload.data, payload.len);
    }
    tk_buf_free(&payload);
    return result;
}

/* Parses one rootd transport frame payload as a helper request frame. */
static int parse_request(const tk_buf *raw, uint32_t *id, uint8_t *op, const uint8_t **body,
                         size_t *body_length, char *err, size_t err_size) {
    *id = 0;
    *op = 0;
    *body = NULL;
    *body_length = 0;
    if (raw->len < 4) {
        set_error(err, err_size, "helper frame is truncated");
        return TK_ERR_PROTOCOL;
    }
    uint32_t length = ((uint32_t)raw->data[0] << 24) | ((uint32_t)raw->data[1] << 16) |
                      ((uint32_t)raw->data[2] << 8) | (uint32_t)raw->data[3];
    if (length == 0 || length > TK_HELPER_MAX_FRAME) {
        set_error(err, err_size, "helper frame length is invalid");
        return TK_ERR_PROTOCOL;
    }
    if ((size_t)length != raw->len - 4) {
        set_error(err, err_size, "helper frame length does not match the payload");
        return TK_ERR_PROTOCOL;
    }
    const uint8_t *cursor = raw->data + 4;
    size_t remaining = length;
    uint8_t type = 0;
    if (tk_get_u8(&cursor, &remaining, &type) != 0 || tk_get_u32(&cursor, &remaining, id) != 0) {
        set_error(err, err_size, "helper frame is truncated");
        return TK_ERR_PROTOCOL;
    }
    if (type != TK_HELPER_TYPE_REQUEST) {
        set_error(err, err_size, "unexpected helper frame type");
        return TK_ERR_PROTOCOL;
    }
    if (tk_get_u8(&cursor, &remaining, op) != 0) {
        set_error(err, err_size, "helper frame is truncated");
        return TK_ERR_PROTOCOL;
    }
    *body = cursor;
    *body_length = remaining;
    return TK_OK;
}

int helper_main(uint8_t role, uid_t uid) {
    const tk_db_target *target = find_target(role);
    if (target == NULL) {
        tk_log("unknown helper role %u", (unsigned)role);
        return 2;
    }
    (void)signal(SIGPIPE, SIG_IGN);
    tk_log("%s helper running as uid %u", target_name(target), (unsigned)uid);
    for (;;) {
        tk_buf raw;
        tk_buf_init(&raw);
        int read = tk_read_frame_limited(STDIN_FILENO, &raw, -1, TK_HELPER_MAX_FRAME);
        if (read != 1) {
            if (read == -2) {
                tk_log("helper request exceeds the frame limit");
                (void)send_error_frame(0, TK_ERR_PROTOCOL, "helper request exceeds the frame limit");
            }
            tk_buf_free(&raw);
            break;
        }
        uint32_t id = 0;
        uint8_t op = 0;
        const uint8_t *body = NULL;
        size_t body_length = 0;
        char err[TK_MAX_ERROR] = "";
        tk_buf reply;
        tk_buf_init(&reply);
        int code = parse_request(&raw, &id, &op, &body, &body_length, err, sizeof(err));
        int written;
        if (code == TK_OK) {
            code = dispatch_request(target, op, body, body_length, &reply, err, sizeof(err));
        }
        if (code == TK_OK) {
            written = send_reply_frame(id, &reply);
        } else {
            written = send_error_frame(id, (uint16_t)code, err);
        }
        tk_buf_free(&reply);
        tk_buf_free(&raw);
        if (written != 0) {
            break;
        }
    }
    return 0;
}
