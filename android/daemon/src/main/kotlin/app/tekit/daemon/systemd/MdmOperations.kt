package app.tekit.daemon.systemd

import app.tekit.daemon.common.Framework
import app.tekit.daemon.helper.SyncParams
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.MdmDeleteResult
import app.tekit.protocol.MdmPackages
import app.tekit.protocol.MdmWriteResult
import app.tekit.protocol.RpcException

/**
 * Writes the OEM MDM databases through the two setuid helpers. Each helper only reaches the
 * database of the package it runs as; the two-database writes are sequential and a failure of the
 * second one is reported as IO_ERROR with the completed part.
 */
internal class MdmOperations(
    private val helpers: HelperClient,
    private val rootd: RootdLink,
) {
    suspend fun upsert(app: MdmApp): MdmWriteResult {
        val storeRow = writeOne(RootdProtocol.HELPER_STORE, Endpoints.MDM_STORE_PACKAGE) { uid ->
            helpers.upsertRow(RootdProtocol.HELPER_STORE, uid, row(app, showHiding = if (app.packageName == SELF) 1 else 0))
        }
        val serviceRow = writeOne(RootdProtocol.HELPER_SERVICE, Endpoints.MDM_SERVICE_PACKAGE) { uid ->
            helpers.upsertRow(RootdProtocol.HELPER_SERVICE, uid, row(app, showHiding = if (app.packageName == SELF) 1 else 0))
        }
        return MdmWriteResult(storeRow, serviceRow)
    }

    suspend fun remove(packageName: String): MdmDeleteResult {
        val store = deleteOne(RootdProtocol.HELPER_STORE, Endpoints.MDM_STORE_PACKAGE, packageName)
        val service = deleteOne(RootdProtocol.HELPER_SERVICE, Endpoints.MDM_SERVICE_PACKAGE, packageName)
        return MdmDeleteResult(store, service)
    }

    suspend fun packages(): MdmPackages {
        val store = listPackages(RootdProtocol.HELPER_STORE, Endpoints.MDM_STORE_PACKAGE)
        val service = listPackages(RootdProtocol.HELPER_SERVICE, Endpoints.MDM_SERVICE_PACKAGE)
        return MdmPackages(store.filter { it in service })
    }

    /** `mdmservice.APP_INFO` rows, used by the App's offline application list. */
    suspend fun rows(): List<MdmAppRow> {
        val uid = uidOf(Endpoints.MDM_SERVICE_PACKAGE)
        return helpers.listRows(RootdProtocol.HELPER_SERVICE, uid)
    }

    suspend fun hideSelf() {
        val uid = uidOf(Endpoints.MDM_STORE_PACKAGE)
        try {
            helpers.hidePackage(RootdProtocol.HELPER_STORE, uid, SELF)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
        }
    }

    suspend fun replaceStore(rows: List<MdmAppRow>): Int {
        val uid = uidOf(Endpoints.MDM_STORE_PACKAGE)
        return helpers.replaceAll(RootdProtocol.HELPER_STORE, uid, rows)
    }

    suspend fun syncService(deleteIds: List<Long>, insertRows: List<MdmAppRow>, ensureRow: MdmAppRow?): SyncReply {
        val uid = uidOf(Endpoints.MDM_SERVICE_PACKAGE)
        return helpers.sync(
            RootdProtocol.HELPER_SERVICE,
            uid,
            SyncParams(deleteIds = deleteIds, insertRows = insertRows, ensureRow = ensureRow),
        )
    }

    suspend fun setAssistant() {
        rootd.withClient { it.settingsPutSecure("assistant", Endpoints.ASSISTANT_COMPONENT) }
    }

    suspend fun writeSelfRow(row: MdmAppRow) {
        val storeUid = uidOf(Endpoints.MDM_STORE_PACKAGE)
        helpers.upsertRow(RootdProtocol.HELPER_STORE, storeUid, row)
        val serviceUid = uidOf(Endpoints.MDM_SERVICE_PACKAGE)
        helpers.upsertRow(RootdProtocol.HELPER_SERVICE, serviceUid, row)
    }

    fun selfRow(app: MdmApp): MdmAppRow = row(app, showHiding = 1)

    private fun row(app: MdmApp, showHiding: Int): MdmAppRow = MdmAppRow(
        appId = app.appId,
        name = app.name,
        iconUrl = "",
        packageName = app.packageName,
        downloadUrl = app.downloadUrl,
        androidSignature = app.signature,
        md5 = app.md5,
        size = app.size,
        versionCode = app.versionCode,
        versionName = app.versionName,
        rating = app.rating.toDouble(),
        showHiding = showHiding,
        source = 0,
    )

    private suspend fun writeOne(
        role: Int,
        packageName: String,
        write: suspend (Int) -> Long,
    ): Long {
        val uid = uidOf(packageName)
        return try {
            write(uid)
        } catch (failure: RpcException) {
            throw failure
        }
    }

    private suspend fun deleteOne(role: Int, packageName: String, target: String): Int {
        val uid = uidOf(packageName)
        return helpers.removePackage(role, uid, target)
    }

    private suspend fun listPackages(role: Int, packageName: String): List<String> {
        val uid = uidOf(packageName)
        return helpers.listPackages(role, uid)
    }

    private fun uidOf(packageName: String): Int = try {
        Framework.packageUid(packageName, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "$packageName is not installed", failure)
    }

    private companion object {
        const val SELF = Endpoints.APP_PACKAGE
    }
}
