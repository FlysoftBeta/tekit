package app.tekit.primary.apps

import app.tekit.protocol.MdmRow
import java.net.MalformedURLException
import java.net.URL

/**
 * The relation between one MDM catalogue row and the package installed on the device.
 *
 * [INVALID] means the row itself cannot be acted on: a non-positive version, a negative size, a
 * download URL that is not HTTPS, or md5/signature that is not 32 lowercase hex characters. The
 * remaining values describe an installable row.
 */
enum class SystemAppStatus {
    INSTALLED,
    UPDATE_AVAILABLE,
    NOT_INSTALLED,
    VERSION_AHEAD,
    INVALID;

    companion object {
        private val HEX_32 = Regex("[0-9a-f]{32}")

        /**
         * Classifies [row] against [installedVersionCode]; null means PackageManager has no such
         * package.
         */
        fun classify(row: MdmRow, installedVersionCode: Long? = null): SystemAppStatus {
            if (!row.isUsable()) return INVALID
            if (installedVersionCode == null) return NOT_INSTALLED
            val catalogueVersionCode = row.versionCode.toLong()
            return when {
                installedVersionCode < catalogueVersionCode -> UPDATE_AVAILABLE
                installedVersionCode == catalogueVersionCode -> INSTALLED
                else -> VERSION_AHEAD
            }
        }

        private fun MdmRow.isUsable(): Boolean =
            versionCode > 0 &&
                size >= 0 &&
                md5.matches(HEX_32) &&
                signature.matches(HEX_32) &&
                isHttps(downloadUrl)

        private fun isHttps(raw: String): Boolean =
            try {
                val url = URL(raw)
                url.protocol.equals("https", ignoreCase = true) && !url.host.isNullOrEmpty()
            } catch (failure: MalformedURLException) {
                false
            }
    }
}
