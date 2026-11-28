package app.tekit.daemon.core

import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.AppListUploadBegin
import app.tekit.protocol.AppListUploadChunk
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Applies the App's normalised `queryApplicationByConditionV7` list to both OEM databases.
 *
 * The payload is uploaded through the write-only file helper in chunks, read back, validated and
 * turned into one incremental plan per database. Each plan is written in one SQLite transaction;
 * the two databases are still not atomic, so a failure of the second write is IO_ERROR and the
 * retry is idempotent.
 */
internal class AppListSync(
    private val rootd: RootdLink,
    private val mdm: MdmOperations,
    private val system: SystemContext,
) {
    private data class Upload(val compressedSize: Int, var received: Long = 0, var nextIndex: Int = 0)

    private val mutex = Mutex()
    private var upload: Upload? = null

    suspend fun begin(params: AppListUploadBegin) = mutex.withLock {
        if (upload != null) {
            throw RpcException(ErrorCode.BAD_REQUEST, "an application list upload is already in progress")
        }
        if (params.compressedSize !in 1..AppListCodec.MAX_COMPRESSED_BYTES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "compressed size ${params.compressedSize} is outside 1..${AppListCodec.MAX_COMPRESSED_BYTES}",
            )
        }
        removeTemporaryFile()
        upload = Upload(params.compressedSize)
    }

    suspend fun chunk(params: AppListUploadChunk) = mutex.withLock {
        val active = upload ?: throw RpcException(ErrorCode.BAD_REQUEST, "no application list upload is in progress")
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
        if (data.isEmpty() || data.size > AppListCodec.MAX_CHUNK_BYTES) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "chunk ${params.index} is ${data.size} bytes, expected 1..${AppListCodec.MAX_CHUNK_BYTES}",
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

    suspend fun commit(): AppListSyncResult = mutex.withLock {
        val active = upload ?: throw RpcException(ErrorCode.BAD_REQUEST, "no application list upload is in progress")
        try {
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
            val rows = AppListCodec.decode(compressed).filter { it.packageName != Endpoints.APP_PACKAGE }
            applyRows(rows)
        } finally {
            upload = null
            try {
                removeTemporaryFile()
            } catch (failure: RpcException) {
                // The upload is already discarded; a stale temporary file is removed on the next begin.
            }
        }
    }

    private suspend fun applyRows(rows: List<MdmAppRow>): AppListSyncResult {
        val manifest = Release.manifestOrThrow()
        val currentStore = mdm.rows(MdmDatabase.STORE)
        val currentService = mdm.rows(MdmDatabase.SERVICE)
        val selfStore = SelfRecord.forRefresh(manifest, currentStore.firstOrNull { it.packageName == Endpoints.APP_PACKAGE })
        val selfService = SelfRecord.forRefresh(
            manifest,
            currentService.firstOrNull { it.packageName == Endpoints.APP_PACKAGE },
        )
        val storePlan = SyncPlan.compute(currentStore, rows, selfStore)
        val servicePlan = SyncPlan.compute(currentService, rows, selfService)
        val (store, service) = mdm.syncBoth(storePlan, servicePlan)
        system.sendRefreshDataBroadcast()
        return AppListSyncResult(
            synced = rows.size,
            inserted = store.inserted + service.inserted,
            updated = store.updated + service.updated,
            deleted = store.deleted + service.deleted,
            storeRows = store.total,
            serviceRows = service.total,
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
