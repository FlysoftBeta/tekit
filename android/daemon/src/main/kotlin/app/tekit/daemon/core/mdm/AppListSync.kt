package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.SystemContext
import app.tekit.daemon.core.SystemdLifecycle
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.Endpoints
import java.io.InputStream

/**
 * Applies the App's normalised `queryApplicationByConditionV7` list to the mdmservice catalogue.
 *
 * Every call carries the whole gzip list as a stream and keeps no state between calls. [plan] only
 * reads the catalogue and returns the changes for review. [apply] decodes the list again, computes
 * one incremental plan against the rows as they are then, keeps only the selected changes and writes
 * them one row per provider call, as device-changing work under a lease. A batch is not one
 * transaction, so a failure can leave the selected changes partially applied; the per-package plan
 * makes a retry idempotent.
 */
internal class AppListSync(
    private val ownedApps: OwnedAppStore,
    private val system: SystemContext,
    private val lifecycle: SystemdLifecycle,
) {
    suspend fun plan(upload: InputStream): AppListPlan {
        val list = decode(upload)
        return AppListPlan(
            synced = list.rows.size,
            entries = ownedApps.previewAppList(list.rows, list.keepPackages),
        )
    }

    suspend fun apply(upload: InputStream, params: AppListApply): AppListSyncResult {
        val list = decode(upload)
        return lifecycle.lease("applying the application list") {
            val written = ownedApps.applyAppList(list.rows, list.keepPackages, params.selected.toSet())
            system.sendRefreshDataBroadcast()
            AppListSyncResult(
                synced = list.rows.size,
                inserted = written.inserted,
                updated = written.updated,
                deleted = written.deleted,
                rows = written.rows,
            )
        }
    }

    private fun decode(upload: InputStream): AppListUpload {
        val decoded = AppListCodec.decode(AppListCodec.read(upload))
        return decoded.copy(rows = decoded.rows.filter { it.packageName != Endpoints.APP_PACKAGE })
    }
}
