package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.SystemContext
import app.tekit.daemon.core.SystemdLifecycle
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.Endpoints
import java.io.InputStream

/**
 * Applies the App's normalised `queryApplicationByConditionV7` list to both OEM databases.
 *
 * Every call carries the whole gzip list as a stream and keeps no state between calls. [plan] only
 * reads the databases and returns the changes for review. [apply] decodes the list again, computes
 * one incremental plan per database against the rows as they are then, keeps only the selected
 * changes and writes each plan in one SQLite transaction, as device-changing work under a lease.
 * The two databases are still not atomic, so a failure of the second write is IO_ERROR and the
 * retry is idempotent.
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
            val (storeReply, serviceReply) =
                ownedApps.applyAppList(list.rows, list.keepPackages, params.selected.toSet())
            system.sendRefreshDataBroadcast()
            AppListSyncResult(
                synced = list.rows.size,
                inserted = storeReply.inserted + serviceReply.inserted,
                updated = storeReply.updated + serviceReply.updated,
                deleted = storeReply.deleted + serviceReply.deleted,
                storeRows = storeReply.total,
                serviceRows = serviceReply.total,
            )
        }
    }

    private fun decode(upload: InputStream): AppListUpload {
        val decoded = AppListCodec.decode(AppListCodec.read(upload))
        return decoded.copy(rows = decoded.rows.filter { it.packageName != Endpoints.APP_PACKAGE })
    }
}
