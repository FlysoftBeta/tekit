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
import app.tekit.protocol.Endpoints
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
 * `(package, change)` pairs the App selected, re-asserts tekit's own row, refreshes mdmservice and
 * returns the counts. A batch is not a transaction, but every write is per package and an update
 * that matched no row inserts instead, so repeating an apply is idempotent.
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
        val tekitPackages = (payload.keepPackages + Endpoints.APP_PACKAGE).toSet()
        val selfRow = runtime.mdmOwned.row(
            SelfRegistration.row(services.session),
            tekitPackages,
        )
        return AppListPlanner.compute(current, payload, selfRow, tekitPackages)
    }

    private suspend fun apply(
        params: AppListApply,
        files: List<ParcelFileDescriptor>,
    ): AppListSyncResult = mutex.withLock {
        val services = attachedServices()
        val payload = AppListCodec.decode(singleFile(files))
        val current = services.catalog.queryAll()
        val tekitPackages = (payload.keepPackages + Endpoints.APP_PACKAGE).toSet()
        runtime.mdmOwned.updateTekitPackages(tekitPackages)
        val selfRow = runtime.mdmOwned.row(
            SelfRegistration.row(services.session),
            tekitPackages,
        )
        val plan = AppListPlanner.compute(current, payload, selfRow, tekitPackages)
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
                    val stored = row.toRow()
                    services.catalog.upsert(
                        if (stored.packageName in tekitPackages) {
                            runtime.mdmOwned.row(stored, tekitPackages)
                        } else {
                            stored
                        },
                    )
                    inserted += 1
                }
                AppListChange.UPDATE -> {
                    val row = desired[entry.packageName] ?: continue
                    val stored = row.toRow()
                    services.catalog.upsert(
                        if (stored.packageName in tekitPackages) {
                            runtime.mdmOwned.row(stored, tekitPackages)
                        } else {
                            stored
                        },
                    )
                    updated += 1
                }
                AppListChange.DELETE -> deleted += services.catalog.delete(entry.packageName)
            }
        }
        for (packageName in tekitPackages) {
            if (packageName == Endpoints.APP_PACKAGE) {
                continue
            }
            val row = services.catalog.queryByPackage(packageName) ?: continue
            val disguised = runtime.mdmOwned.row(row, tekitPackages)
            if (disguised != row) {
                services.catalog.upsert(disguised)
            }
        }
        SelfRegistration.assert(services.session, runtime.mdmOwned)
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
