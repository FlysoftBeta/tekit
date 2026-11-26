package app.tekit.daemon.helper

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement

/**
 * One setuid helper process per OEM MDM database. Runs as the package's own UID, so DAC lets it
 * open that package's SQLite file; all SQL goes through the platform SQLite API.
 */
internal class MdmDbHelper(
    private val store: Boolean,
) {
    private val databasePath = if (store) Endpoints.MDM_STORE_DB else Endpoints.MDM_SERVICE_DB
    private var database: SQLiteDatabase? = null

    fun run() {
        val (input, output) = HelperWire.stream(System.`in`, System.out)
        while (true) {
            val request = try {
                HelperWire.read(input)
            } catch (failure: Exception) {
                return
            } ?: return
            val reply = try {
                HelperWire.Reply(request.id, ok = true, result = dispatch(request.op, request.params))
            } catch (failure: RpcException) {
                HelperWire.Reply(
                    request.id,
                    ok = false,
                    code = failure.code.name.lowercase(),
                    message = failure.message,
                )
            } catch (failure: Exception) {
                HelperWire.Reply(
                    request.id,
                    ok = false,
                    code = ErrorCode.IO_ERROR.name.lowercase(),
                    message = failure.message ?: failure.javaClass.simpleName,
                )
            }
            try {
                HelperWire.write(output, reply)
            } catch (failure: Exception) {
                return
            }
            if (request.op == "shutdown") return
        }
    }

    private fun dispatch(op: String, params: JsonElement?): JsonElement = when (op) {
        "ping" -> encode(PingReply.serializer(), PingReply(android.system.Os.getpid(), android.system.Os.getuid()))
        "upsertRow" -> encode(RowIdReply.serializer(), RowIdReply(upsertRow(decode(params, RowParams.serializer()).row)))
        "removePackage" -> encode(
            DeletedReply.serializer(),
            DeletedReply(removePackage(decode(params, PackageParams.serializer()).packageName)),
        )
        "listPackages" -> encode(PackagesReply.serializer(), PackagesReply(listPackages()))
        "listRows" -> encode(RowsReply.serializer(), RowsReply(listRows()))
        "replaceAll" -> {
            require(store) { "replaceAll is only valid for the store database" }
            encode(ReplaceReply.serializer(), ReplaceReply(replaceAll(decode(params, ReplaceParams.serializer()).rows)))
        }
        "hidePackage" -> {
            require(store) { "hidePackage is only valid for the store database" }
            encode(HideReply.serializer(), HideReply(hidePackage(decode(params, PackageParams.serializer()).packageName)))
        }
        "sync" -> {
            require(!store) { "sync is only valid for the service database" }
            encode(SyncReply.serializer(), syncRows(decode(params, SyncParams.serializer())))
        }
        "shutdown" -> kotlinx.serialization.json.JsonNull
        else -> throw RpcException(ErrorCode.UNKNOWN_METHOD, "unknown helper operation $op")
    }

    private fun db(): SQLiteDatabase {
        database?.let { return it }
        if (!java.io.File(databasePath).isFile) {
            throw RpcException(ErrorCode.NOT_FOUND, "database $databasePath is missing")
        }
        val opened = try {
            SQLiteDatabase.openDatabase(databasePath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not open $databasePath: ${failure.message}", failure)
        }
        try {
            opened.execSQL("PRAGMA busy_timeout = 5000")
        } catch (failure: RuntimeException) {
            // Best effort: the OEM app may hold the database for a moment.
        }
        database = opened
        return opened
    }

    private fun upsertRow(row: MdmAppRow): Long = inTransaction { db ->
        db.delete("APP_INFO", "PACKAGE_NAME = ?", arrayOf(row.packageName))
        db.insertOrThrow("APP_INFO", null, values(row))
    }

    private fun removePackage(packageName: String): Int = inTransaction { db ->
        db.delete("APP_INFO", "PACKAGE_NAME = ?", arrayOf(packageName))
    }

    private fun listPackages(): List<String> {
        db().query("APP_INFO", arrayOf("PACKAGE_NAME"), null, null, null, null, "PACKAGE_NAME").use { cursor ->
            val packages = mutableListOf<String>()
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                if (name.isNotBlank()) packages += name
            }
            return packages
        }
    }

    private fun listRows(): List<MdmAppRow> {
        val columns = arrayOf(
            "_id", "APP_ID", "NAME", "ICON", "PACKAGE_NAME", "DOWNLOAD_URL", "APP_SIGNATURE", "MD5",
            "SIZE", "VERSION_CODE", "VERSION_NAME", "RATING", "SHOW_HIDING", "SOURCE",
        )
        db().query("APP_INFO", columns, null, null, null, null, "PACKAGE_NAME").use { cursor ->
            val rows = mutableListOf<MdmAppRow>()
            while (cursor.moveToNext()) rows += readRow(cursor)
            return rows
        }
    }

    private fun readRow(cursor: Cursor): MdmAppRow = MdmAppRow(
        id = cursor.long("_id"),
        appId = cursor.int("APP_ID"),
        name = cursor.string("NAME"),
        iconUrl = cursor.string("ICON"),
        packageName = cursor.string("PACKAGE_NAME"),
        downloadUrl = cursor.string("DOWNLOAD_URL"),
        androidSignature = cursor.string("APP_SIGNATURE"),
        md5 = cursor.string("MD5"),
        size = cursor.long("SIZE"),
        versionCode = cursor.int("VERSION_CODE"),
        versionName = cursor.string("VERSION_NAME"),
        rating = if (store) cursor.int("RATING").toDouble() else cursor.double("RATING"),
        showHiding = cursor.int("SHOW_HIDING"),
        source = cursor.int("SOURCE"),
    )

    /** The OEM store replaces its whole app table on every successful sync. */
    private fun replaceAll(rows: List<MdmAppRow>): Int = inTransaction { db ->
        db.delete("APP_INFO", null, null)
        for (row in rows) db.insertOrThrow("APP_INFO", null, values(row))
        rows.size
    }

    /**
     * Hides one package in the OEM store. Existing rows are overridden in place (the requirement is
     * not to delete them); a missing row is inserted once.
     */
    private fun hidePackage(packageName: String): Int = inTransaction { db ->
        val statement = db.compileStatement(
            "UPDATE HIDE_APP_DB SET LEVEL = 1, HIDING_FLAG = 1 WHERE PACKAGE_NAME = ?",
        )
        val updated = try {
            statement.bindString(1, packageName)
            statement.executeUpdateDelete()
        } finally {
            statement.close()
        }
        if (updated == 0) {
            val values = ContentValues().apply {
                put("LEVEL", 1)
                put("PACKAGE_NAME", packageName)
                put("HIDING_FLAG", 1)
            }
            db.insertOrThrow("HIDE_APP_DB", null, values)
            return@inTransaction 1
        }
        updated
    }

    /** Applies one value-compared app list refresh in a single transaction. */
    private fun syncRows(sync: SyncParams): SyncReply = inTransaction { db ->
        var deleted = 0
        for (id in sync.deleteIds) {
            deleted += db.delete("APP_INFO", "_id = ?", arrayOf(id.toString()))
        }
        var inserted = 0
        for (row in sync.insertRows) {
            db.insertOrThrow("APP_INFO", null, values(row))
            inserted++
        }
        sync.ensureRow?.let { self ->
            db.delete("APP_INFO", "PACKAGE_NAME = ?", arrayOf(self.packageName))
            db.insertOrThrow("APP_INFO", null, values(self))
            inserted++
        }
        val total = db.rawQuery("SELECT COUNT(*) FROM APP_INFO", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
        SyncReply(inserted = inserted, deleted = deleted, total = total)
    }

    private fun values(row: MdmAppRow): ContentValues = ContentValues().apply {
        put("APP_ID", row.appId)
        put("NAME", row.name)
        if (row.iconUrl.isBlank()) putNull("ICON") else put("ICON", row.iconUrl)
        put("PACKAGE_NAME", row.packageName)
        put("DOWNLOAD_URL", row.downloadUrl)
        put("TYPE", row.source)
        put("SOURCE", row.source)
        putNull("IS_LIMIT_VERSION")
        put("APP_SIGNATURE", row.androidSignature)
        put("MD5", row.md5)
        put("SIZE", row.size)
        put("VERSION_CODE", row.versionCode)
        put("VERSION_NAME", row.versionName)
        if (store) put("RATING", row.rating.toLong()) else put("RATING", row.rating)
        put("CATEGORY", 0)
        put("APP_TYPE", 0)
        put("FORCE_INSTALL", 0)
        put("FORCE_INSTALL_RANK", 0)
        put("FIREWALL", 0)
        putNull("INSTALL_TIME")
        putNull("DOWNLOAD_TIME")
        putNull("UNINSTALL_TIME")
        put("STATUS", 0)
        put("IS_DYNAMIC_AUTHORIZE", 0)
        put("IS_RECOMMEND", 0)
        putNull("USING_TIME_LIMIT")
        put("AUTH_SCOPE", 0)
        put("COMMENT_COUNT", 0)
        put("DOWNLOAD_COUNT", 0)
        putNull("SCREENSHOTS")
        putNull("INTRODUCTION")
        put("SHOW_HIDING", row.showHiding)
        if (store) putNull("INNER_URL")
        putNull("DISABLE_COMPONENTS")
    }

    private inline fun <T> inTransaction(block: (SQLiteDatabase) -> T): T {
        val db = db()
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            try {
                db.endTransaction()
            } catch (failure: RuntimeException) {
                // A failed commit already surfaced through the exception path.
            }
        }
    }

    private fun <T> decode(params: JsonElement?, serializer: KSerializer<T>): T {
        val element = params ?: throw RpcException(ErrorCode.BAD_REQUEST, "missing params")
        return WireJson.json.decodeFromJsonElement(serializer, element)
    }

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
        WireJson.json.encodeToJsonElement(serializer, value)
}

private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column)) ?: ""

private fun Cursor.int(column: String): Int = getInt(getColumnIndexOrThrow(column))

private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))

private fun Cursor.double(column: String): Double = getDouble(getColumnIndexOrThrow(column))
