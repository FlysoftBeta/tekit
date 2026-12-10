package app.tekit.daemon.core.mdm

import android.content.ContentValues
import android.content.IContentProvider
import android.database.Cursor
import android.net.Uri
import app.tekit.daemon.core.provider.MdmProvider
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException

/**
 * The mdmservice application catalogue (`APP_INFO`), written through its `AppInfoProvider`
 * ContentProvider so the rows land in mdmservice's own database under its UID.
 *
 * [session] opens the provider once; the operations of the [Session] share that handle, so a plan's
 * reads and writes do not reopen it per row.
 */
internal class ServiceAppInfoStore {
    private val provider = MdmProvider(
        name = "app catalogue",
        authority = Endpoints.MDM_APP_INFO_AUTHORITY,
        uri = Uri.parse(Endpoints.MDM_APP_INFO_URI),
    )

    suspend fun <T> session(block: suspend Session.() -> T): T = provider.session { handle ->
        Session(handle).block()
    }

    inner class Session internal constructor(private val handle: IContentProvider) {
        /** Every row of the catalogue. */
        fun queryAll(): List<MdmAppRow> = query(selection = null, selectionArgs = null)

        /** The row of [packageName], or null when there is none. */
        fun queryByPkg(packageName: String): MdmAppRow? =
            query(selection = SELECTION, selectionArgs = arrayOf(packageName)).firstOrNull()

        /** The catalogue size, without decoding its rows. */
        fun count(): Int = queryCursor(selection = null, selectionArgs = null)?.use { it.count }
            ?: throw RpcException(ErrorCode.INTERNAL, "the app catalogue returned no cursor")

        fun insert(row: MdmAppRow) {
            provider.invoke(handle, "insert", MdmProvider.Args(values = row.toContentValues()))
                ?: throw RpcException(ErrorCode.INTERNAL, "the app catalogue refused the insert of ${row.packageName}")
        }

        /** Updates every row of [packageName] to [row]; returns how many rows matched. */
        fun updateByPkg(packageName: String, row: MdmAppRow): Int = provider.invoke(
            handle,
            "update",
            MdmProvider.Args(
                values = row.toContentValues(),
                selection = SELECTION,
                selectionArgs = arrayOf(packageName),
            ),
        ) as? Int ?: 0

        /** Deletes every row of [packageName]; returns how many rows matched. */
        fun deleteByPkg(packageName: String): Int = provider.invoke(
            handle,
            "delete",
            MdmProvider.Args(selection = SELECTION, selectionArgs = arrayOf(packageName)),
        ) as? Int ?: 0

        private fun query(selection: String?, selectionArgs: Array<String>?): List<MdmAppRow> {
            val cursor = queryCursor(selection, selectionArgs)
                ?: throw RpcException(ErrorCode.INTERNAL, "the app catalogue returned no cursor")
            return cursor.use { rows ->
                buildList {
                    while (rows.moveToNext()) add(appInfoRow(rows.columnValues()))
                }
            }
        }

        private fun queryCursor(selection: String?, selectionArgs: Array<String>?): Cursor? =
            provider.invoke(
                handle,
                "query",
                MdmProvider.Args(selection = selection, selectionArgs = selectionArgs),
            ) as? Cursor
    }

    private companion object {
        /** The `APP_INFO` column of the package name; the provider's selection uses table column names. */
        private const val SELECTION = "PACKAGE_NAME=?"
    }
}

/**
 * The `ContentValues` tekit writes for [this] row. Only the columns the provider's DaoImpl accepts
 * are written; it has no key for `SOURCE`, `APP_TYPE` or `SHOW_HIDING`, so those keep whatever value
 * the provider or a previous writer left. `TYPE` takes the row's [MdmAppRow.type], which the OEM list
 * supplies as its `type` field.
 *
 * `IS_LIMIT_VERSION` is written as NULL, and `INSTALL_TIME`/`UNINSTALL_TIME` are left out, so a new
 * row keeps the catalogue's default and an update does not move an existing installation time.
 */
