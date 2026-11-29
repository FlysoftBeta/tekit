package app.tekit.daemon.core

import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListDatabase
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.AppListUploadBegin
import app.tekit.protocol.AppListUploadChunk
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.UploadLimits
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Applies the App's normalised `queryApplicationByConditionV7` list to both OEM databases.
 *
 * The payload is uploaded through the write-only file helper in chunks, read back and validated;
 * `plan` returns the changes for review without writing. `apply` recomputes one incremental plan
 * per database against the rows as they are then, keeps only the selected changes and writes each
 * plan in one SQLite transaction. The two databases are still not atomic, so a failure of the
 * second write is IO_ERROR and the retry is idempotent.
 */
internal class AppListSync(
    private val rootd: RootdLink,
    private val mdm: MdmOperations,
    private val system: SystemContext,
) {
    private sealed interface Session {
        class Uploading(val compressedSize: Int) : Session {
            var received: Long = 0
            var nextIndex: Int = 0
        }

        class Planned(val rows: List<MdmAppRow>, val keepPackages: Set<String>) : Session
    }

    private val mutex = Mutex()
    private var session: Session? = null

    /** Starts an upload; an unfinished upload or an unapplied plan (the App gave up on it) is discarded. */
    suspend fun begin(params: AppListUploadBegin) = mutex.withLock {
        if (session != null) {
            android.util.Log.w(TAG, "discarding an unfinished application list session")
            session = null
        }
        if (params.compressedSize !in 1..AppListCodec.MAX_COMPRESSED_BYTES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "compressed size ${params.compressedSize} is outside 1..${AppListCodec.MAX_COMPRESSED_BYTES}",
            )
        }
        removeTemporaryFile()
        session = Session.Uploading(params.compressedSize)
    }

    suspend fun chunk(params: AppListUploadChunk) = mutex.withLock {
        val active = session as? Session.Uploading
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "no application list upload is in progress")
        if (params.index != active.nextIndex) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "chunk ${params.index} arrived, expected ${active.nextIndex}",
            )
        }
        val data = try {
            Base64.getDecoder().decode(params.base64)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "chunk ${params.index} is not valid base64", failure)
        }
        if (data.isEmpty() || data.size > UploadLimits.MAX_CHUNK_BYTES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "chunk ${params.index} is ${data.size} bytes, expected 1..${UploadLimits.MAX_CHUNK_BYTES}",
            )
        }
        if (active.received + data.size > active.compressedSize) {
            throw RpcException(ErrorCode.BAD_REQUEST, "chunk ${params.index} exceeds the declared size")
        }
        rootd.withClient { client ->
            client.fileWrite(
                path = Endpoints.APP_LIST_TMP_PATH,
                offset = active.received,
                truncate = active.received == 0L,
                data = data,
            )
        }
        active.received += data.size
        active.nextIndex += 1
    }

    /** Finishes the upload and returns the changes it would make; nothing is written. */
    suspend fun plan(): AppListPlan = mutex.withLock {
        val active = session as? Session.Uploading
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "no application list upload is in progress")
        session = null
        val planned = try {
            readUpload(active)
        } finally {
            removeTemporaryFile()
        }
        val entries = AppListPreview.entries(databasePlans(planned))
        session = planned
        AppListPlan(synced = planned.rows.size, entries = entries)
    }

    /** Applies the selected changes of the pending plan; the plan is consumed whatever the outcome. */
    suspend fun apply(params: AppListApply): AppListSyncResult = mutex.withLock {
        val planned = session as? Session.Planned
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "no application list plan is pending")
        session = null
        val selected = params.selected.toSet()
        val (store, service) = databasePlans(planned).map { it.plan.only(selected) }
        val (storeReply, serviceReply) = mdm.syncBoth(store, service)
        system.sendRefreshDataBroadcast()
        AppListSyncResult(
            synced = planned.rows.size,
            inserted = storeReply.inserted + serviceReply.inserted,
            updated = storeReply.updated + serviceReply.updated,
            deleted = storeReply.deleted + serviceReply.deleted,
            storeRows = storeReply.total,
            serviceRows = serviceReply.total,
        )
    }

    private suspend fun readUpload(active: Session.Uploading): Session.Planned {
        if (active.received != active.compressedSize.toLong()) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "uploaded ${active.received} of ${active.compressedSize} bytes; the upload is incomplete",
            )
        }
        val compressed = rootd.withClient { it.fileRead(Endpoints.APP_LIST_TMP_PATH) }
        if (compressed.size != active.compressedSize) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the uploaded file is ${compressed.size} bytes, expected ${active.compressedSize}",
            )
        }
        val decoded = AppListCodec.decode(compressed)
        val rows = decoded.rows.filter { it.packageName != Endpoints.APP_PACKAGE }
        return Session.Planned(rows, decoded.keepPackages)
    }

    /** The store and service plans, in that order, against the rows the databases have now. */
    private suspend fun databasePlans(planned: Session.Planned): List<DatabasePlan> {
        val store = mdm.rows(MdmDatabase.STORE)
        val service = mdm.rows(MdmDatabase.SERVICE)
        return listOf(
            // tekit's own row belongs to the service database, so the store plan only deletes a
            // leftover store row instead of re-asserting it.
            DatabasePlan(
                AppListDatabase.STORE,
                store,
                SyncPlan.compute(store, planned.rows, keepPackages = planned.keepPackages),
            ),
            DatabasePlan(
                AppListDatabase.SERVICE,
                service,
                SyncPlan.compute(
                    service,
                    planned.rows,
                    ensureRow = SelfRecord.row(Release.manifestOrThrow()),
                    keepPackages = planned.keepPackages,
                ),
            ),
        )
    }

    private suspend fun removeTemporaryFile() {
        try {
            rootd.withClient { client ->
                try {
                    client.remove(Endpoints.APP_LIST_TMP_PATH, recursive = false)
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.NOT_FOUND) throw failure
                }
            }
        } catch (failure: RpcException) {
            // Best effort: a stale upload file is overwritten by the next begin.
            android.util.Log.w(TAG, "could not remove ${Endpoints.APP_LIST_TMP_PATH}: ${failure.message}")
        }
    }

    private companion object {
        const val TAG = "teksystemd-applist"
    }
}
