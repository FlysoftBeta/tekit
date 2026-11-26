package app.tekit.daemon.systemd

import app.tekit.daemon.common.Framework
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Applies the App's normalised `queryApplicationByConditionV7` list to both OEM databases.
 *
 * The service database follows the OEM `AppInfoDbSync` semantics: rows whose values did not change
 * are kept, changed or new rows are replaced, rows missing from the new list are deleted, and all of
 * it happens in one SQLite transaction. tekit's own row is always re-asserted and never deleted.
 * The store database is a full replacement, matching what the OEM store client does on every sync.
 */
internal class AppListSync(
    private val store: BootstrapStore,
    private val mdm: MdmOperations,
    private val rootd: RootdLink,
    private val system: SystemContext,
) {
    suspend fun sync(payloadPath: String): AppListSyncResult = withContext(Dispatchers.IO) {
        val config = store.readConfig()
            ?: throw RpcException(ErrorCode.NOT_FOUND, "this device was not bootstrapped")
        val appUid = Framework.packageUid(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
        val bytes = rootd.withClient { it.readFileAsUid(appUid, payloadPath) }
        if (bytes.size > MAX_PAYLOAD_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "app list payload is ${bytes.size} bytes, limit is $MAX_PAYLOAD_BYTES")
        }
        val payload = try {
            WireJson.json.decodeFromString(AppListPayload.serializer(), bytes.toString(Charsets.UTF_8))
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid app list payload: ${failure.message}", failure)
        }
        if (payload.dataList.size > MAX_ENTRIES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "app list has ${payload.dataList.size} entries, limit is $MAX_ENTRIES")
        }
        val entries = payload.dataList.mapIndexed { index, entry ->
            if (entry.packageName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "app list entry $index has no package name")
            }
            entry.toRow()
        }
        if (entries.map { it.packageName }.toSet().size != entries.size) {
            throw RpcException(ErrorCode.BAD_REQUEST, "app list contains duplicate package names")
        }
        val self = mdm.selfRow(config.selfApp)
        val newRows = entries.filter { it.packageName != Endpoints.APP_PACKAGE }

        val current = mdm.rows()
        val deleteIds = mutableListOf<Long>()
        val insertRows = mutableListOf<MdmAppRow>()
        for (row in current) {
            if (row.packageName == Endpoints.APP_PACKAGE) continue
            val target = newRows.firstOrNull { it.packageName == row.packageName }
            if (target == null || !sameValues(row, target)) {
                if (row.id > 0) deleteIds += row.id
            }
        }
        for (row in newRows) {
            val existing = current.firstOrNull { it.packageName == row.packageName }
            if (existing == null || !sameValues(existing, row)) {
                insertRows += row.copy(id = 0)
            }
        }

        val service = mdm.syncService(deleteIds, insertRows, self)
        val storeRows = mdm.replaceStore(newRows + self)
        system.sendRefreshDataBroadcast()
        AppListSyncResult(
            synced = newRows.size,
            inserted = service.inserted,
            deleted = service.deleted,
            storeRows = storeRows,
            serviceRows = service.total,
        )
    }

    private fun sameValues(left: MdmAppRow, right: MdmAppRow): Boolean =
        left.appId == right.appId &&
            left.name == right.name &&
            left.iconUrl == right.iconUrl &&
            left.packageName == right.packageName &&
            left.downloadUrl == right.downloadUrl &&
            left.androidSignature == right.androidSignature &&
            left.md5 == right.md5 &&
            left.size == right.size &&
            left.versionCode == right.versionCode &&
            left.versionName == right.versionName &&
            left.rating == right.rating &&
            left.showHiding == right.showHiding &&
            left.source == right.source

    private companion object {
        const val MAX_PAYLOAD_BYTES = 8 shl 20
        const val MAX_ENTRIES = 5_000
    }
}