internal fun MdmAppRow.toWriteValues(): Map<String, Any?> = mapOf(
    Endpoints.MDM_APP_INFO_APP_ID to appId,
    Endpoints.MDM_APP_INFO_NAME to name,
    Endpoints.MDM_APP_INFO_ICON to iconUrl.ifBlank { null },
    Endpoints.MDM_APP_INFO_PACKAGE_NAME to packageName,
    Endpoints.MDM_APP_INFO_DOWNLOAD_URL to downloadUrl,
    Endpoints.MDM_APP_INFO_TYPE to type,
    Endpoints.MDM_APP_INFO_SIZE to size,
    Endpoints.MDM_APP_INFO_VERSION_CODE to versionCode,
    Endpoints.MDM_APP_INFO_VERSION_NAME to versionName,
    Endpoints.MDM_APP_INFO_IS_LIMIT_VERSION to null,
    Endpoints.MDM_APP_INFO_APP_SIGNATURE to androidSignature,
    Endpoints.MDM_APP_INFO_MD5 to md5,
    Endpoints.MDM_APP_INFO_RATING to rating.toFloat(),
)

private fun MdmAppRow.toContentValues(): ContentValues = ContentValues().apply {
    for ((key, value) in toWriteValues()) {
        when (value) {
            null -> putNull(key)
            is Long -> put(key, value)
            is Int -> put(key, value)
            is Float -> put(key, value)
            is Double -> put(key, value)
            is String -> put(key, value)
            else -> throw IllegalArgumentException("no ContentValues type for $key")
        }
    }
}

/**
 * Builds a row from the columns of one catalogue cursor, keyed by column name. A missing or NULL
 * column takes the row's default. `SOURCE`, `APP_TYPE` and `SHOW_HIDING` are not read: the provider
 * cannot write them, so they are not part of tekit's row model.
 */
internal fun appInfoRow(columns: Map<String, Any?>): MdmAppRow = MdmAppRow(
    appId = columns.number(APP_ID)?.toLong() ?: 0L,
    name = columns.text(NAME),
    iconUrl = columns.text(ICON),
    packageName = columns.text(PACKAGE_NAME),
    downloadUrl = columns.text(DOWNLOAD_URL),
    androidSignature = columns.text(APP_SIGNATURE),
    md5 = columns.text(MD5),
    size = columns.number(SIZE)?.toLong() ?: 0L,
    versionCode = columns.number(VERSION_CODE)?.toInt() ?: 0,
    versionName = columns.text(VERSION_NAME),
    rating = columns.number(RATING)?.toDouble() ?: 0.0,
    type = columns.number(TYPE)?.toInt() ?: 0,
)

/** Every column of the cursor's current row, NULL as null. */
private fun Cursor.columnValues(): Map<String, Any?> = buildMap {
    for (index in 0 until columnCount) {
        put(
            getColumnName(index),
            when (getType(index)) {
                Cursor.FIELD_TYPE_INTEGER -> getLong(index)
                Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
                Cursor.FIELD_TYPE_STRING -> getString(index)
                else -> null
            },
        )
    }
}

private fun Map<String, Any?>.text(column: String): String = this[column] as? String ?: ""

private fun Map<String, Any?>.number(column: String): Number? = this[column] as? Number

// The `APP_INFO` column names as the table defines them (see `TK_APP_INFO_COLUMNS` in helper.c).
private const val APP_ID = "APP_ID"
private const val NAME = "NAME"
private const val ICON = "ICON"
private const val PACKAGE_NAME = "PACKAGE_NAME"
private const val DOWNLOAD_URL = "DOWNLOAD_URL"
private const val APP_SIGNATURE = "APP_SIGNATURE"
private const val MD5 = "MD5"
private const val SIZE = "SIZE"
private const val VERSION_CODE = "VERSION_CODE"
private const val VERSION_NAME = "VERSION_NAME"
private const val RATING = "RATING"
private const val TYPE = "TYPE"
