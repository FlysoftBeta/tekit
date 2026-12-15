package app.tekit.daemon.mdm

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.IContentProvider
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * The mdmservice application catalogue (`APP_INFO`), read and written through its
 * `AppInfoProvider` ContentProvider so the rows land in mdmservice's database under its own UID.
 *
 * Writes use the camelCase key names the provider's `DaoImpl` accepts; reads and the selection use
 * the table's uppercase column names. The provider drops the projection and the sort order, and the
 * `Uri` returned by `insert` is the self-incrementing `_id`, not tekit's `appId`, so it is ignored.
 * Every write is one provider call: a sequence of row changes is not a transaction.
 */
internal class MdmCatalog(private val providers: ProviderClient) {
    /** Every row of the catalogue, in the provider's order. */
    fun queryAll(): List<MdmRow> = providers.withProvider(AUTHORITY) { provider ->
        query(provider, selection = null, selectionArgs = null).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(row(rows))
                }
            }
        }
    }

    /** The first row of [packageName], or null when the catalogue has none. */
    fun queryByPackage(packageName: String): MdmRow? {
        requirePackageName(packageName)
        return providers.withProvider(AUTHORITY) { provider ->
            query(provider, PACKAGE_SELECTION, arrayOf(packageName)).use { rows ->
                if (rows.moveToNext()) row(rows) else null
            }
        }
    }

    /**
     * Update-or-insert: the row of [row]'s package is updated in place, and only a package the
     * catalogue does not know is inserted. A partial batch is safe to repeat because an update that
     * matched no row falls back to an insert.
     */
    fun upsert(row: MdmRow) {
        requirePackageName(row.packageName)
        providers.withProvider(AUTHORITY) { provider ->
            val values = row.values()
            val updated = providers.invoke(
                provider,
                URI,
                "update",
                ProviderClient.Args(
                    values = values,
                    selection = PACKAGE_SELECTION,
                    selectionArgs = arrayOf(row.packageName),
                ),
            ) as? Int ?: 0
            if (updated == 0) {
                providers.invoke(provider, URI, "insert", ProviderClient.Args(values = values))
            }
        }
    }

    /** Deletes every row of [packageName]; returns how many rows matched. */
    fun delete(packageName: String): Int {
        requirePackageName(packageName)
        return providers.withProvider(AUTHORITY) { provider ->
            providers.invoke(
                provider,
                URI,
                "delete",
                ProviderClient.Args(
                    selection = PACKAGE_SELECTION,
                    selectionArgs = arrayOf(packageName),
                ),
            ) as? Int ?: 0
        }
    }

    /**
     * The display identity (`NAME` and `TYPE`) an owned row borrows so the catalogue lists tekit
     * under another app's name. [excludePackage] is the row's own package, so a re-assert does not
     * borrow from the previous stale row; tekit's own row is never a source either. Returns null
     * when the catalogue has no other named row, in which case the caller keeps its base identity.
     */
    fun borrowDisplayIdentity(excludePackage: String): Pair<String, Int>? = queryAll()
        .filter { candidate ->
            candidate.packageName.isNotBlank() &&
                candidate.packageName != Endpoints.APP_PACKAGE &&
                candidate.packageName != excludePackage &&
                candidate.name.isNotBlank()
        }
        .randomOrNull()
        ?.let { candidate -> candidate.name to candidate.type }

    /**
     * Asks mdmservice to re-read the catalogue after a write. The service offers no completion
     * signal for the broadcast, so this waits a fixed two seconds before returning. The wait is a
     * heuristic, not a confirmation: the provider is authoritative and the next read decides.
     */
    fun sendRefreshBroadcast(context: Context) {
        val intent = Intent(ACTION_REFRESH_SERVICE_DATA)
            .setComponent(ComponentName(Endpoints.MDM_SERVICE_PACKAGE, REFRESH_RECEIVER))
            .putExtra(EXTRA_ONLY_WHITELIST, true)
            .putExtra(EXTRA_SYNC_APPLIST, 1)
            .putExtra(EXTRA_SYNC_WHITE_URL, true)
        try {
            context.sendBroadcast(intent)
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not send the MDM refresh broadcast: ${failure.describe()}",
                failure,
            )
        }
        SystemClock.sleep(REFRESH_SETTLE_MS)
    }

    private fun query(
        provider: IContentProvider,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Cursor {
        val cursor = providers.invoke(
            provider,
            URI,
            "query",
            ProviderClient.Args(selection = selection, selectionArgs = selectionArgs),
        ) as? Cursor ?: throw RpcException(ErrorCode.INTERNAL, "the MDM catalogue returned no cursor")
        return cursor
    }

    private fun requirePackageName(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
    }

    /** The writable values of [this] row, keyed as the provider's `DaoImpl` expects. */
    private fun MdmRow.values(): ContentValues = ContentValues().apply {
        put(KEY_APP_ID, appId)
        put(KEY_NAME, name)
        put(KEY_ICON, iconUrl?.takeIf { it.isNotBlank() })
        put(KEY_PACKAGE_NAME, packageName)
        put(KEY_DOWNLOAD_URL, downloadUrl)
        put(KEY_TYPE, type)
        put(KEY_SIZE, size)
        put(KEY_VERSION_CODE, versionCode)
        put(KEY_VERSION_NAME, versionName)
        putNull(KEY_IS_LIMIT_VERSION)
        put(KEY_APP_SIGNATURE, signature.takeIf { it.isNotBlank() })
        put(KEY_MD5, md5.takeIf { it.isNotBlank() })
        put(KEY_RATING, rating)
    }

    /** One row from the cursor's current position; missing or NULL columns take the row defaults. */
    private fun row(cursor: Cursor): MdmRow = MdmRow(
        appId = cursor.number(COLUMN_APP_ID)?.toLong() ?: 0L,
        name = cursor.text(COLUMN_NAME),
        iconUrl = cursor.textOrNull(COLUMN_ICON),
        packageName = cursor.text(COLUMN_PACKAGE_NAME),
        downloadUrl = cursor.text(COLUMN_DOWNLOAD_URL),
        type = cursor.number(COLUMN_TYPE)?.toInt() ?: 0,
        size = cursor.number(COLUMN_SIZE)?.toLong() ?: 0L,
        versionCode = cursor.number(COLUMN_VERSION_CODE)?.toInt() ?: 0,
        versionName = cursor.text(COLUMN_VERSION_NAME),
        signature = cursor.text(COLUMN_APP_SIGNATURE),
        md5 = cursor.text(COLUMN_MD5),
        rating = cursor.number(COLUMN_RATING)?.toFloat() ?: 0f,
    )

    private fun Cursor.number(column: String): Number? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) {
            return null
        }
        return when (getType(index)) {
            Cursor.FIELD_TYPE_INTEGER -> getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
            else -> null
        }
    }

    private fun Cursor.text(column: String): String {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) "" else getString(index) ?: ""
    }

    private fun Cursor.textOrNull(column: String): String? {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) null else getString(index)
    }

    private companion object {
        const val AUTHORITY = Endpoints.MDM_SERVICE_APP_INFO_AUTHORITY
        val URI: Uri = Uri.parse("content://$AUTHORITY/policy")
        const val PACKAGE_SELECTION = "PACKAGE_NAME=?"

        const val KEY_APP_ID = "appId"
        const val KEY_NAME = "name"
        const val KEY_ICON = "icon"
        const val KEY_PACKAGE_NAME = "packageName"
        const val KEY_DOWNLOAD_URL = "downloadUrl"
        const val KEY_TYPE = "type"
        const val KEY_SIZE = "size"
        const val KEY_VERSION_CODE = "versionCode"
        const val KEY_VERSION_NAME = "versionName"
        const val KEY_IS_LIMIT_VERSION = "isLimitVersion"
        const val KEY_APP_SIGNATURE = "appSignature"
        const val KEY_MD5 = "md5"
        const val KEY_RATING = "rating"

        const val COLUMN_APP_ID = "APP_ID"
        const val COLUMN_NAME = "NAME"
        const val COLUMN_ICON = "ICON"
        const val COLUMN_PACKAGE_NAME = "PACKAGE_NAME"
        const val COLUMN_DOWNLOAD_URL = "DOWNLOAD_URL"
        const val COLUMN_TYPE = "TYPE"
        const val COLUMN_SIZE = "SIZE"
        const val COLUMN_VERSION_CODE = "VERSION_CODE"
        const val COLUMN_VERSION_NAME = "VERSION_NAME"
        const val COLUMN_APP_SIGNATURE = "APP_SIGNATURE"
        const val COLUMN_MD5 = "MD5"
        const val COLUMN_RATING = "RATING"

        const val REFRESH_RECEIVER = "com.iflytek.mdmservice.receiver.MdmRefeshServiceData"
        const val ACTION_REFRESH_SERVICE_DATA = "com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA"
        const val EXTRA_ONLY_WHITELIST = "isOnlyWhiteList"
        const val EXTRA_SYNC_APPLIST = "syncApplist"
        const val EXTRA_SYNC_WHITE_URL = "serviceSyncWhiteUrl"
        const val REFRESH_SETTLE_MS = 2_000L
    }
}
