package app.tekit.daemon.core

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.ReleaseManifest

/**
 * The derivation of a tekit-owned `APP_INFO` row. Both install paths share it: tekit's own row
 * ([row]) is built from the active release manifest and fixed constants, and every row is finished
 * by [disguise], which borrows the display identity and marks the row as a tekit app.
 *
 * `NAME`, `ICON` and `SOURCE` are borrowed from an existing entry so the store lists the row under
 * another app's identity; both databases use the same entry.
 */
internal object SelfRecord {
    private const val APP_ID = 1922656L
    private const val NAME = "tekit"
    private const val RATING = 5

    /** tekit's own fixed base row, before [disguise] overlays the borrowed identity. */
    fun row(manifest: ReleaseManifest): MdmAppRow = MdmAppRow(
        appId = APP_ID,
        name = NAME,
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = Endpoints.downloadUrl(manifest.apkMd5),
        androidSignature = manifest.signature,
        md5 = manifest.apkMd5,
        size = Release.currentApkSize(),
        versionCode = manifest.versionCode,
        versionName = manifest.versionName,
        rating = RATING.toDouble(),
        showHiding = 1,
    )

    /**
     * Finishes a tekit row: its `APP_TYPE` becomes [MdmAppRow.APP_TYPE_TEKIT] and, when an entry is
     * available to [borrowed] from, its `NAME`/`ICON`/`SOURCE` are taken so the store lists the row
     * under another app's identity. With no entry to borrow, the base identity is kept.
     */
    fun disguise(row: MdmAppRow, borrowed: MdmAppRow?): MdmAppRow = row.copy(
        name = borrowed?.name ?: row.name,
        iconUrl = borrowed?.iconUrl ?: row.iconUrl,
        source = borrowed?.source ?: row.source,
        appType = MdmAppRow.APP_TYPE_TEKIT,
    )
}
