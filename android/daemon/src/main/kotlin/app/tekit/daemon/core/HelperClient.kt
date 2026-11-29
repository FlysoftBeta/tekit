package app.tekit.daemon.core

import app.tekit.daemon.common.Framework
import app.tekit.daemon.helper.HelperWire
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LauncherAppRow
import app.tekit.protocol.LauncherEnsureResult
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Typesafe client for one native database helper. The helper is the tekrootd binary itself, forked
 * and setuid'ed to the owning package's UID; rootd forwards opaque frames between the two.
 */
internal class HelperClient(private val rootd: RootdLink) {
    private val nextId = AtomicInteger(1)
    private val launcherProcess = RootdClient.helperRole(RootdProtocol.HELPER_LAUNCHER).processName

    suspend fun listRows(database: MdmDatabase): List<MdmAppRow> = call(
        role = database.role,
        packageName = database.packageName,
        processName = database.processName(),
        op = HelperWire.OP_LIST_ROWS,
        body = HelperWire.listRowsBody(),
    ) { body -> HelperWire.parseRows(body) }

    suspend fun sync(database: MdmDatabase, plan: SyncPlan): SyncReply = call(
        role = database.role,
        packageName = database.packageName,
        processName = database.processName(),
        op = HelperWire.OP_SYNC,
        body = HelperWire.syncBody(plan.toParams()),
    ) { body -> HelperWire.parseSyncReply(body) }

    suspend fun hidePackage(database: MdmDatabase, packageName: String): Int = call(
        role = database.role,
        packageName = database.packageName,
        processName = database.processName(),
        op = HelperWire.OP_HIDE_PACKAGE,
        body = HelperWire.hideBody(packageName),
    ) { body -> HelperWire.parseHideReply(body) }

    suspend fun launcherEnsure(userId: String, apps: List<LauncherAppRow>): LauncherEnsureResult = call(
        role = RootdProtocol.HELPER_LAUNCHER,
        packageName = Endpoints.LAUNCHER_PACKAGE,
        processName = launcherProcess,
        op = HelperWire.OP_LAUNCHER_ENSURE,
        body = HelperWire.launcherEnsureBody(userId, apps),
    ) { body -> HelperWire.parseLauncherEnsureReply(body) }

    suspend fun launcherRemove(packageName: String): Int = call(
        role = RootdProtocol.HELPER_LAUNCHER,
        packageName = Endpoints.LAUNCHER_PACKAGE,
        processName = launcherProcess,
        op = HelperWire.OP_LAUNCHER_REMOVE,
        body = HelperWire.launcherRemoveBody(packageName),
    ) { body -> HelperWire.parseLauncherRemoveReply(body) }

    private suspend fun <R> call(
        role: Int,
        packageName: String,
        processName: String,
        op: Int,
        body: ByteArray,
        decode: (ByteArray) -> R,
    ): R {
        val uid = uidOf(packageName)
        val opened = try {
            rootd.withClient { it.openHelper(role, uid) }
        } catch (failure: RpcException) {
            throw unavailable(role, processName, failure)
        }
        if (opened.uid != uid) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "helper $processName runs as uid ${opened.uid}, expected $uid",
            )
        }
        val id = nextId.getAndIncrement()
        val replyBytes = rootd.withClient { it.forward(role, HelperWire.encodeRequest(id, op, body)) }
        // An error frame surfaces as the helper's RpcException; anything malformed is PROTOCOL.
        return try {
            val reply = HelperWire.decodeReply(replyBytes)
            if (reply.id != id) {
                throw RpcException(ErrorCode.PROTOCOL, "helper $processName answered request ${reply.id}")
            }
            decode(reply.body)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.PROTOCOL, "helper $processName reply is truncated", failure)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "helper $processName reply is invalid", failure)
        }
    }

    private fun uidOf(packageName: String): Int = try {
        Framework.packageUid(packageName, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "$packageName is not installed", failure)
    }

    private fun unavailable(role: Int, processName: String, failure: RpcException): RpcException =
        if (failure.code == ErrorCode.UNAVAILABLE || failure.code == ErrorCode.NOT_FOUND) {
            RpcException(
                ErrorCode.UNAVAILABLE,
                "${helperKind(role)} helper $processName is unavailable: ${failure.message}",
                failure,
            )
        } else {
            failure
        }

    private fun helperKind(role: Int): String =
        if (role == RootdProtocol.HELPER_LAUNCHER) "launcher" else "MDM"

    private fun MdmDatabase.processName(): String = RootdClient.helperRole(role).processName
}
