package app.tekit.daemon.core.deploy

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.ReleaseManifest

/**
 * The derivation of a tekit-owned `APP_INFO` row. Every owned row — tekit's own ([row]) and every
 * app tekit installs — is finished by the same [ownedRow], so disguise and persistent hiding are
 * identical regardless of which path writes the row; only the base row's intrinsic metadata differs
 * (self is built from the active release manifest, an installed app from its local APK).
 *
 * [ownedRow] does three things uniformly: marks the row as a tekit app (`APP_TYPE`), sets
 * `SHOW_HIDING`, and borrows `NAME`/`ICON`/`SOURCE` from an existing entry so the store lists the
 * row under another app's identity (both databases use the same borrowed entry).
 */
internal object SelfRecord {
    private const val APP_ID = 1922656L
    private const val NAME = "tekit"
    private const val RATING = 5

    /** tekit's own fixed base row, before [ownedRow] overlays the owned-app identity. */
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
    )

    /**
     * Finishes a tekit-owned row: its `APP_TYPE` becomes [MdmAppRow.APP_TYPE_TEKIT] and `SHOW_HIDING`
     * is set, and when an entry is available to [borrowed] from, its `NAME`/`ICON`/`SOURCE` are taken
     * so the store lists the row under another app's identity. With no entry to borrow, the base
     * identity is kept.
     */
    fun ownedRow(row: MdmAppRow, borrowed: MdmAppRow?): MdmAppRow = row.copy(
        name = borrowed?.name ?: row.name,
        iconUrl = borrowed?.iconUrl ?: row.iconUrl,
        source = borrowed?.source ?: row.source,
        appType = MdmAppRow.APP_TYPE_TEKIT,
        showHiding = 1,
    )
}
