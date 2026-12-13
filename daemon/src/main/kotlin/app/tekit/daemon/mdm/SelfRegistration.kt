package app.tekit.daemon.mdm

import android.content.Context
import app.tekit.daemon.AppSession
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow

/**
 * tekit's own `APP_INFO` row. The row is derived from the APK metadata the attached App supplies
 * over the bridge and is asserted before the OEM catalogue can decide the package is unlisted.
 *
 * The row borrows the display identity (`NAME` and `TYPE`) of another catalogue entry, so the OEM
 * list shows tekit under an existing app's identity. `icon` is tekit's own and stays NULL.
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
     * Builds the self row from the attached App and upserts it. The identity is borrowed after the
     * catalogue has been read, so a row is never borrowed from tekit's own previous entry.
     */
    fun assert(session: AppSession, catalog: MdmCatalog): MdmRow {
        val row = row(metadata(session), catalog.borrowDisplayIdentity(Endpoints.APP_PACKAGE))
        catalog.upsert(row)
        return row
    }

    /**
     * Asserts the self row, keeps `app.tekit` in the install whitelist and asks mdmservice to
     * refresh its catalogue. Used by both daemon entrypoints on attach; a failure leaves the row
     * and whitelist as they were, and the next attach repeats the whole sequence.
     */
    fun ensure(
        session: AppSession,
        catalog: MdmCatalog,
        settings: SettingsStore,
        context: Context,
    ): MdmRow {
        val row = assert(session, catalog)
        settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
        catalog.sendRefreshBroadcast(context)
        return row
    }

    private fun metadata(session: AppSession): SelfMetadata = SelfMetadata(
        versionCode = session.versionCode,
        versionName = session.versionName,
        signature = session.signature,
        md5 = session.md5,
        size = session.size,
    )
}
