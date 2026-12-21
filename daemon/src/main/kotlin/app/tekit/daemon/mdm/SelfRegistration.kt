package app.tekit.daemon.mdm

import app.tekit.daemon.AppSession
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow

/**
 * Companion setup writes tekit's `APP_INFO` row from the attached Primary session before the OEM
 * catalogue can decide that the Main User's `app.tekit` package is unlisted.
 *
 * Only the row write lives here. The install whitelist and the mdmservice catalogue refresh are
 * separate primitives: the whitelist belongs to the framework install primitive and the refresh is
 * sent explicitly by the MDM composition that changes MDM-visible state.
 *
 * The row borrows the display identity (`NAME` and `TYPE`) of another catalogue entry, so the OEM
 * list shows tekit under an existing app's identity. `icon` is tekit's own and stays NULL; this
 * product display-identity policy belongs here rather than in the catalogue primitive.
 */
internal object SelfRegistration {
    private const val FALLBACK_NAME = "tekit"
    private const val FALLBACK_TYPE = 0
    private const val SELF_RATING = 5.0f

    /** The build metadata of the running App; [AppSession] carries it from the bridge reply. */
    internal data class SelfMetadata(
        val versionCode: Int,
        val versionName: String,
        val signature: String,
        val md5: String,
        val size: Long,
    )

    /** The row written for [metadata] with the borrowed display identity, if any. */
    fun row(metadata: SelfMetadata, borrowed: Pair<String, Int>?): MdmRow = MdmRow(
        appId = Endpoints.SELF_APP_ID,
        name = borrowed?.first ?: FALLBACK_NAME,
        iconUrl = null,
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = Endpoints.SELF_DOWNLOAD_PREFIX + metadata.md5 + ".apk",
        type = borrowed?.second ?: FALLBACK_TYPE,
        size = metadata.size,
        versionCode = metadata.versionCode,
        versionName = metadata.versionName,
        signature = metadata.signature,
        md5 = metadata.md5,
        rating = SELF_RATING,
    )

    /**
     * The display identity (`NAME` and `TYPE`) the self row borrows from another named catalogue
     * row, so the catalogue lists tekit under another app's name. Blank package names, tekit's own
     * row and unnamed rows are never sources. Returns null when [rows] has no other named row, in
     * which case the caller keeps the base identity.
     */
    fun borrowDisplayIdentity(rows: List<MdmRow>): Pair<String, Int>? = rows
        .filter { candidate ->
            candidate.packageName.isNotBlank() &&
                candidate.packageName != Endpoints.APP_PACKAGE &&
                candidate.name.isNotBlank()
        }
        .randomOrNull()
        ?.let { candidate -> candidate.name to candidate.type }

    fun assert(session: AppSession, catalog: MdmCatalog) {
        val metadata = SelfMetadata(
            versionCode = session.versionCode,
            versionName = session.versionName,
            signature = session.signature,
            md5 = session.md5,
            size = session.size,
        )
        val borrowed = borrowDisplayIdentity(catalog.queryAll())
        catalog.upsert(row(metadata, borrowed))
    }
}
