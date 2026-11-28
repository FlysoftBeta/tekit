package app.tekit.daemon.core

import app.tekit.protocol.DownloadConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException

/**
 * tekit's own `APP_INFO` row in both MDM databases. It is derived from the release manifest and a
 * few fixed constants; the download URL is the only piece that changes with the deployment input
 * before the App owns the configuration.
 */
internal object SelfRecord {
    private const val APP_ID = 1922656
    private const val NAME = "tekit"
    private const val RATING = 5

    /** The record written during bootstrap; [download] comes from the deployment input. */
    fun forBootstrap(manifest: ReleaseManifest, download: DownloadConfig): MdmAppRow = MdmAppRow(
        appId = APP_ID,
        name = NAME,
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = download.url(manifest.apkMd5),
        androidSignature = manifest.signature,
        md5 = manifest.apkMd5,
        size = Release.currentApkSize(),
        versionCode = manifest.versionCode,
        versionName = manifest.versionName,
        rating = RATING.toDouble(),
        showHiding = 1,
        source = 0,
    )

    /**
     * The record asserted on every application list refresh. The deployment input is gone by then,
     * so the download URL is carried over from the row the OEM store currently has.
     */
    fun forRefresh(manifest: ReleaseManifest, existing: MdmAppRow?): MdmAppRow {
        if (existing == null) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "tekit's own row is missing from the MDM databases; rerun the installer",
            )
        }
        return existing.copy(
            appId = APP_ID,
            name = NAME,
            packageName = Endpoints.APP_PACKAGE,
            androidSignature = manifest.signature,
            md5 = manifest.apkMd5,
            size = Release.currentApkSize(),
            versionCode = manifest.versionCode,
            versionName = manifest.versionName,
            rating = RATING.toDouble(),
            showHiding = 1,
            source = 0,
        )
    }
}
