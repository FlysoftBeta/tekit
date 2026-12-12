package app.tekit.daemon.mdm

import android.content.ContentValues
import android.net.Uri
import app.tekit.daemon.core.ProviderClient
import app.tekit.daemon.core.ProviderClient.Args

/**
 * Writes the mdmservice application catalogue through its own provider. A row must exist before the
 * package is installed: the OEM silently uninstalls packages that appear in PACKAGE_ADDED without a
 * matching row.
 */
internal object MdmStore {
    const val AUTHORITY = "com.iflytek.mdmservice.provider.AppInfoProvider"
    const val URI = "content://$AUTHORITY/policy"

    data class Row(
        val appId: Long,
        val name: String,
        val packageName: String,
        val downloadUrl: String,
        val type: Int,
        val size: Long,
        val versionCode: Int,
        val versionName: String,
        val signature: String,
        val md5: String,
        val rating: Float,
    )

    @Synchronized
    fun ensure(row: Row) {
        val values = ContentValues().apply {
            put("appId", row.appId)
            put("name", row.name)
            putNull("icon")
            put("packageName", row.packageName)
            put("downloadUrl", row.downloadUrl)
            put("type", row.type)
            put("size", row.size)
            put("versionCode", row.versionCode)
            put("versionName", row.versionName)
            putNull("isLimitVersion")
            put("appSignature", row.signature)
            put("md5", row.md5)
            put("rating", row.rating)
        }
        ProviderClient.withProvider(AUTHORITY) { provider ->
            val updated = ProviderClient.invoke(
                provider,
                Uri.parse(URI),
                "update",
                Args(
                    values = values,
                    selection = "PACKAGE_NAME=?",
                    selectionArgs = arrayOf(row.packageName),
                ),
            ) as? Int ?: 0
            if (updated == 0) {
                ProviderClient.invoke(provider, Uri.parse(URI), "insert", Args(values = values))
            }
        }
    }

    @Synchronized
    fun remove(packageName: String) {
        ProviderClient.withProvider(AUTHORITY) { provider ->
            ProviderClient.invoke(
                provider,
                Uri.parse(URI),
                "delete",
                Args(selection = "PACKAGE_NAME=?", selectionArgs = arrayOf(packageName)),
            )
        }
    }
}
