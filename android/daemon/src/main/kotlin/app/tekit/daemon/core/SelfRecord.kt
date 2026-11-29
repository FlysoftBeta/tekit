package app.tekit.daemon.core

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.ReleaseManifest

/**
 * tekit's own `APP_INFO` row in both MDM databases. It is derived entirely from the active release
 * manifest and fixed constants, so bootstrap, every application list refresh and the self update
 * all assert the same row.
 *
 * `NAME`, `ICON` and `SOURCE` are borrowed from an existing entry so the store lists tekit under
 * another app's identity; both databases use the same entry.
 */
internal object SelfRecord {
    private const val APP_ID = 1922656L
    private const val NAME = "tekit"
    private const val RATING = 5

    fun row(manifest: ReleaseManifest, disguise: MdmAppRow? = null): MdmAppRow = MdmAppRow(
        appId = APP_ID,
        name = disguise?.name ?: NAME,
        iconUrl = disguise?.iconUrl.orEmpty(),
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = Endpoints.downloadUrl(manifest.apkMd5),
        androidSignature = manifest.signature,
        md5 = manifest.apkMd5,
        size = Release.currentApkSize(),
        versionCode = manifest.versionCode,
        versionName = manifest.versionName,
        rating = RATING.toDouble(),
        showHiding = 1,
        source = disguise?.source ?: 0,
    )
}
