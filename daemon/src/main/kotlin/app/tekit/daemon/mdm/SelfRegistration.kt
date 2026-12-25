package app.tekit.daemon.mdm

import android.content.Context
import app.tekit.daemon.AppSession
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmDisguise
import app.tekit.protocol.MdmRow

/**
 * tekit's own `APP_INFO` row. The row is derived from the APK metadata the attached App supplies
 * over the bridge and is asserted before the OEM catalogue can decide the package is unlisted.
 *
 * The row uses the same disguise derivation as every other tekit-owned row: `NAME`/`ICON` come
 * from a non-tekit catalogue entry, and `TYPE` is fixed to [MdmDisguise.TYPE_TEKIT].
 */
internal object SelfRegistration {
    private const val FALLBACK_NAME = "tekit"
    private const val SELF_RATING = 5.0f

    /** The build metadata of the running App; [AppSession] carries it from the bridge reply. */
    internal data class SelfMetadata(
        val versionCode: Int,
        val versionName: String,
        val signature: String,
        val md5: String,
        val size: Long,
    )

    /** The base row for [metadata], before the shared disguise is applied. */
    fun row(metadata: SelfMetadata): MdmRow = MdmRow(
        appId = Endpoints.SELF_APP_ID,
        name = FALLBACK_NAME,
        iconUrl = null,
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = Endpoints.SELF_DOWNLOAD_PREFIX + metadata.md5 + ".apk",
        type = MdmDisguise.TYPE_TEKIT,
        size = metadata.size,
        versionCode = metadata.versionCode,
        versionName = metadata.versionName,
        signature = metadata.signature,
        md5 = metadata.md5,
        rating = SELF_RATING,
    )

    /** The base row of the attached App; the plan paths disguise and use it without writing. */
    fun row(session: AppSession): MdmRow = row(metadata(session))

    /**
     * Builds the self row from the attached App and upserts it. The disguise is derived after the
     * catalogue has been read, so a row is never disguised from tekit's own previous entry.
     */
    fun assert(session: AppSession, owned: MdmOwnedRows): MdmRow =
        owned.write(row(metadata(session)))

    /**
     * Asserts the self row, keeps `app.tekit` in the install whitelist and asks mdmservice to
     * refresh its catalogue. Used by both daemon entrypoints on attach; a failure leaves the row
     * and whitelist as they were, and the next attach repeats the whole sequence.
     */
    fun ensure(
        session: AppSession,
        owned: MdmOwnedRows,
        catalog: MdmCatalog,
        settings: SettingsStore,
        context: Context,
    ): MdmRow {
        val row = assert(session, owned)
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
