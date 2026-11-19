package app.tekit.daemon.priv

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.MdmTargets
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmDeleteCount
import app.tekit.protocol.MdmPackages
import app.tekit.protocol.MdmRowResult
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import java.io.File

/**
 * The single `APP_INFO` database the cmdsrvpriv process owns: setuid to the target package only
 * grants access to that package's data directory, so eng opens one priv per MDM application and
 * merges the results.
 */
internal object MdmDatabases {
    private class Target(
        val packageName: String,
        val path: String,
        val hasInnerUrl: Boolean,
        val ratingIsReal: Boolean,
    )

    private val targets = listOf(
        Target(
            MdmTargets.STORE,
            "/data/user/0/${MdmTargets.STORE}/databases/mdm_store.db",
            hasInnerUrl = true,
            ratingIsReal = false,
        ),
        Target(
            MdmTargets.SERVICE,
            "/data/user/0/${MdmTargets.SERVICE}/databases/mdm_db",
            hasInnerUrl = false,
            ratingIsReal = true,
        ),
    )

    private val tag = DaemonEnv.tag(Role.CMDSRV_PRIV)

    /** Column list shared by both databases, in insert order; both use the same fixed values. */
    private const val SHARED_COLUMNS =
        "APP_ID, NAME, PACKAGE_NAME, DOWNLOAD_URL, TYPE, SOURCE, APP_SIGNATURE, MD5, SIZE, " +
            "VERSION_CODE, VERSION_NAME, RATING, CATEGORY, APP_TYPE, FORCE_INSTALL, " +
            "FORCE_INSTALL_RANK, FIREWALL, STATUS, IS_DYNAMIC_AUTHORIZE, IS_RECOMMEND, " +
            "AUTH_SCOPE, COMMENT_COUNT, DOWNLOAD_COUNT, SHOW_HIDING"

    private const val SHARED_VALUES =
        "?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0"

    fun upsert(ownPackage: String, app: MdmApp): MdmRowResult =
        withDatabase(ownPackage, "mdmUpsert") { target, database ->
            database.beginTransaction()
            try {
                database.execSQL(
                    "DELETE FROM APP_INFO WHERE PACKAGE_NAME=?",
                    arrayOf<Any?>(app.packageName),
                )
                database.execSQL(insertStatement(target), insertArguments(target, app))
                val rowId = database.rawQuery("SELECT last_insert_rowid()", null).use { cursor ->
                    if (!cursor.moveToFirst()) {
                        throw RpcException(ErrorCode.INTERNAL, "MDM database returned no row id")
                    }
                    cursor.getLong(0)
                }
                database.setTransactionSuccessful()
                MdmRowResult(rowId)
            } finally {
                database.endTransaction()
            }
        }

    fun remove(ownPackage: String, packageName: String): MdmDeleteCount =
        withDatabase(ownPackage, "mdmRemove") { _, database ->
            MdmDeleteCount(database.delete("APP_INFO", "PACKAGE_NAME=?", arrayOf(packageName)))
        }

    fun packages(ownPackage: String): MdmPackages =
        withDatabase(ownPackage, "mdmPackages") { _, database ->
            val packages = database.rawQuery(
                "SELECT DISTINCT PACKAGE_NAME FROM APP_INFO WHERE PACKAGE_NAME IS NOT NULL " +
                    "ORDER BY PACKAGE_NAME",
                null,
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
            MdmPackages(packages)
        }

    private fun insertStatement(target: Target): String = buildString {
        append("INSERT INTO APP_INFO (")
        append(SHARED_COLUMNS)
        if (target.hasInnerUrl) append(", INNER_URL")
        append(") VALUES (")
        append(SHARED_VALUES)
        // INNER_URL only exists in the store database and no record sets it.
        if (target.hasInnerUrl) append(", NULL")
        append(")")
    }

    private fun insertArguments(target: Target, app: MdmApp): Array<Any?> = arrayOf(
        app.appId,
        app.name,
        app.packageName,
        app.downloadUrl,
        app.signature,
        app.md5,
        app.size,
        app.versionCode,
        app.versionName,
        // mdm_store declares RATING INTEGER, mdm_db declares it REAL.
        if (target.ratingIsReal) app.rating.toDouble() else app.rating,
    )

    private fun <T> withDatabase(ownPackage: String, operation: String, block: (Target, SQLiteDatabase) -> T): T {
        val target = targets.firstOrNull { it.packageName == ownPackage }
            ?: throw RpcException(ErrorCode.NOT_FOUND, "$ownPackage is not an MDM database package")
        requireDatabase(target.path)
        val database = try {
            SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE, null)
        } catch (failure: SQLiteException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not open ${target.path}: ${failure.message}", failure)
        }
        try {
            try {
                // The databases are opened by two processes of the same app; keep the lock short.
                database.execSQL("PRAGMA locking_mode=EXCLUSIVE")
                // A WAL database keeps its log; a rollback database must not create a journal file
                // in the app's private directory, which SELinux may deny to this domain.
                if (!File("${target.path}-wal").exists()) {
                    database.execSQL("PRAGMA journal_mode=MEMORY")
                }
            } catch (failure: SQLiteException) {
                throw RpcException(ErrorCode.IO_ERROR, "could not configure ${target.path}: ${failure.message}", failure)
            }
            try {
                return block(target, database)
            } catch (failure: SQLiteException) {
                throw RpcException(ErrorCode.IO_ERROR, "$operation on ${target.path}: ${failure.message}", failure)
            }
        } finally {
            try {
                database.close()
            } catch (failure: SQLiteException) {
                Log.w(tag, "Could not close ${target.path}", failure)
            }
        }
    }

    private fun requireDatabase(path: String) {
        try {
            Os.stat(path)
        } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.ENOENT) {
                throw RpcException(ErrorCode.NOT_FOUND, "MDM database $path does not exist", failure)
            }
            throw RpcException(ErrorCode.IO_ERROR, "could not stat $path: ${failure.message}", failure)
        }
    }
}
