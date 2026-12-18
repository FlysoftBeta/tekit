package app.tekit.daemon.mdm

import android.content.Context
import android.os.ParcelFileDescriptor
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * `mdm.appListPlan` and `mdm.appListApply`: commit the OEM application list to the catalogue.
 *
 * Both methods read the same gzipped upload and compute the plan against the catalogue as it is at
 * call time; the App's earlier plan is never trusted. Plan only reads. Apply writes only the
 * `(package, change)` pairs the App selected, re-asserts tekit's own main-user row from the attached
 * Primary session while the main Companion is installed, refreshes mdmservice and returns the
 * counts. A batch is not a transaction, but every write is per package and an update that matched
 * no row inserts instead, so repeating an apply is idempotent. When the main Companion is not
 * installed there is no self row to assert, so an apply never registers a missing main Companion.
 *
 * [mutex] serialises the read-plan-write sequence of concurrent applies; the catalogue itself has no
 * cross-call lock. Plan is read-only and is not serialised.
 */
internal class AppListHandlers(private val runtime: DaemonRuntime) {
    private val mutex = Mutex()

    fun register(server: DaemonServer) {
        server.registerFile(Methods.SystemdAppListPlan) { _, files -> plan(files) }
        server.registerFile(Methods.SystemdAppListApply) { params, files -> apply(params, files) }
    }

    private fun plan(files: List<ParcelFileDescriptor>): AppListPlan {
        val services = attachedServices()
        val payload = AppListCodec.decode(singleFile(files))
        val current = services.catalog.queryAll()
        // The plan only consumes the self package name; the write path below re-asserts the row
        // from the attached Primary session while the main Companion is installed.
        val selfRow = SelfRegistration.row(
            services.session,
            SelfRegistration.borrowDisplayIdentity(current),
        )
        return AppListPlanner.compute(current, payload, selfRow)
    }

    private suspend fun apply(
        params: AppListApply,
        files: List<ParcelFileDescriptor>,
    ): AppListSyncResult = mutex.withLock {
        val services = attachedServices()
        val payload = AppListCodec.decode(singleFile(files))
        val current = services.catalog.queryAll()
        val selfRow = SelfRegistration.row(
            services.session,
            SelfRegistration.borrowDisplayIdentity(current),
        )
        val plan = AppListPlanner.compute(current, payload, selfRow)
        val selected = params.selected.toHashSet()
        val desired = payload.dataList.associateBy { it.packageName }
        var inserted = 0
        var updated = 0
        var deleted = 0
        for (entry in plan.entries) {
            if (AppListChangeKey(entry.packageName, entry.change) !in selected) {
                continue
            }
            when (entry.change) {
                AppListChange.INSERT -> {
                    val row = desired[entry.packageName] ?: continue
                    services.catalog.upsert(row.toRow())
                    inserted += 1
                }
                AppListChange.UPDATE -> {
                    val row = desired[entry.packageName] ?: continue
                    services.catalog.upsert(row.toRow())
                    updated += 1
                }
                AppListChange.DELETE -> deleted += services.catalog.delete(entry.packageName)
            }
        }
        AppListSelfRow.assertIfInstalled(runtime.mainScope.mainCompanionInstalled) {
            SelfRegistration.assert(services.session, services.catalog)
        }
        services.catalog.sendRefreshBroadcast(services.context)
        AppListSyncResult(
            synced = plan.synced,
            inserted = inserted,
            updated = updated,
            deleted = deleted,
            rows = services.catalog.queryAll().size,
        )
    }

    /** Only an attached App has the metadata the self row borrows its identity from. */
    private fun attachedServices(): Services {
        val session = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        return Services(
            session = session,
            catalog = runtime.mdmCatalog,
            context = runtime.system,
        )
    }

    private fun singleFile(files: List<ParcelFileDescriptor>): ParcelFileDescriptor {
        if (files.size != 1) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the application list takes exactly one file descriptor, got ${files.size}",
            )
        }
        return files.single()
    }

    private class Services(
        val session: AppSession,
        val catalog: MdmCatalog,
        val context: Context,
    )
}

/**
 * tekit's self row describes the main-user `app.tekit` installation. An application-list apply
 * re-asserts it only while that main Companion is installed; when it is absent an apply leaves the
 * catalogue without a self row instead of registering a missing installation.
 */
internal object AppListSelfRow {
    fun assertIfInstalled(mainInstalled: Boolean, write: () -> Unit) {
        if (mainInstalled) {
            write()
        }
    }
}
