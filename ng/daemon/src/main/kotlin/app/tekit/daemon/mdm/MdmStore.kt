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
    const val HELPER_AUTHORITY = "com.iflytek.mdmservice.provider.PolicyHelperProvider"
    const val HELPER_URI = "content://$HELPER_AUTHORITY/policy"
    const val USB_DEVICE_POLICY = "{3:1,19:1}"
    const val BLUETOOTH_DEVICE_POLICY = "{2:1}"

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

    @Synchronized
    fun queryPackages(): Set<String> {
        val result = mutableSetOf<String>()
        ProviderClient.withProvider(AUTHORITY) { provider ->
            val cursor = ProviderClient.invoke(
                provider,
                Uri.parse(URI),
                "query",
                Args(projection = arrayOf("PACKAGE_NAME")),
            ) as? android.database.Cursor ?: return@withProvider
            cursor.use {
                val index = it.getColumnIndex("PACKAGE_NAME")
                if (index < 0) return@use
                while (it.moveToNext()) {
                    it.getString(index)?.takeIf { name -> name.isNotBlank() }?.let(result::add)
                }
            }
        }
        return result
    }

    @Synchronized
    fun ensureHelperPolicy(device: String) {
        val values = ContentValues().apply {
            put("device", device)
            put("type", 1)
        }
        ProviderClient.withProvider(HELPER_AUTHORITY) { provider ->
            val updated = ProviderClient.invoke(
                provider,
                Uri.parse(HELPER_URI),
                "update",
                Args(values = values, selection = "DEVICE=?", selectionArgs = arrayOf(device)),
            ) as? Int ?: 0
            if (updated == 0) {
                ProviderClient.invoke(provider, Uri.parse(HELPER_URI), "insert", Args(values = values))
            }
        }
    }

    @Synchronized
    fun removeHelperPolicy(device: String) {
        ProviderClient.withProvider(HELPER_AUTHORITY) { provider ->
            ProviderClient.invoke(
                provider,
                Uri.parse(HELPER_URI),
                "delete",
                Args(selection = "DEVICE=?", selectionArgs = arrayOf(device)),
            )
        }
    }
}
