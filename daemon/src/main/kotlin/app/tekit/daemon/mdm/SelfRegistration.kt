package app.tekit.daemon.mdm

import app.tekit.daemon.AppSession
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow

/**
 * tekit's own `APP_INFO` row. The row is derived from the build metadata of the current installation
 * and is asserted before the OEM catalogue can decide the package is unlisted. The metadata comes
 * from the Managed Primary session or from an installation's build facts; the row needs no
 * Companion session. The target package stays the main-user `app.tekit`.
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

    /** The row of the attached App; the plan paths use it without writing anything. */
    fun row(session: AppSession, borrowed: Pair<String, Int>?): MdmRow = row(metadata(session), borrowed)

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

    /** The display identity borrowed from the current rows of [catalog]. */
    fun borrowDisplayIdentity(catalog: MdmCatalog): Pair<String, Int>? =
        borrowDisplayIdentity(catalog.queryAll())

    /**
     * Builds the self row from [metadata], derives the borrowed display identity through [borrow]
     * and upserts it through [upsert]. The row write itself does not depend on a Companion session.
     */
    fun write(
        metadata: SelfMetadata,
        borrow: () -> Pair<String, Int>?,
        upsert: (MdmRow) -> Unit,
    ): MdmRow {
        val row = row(metadata, borrow())
        upsert(row)
        return row
    }

    /**
     * Builds the self row from [metadata] and upserts it. The identity is borrowed after the
     * catalogue has been read, so a row is never borrowed from tekit's own previous entry.
     */
    fun assert(metadata: SelfMetadata, catalog: MdmCatalog): MdmRow = write(
        metadata = metadata,
        borrow = { borrowDisplayIdentity(catalog) },
        upsert = { row -> catalog.upsert(row) },
    )

    /** Builds the self row from an attached App session and upserts it. */
    fun assert(session: AppSession, catalog: MdmCatalog): MdmRow =
        assert(metadata(session), catalog)

    private fun metadata(session: AppSession): SelfMetadata = SelfMetadata(
        versionCode = session.versionCode,
        versionName = session.versionName,
        signature = session.signature,
        md5 = session.md5,
        size = session.size,
    )
}
