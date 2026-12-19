package app.tekit.daemon.mdm

import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Descriptor entry points for `mdm.appListPlan` and `mdm.appListApply`. */
internal class AppListHandlers(private val sync: AppListSync) {
    constructor(runtime: DaemonRuntime) : this(
        AppListSync(
            requireAttachedMetadata = {
                val session = runtime.session
                    ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
                SelfRegistration.metadata(session)
            },
            queryAll = { runtime.mdmCatalog.queryAll() },
            upsert = { row -> runtime.mdmCatalog.upsert(row) },
            delete = { packageName -> runtime.mdmCatalog.delete(packageName) },
            mainCompanionInstalled = { runtime.mainScope.mainCompanionInstalled },
            refresh = { runtime.mdmCatalog.sendRefreshBroadcast(runtime.system) },
        ),
    )

    fun register(server: DaemonServer) {
        server.registerFile(Methods.SystemdAppListPlan) { _, files -> plan(files) }
        server.registerFile(Methods.SystemdAppListApply) { params, files -> apply(params, files) }
    }

    fun plan(files: List<ParcelFileDescriptor>): AppListPlan = sync.plan { decode(files) }

    suspend fun apply(
        params: AppListApply,
        files: List<ParcelFileDescriptor>,
    ): AppListSyncResult = sync.apply(params) { decode(files) }

    private fun decode(files: List<ParcelFileDescriptor>): AppListPayload {
        if (files.size != 1) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the application list takes exactly one file descriptor, got ${files.size}",
            )
        }
        return AppListCodec.decode(files.single())
    }
}

/**
 * Applies the selected `(package, change)` pairs against a fresh catalogue snapshot. Applies use
 * one mutex across upload, planning, individual row writes, refresh and readback. Plan only reads.
 */
internal class AppListSync(
    private val requireAttachedMetadata: () -> SelfRegistration.SelfMetadata,
    private val queryAll: () -> List<MdmRow>,
    private val upsert: (MdmRow) -> Unit,
    private val delete: (String) -> Int,
    private val mainCompanionInstalled: () -> Boolean,
    private val refresh: () -> Unit,
) {
    private val mutex = Mutex()

    fun plan(decode: () -> AppListPayload): AppListPlan {
        val metadata = requireAttachedMetadata()
        val payload = decode()
        return computePlan(queryAll(), payload, metadata)
    }

    suspend fun apply(
        params: AppListApply,
        decode: () -> AppListPayload,
    ): AppListSyncResult = mutex.withLock {
        val metadata = requireAttachedMetadata()
        val payload = decode()
        val plan = computePlan(queryAll(), payload, metadata)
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
                    upsert(row.toRow())
                    inserted += 1
                }
                AppListChange.UPDATE -> {
                    val row = desired[entry.packageName] ?: continue
                    upsert(row.toRow())
                    updated += 1
                }
                AppListChange.DELETE -> deleted += delete(entry.packageName)
            }
        }
        if (mainCompanionInstalled()) {
            SelfRegistration.write(
                metadata = metadata,
                borrow = { SelfRegistration.borrowDisplayIdentity(queryAll()) },
                upsert = upsert,
            )
        }
        refresh()
        AppListSyncResult(
            synced = plan.synced,
            inserted = inserted,
            updated = updated,
            deleted = deleted,
            rows = queryAll().size,
        )
    }

    private fun computePlan(
        current: List<MdmRow>,
        payload: AppListPayload,
        metadata: SelfRegistration.SelfMetadata,
    ): AppListPlan = AppListPlanner.compute(
        current,
        payload,
        SelfRegistration.row(metadata, SelfRegistration.borrowDisplayIdentity(current)),
    )
}
