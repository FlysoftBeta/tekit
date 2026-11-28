package app.tekit.daemon.core

import app.tekit.daemon.common.Framework
import app.tekit.daemon.helper.HelperWire
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Typesafe client for one native MDM database helper. The helper is the tekrootd binary itself,
 * forked and setuid'ed to the OEM package's UID; rootd forwards opaque frames between the two.
 */
internal class HelperClient(private val rootd: RootdLink) {
    private val nextId = AtomicInteger(1)

    suspend fun listRows(database: MdmDatabase): List<MdmAppRow> =
        call(database, HelperWire.OP_LIST_ROWS, HelperWire.listRowsBody()) { body ->
            HelperWire.parseRows(body)
        }

    suspend fun sync(database: MdmDatabase, plan: SyncPlan): SyncReply =
        call(database, HelperWire.OP_SYNC, HelperWire.syncBody(plan.toParams())) { body ->
            HelperWire.parseSyncReply(body)
        }

    suspend fun hidePackage(database: MdmDatabase, packageName: String): Int =
        call(database, HelperWire.OP_HIDE_PACKAGE, HelperWire.hideBody(packageName)) { body ->
            HelperWire.parseHideReply(body)
        }

    private suspend fun <R> call(
        database: MdmDatabase,
        op: Int,
        body: ByteArray,
        decode: (ByteArray) -> R,
    ): R {
        val uid = uidOf(database)
        val opened = try {
            rootd.withClient { it.openHelper(database.role, uid) }
        } catch (failure: RpcException) {
            throw unavailable(database, failure)
        }
        if (opened.uid != uid) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "helper ${database.processName()} runs as uid ${opened.uid}, expected $uid",
            )
        }
        val id = nextId.getAndIncrement()
        val replyBytes = rootd.withClient { it.forward(database.role, HelperWire.encodeRequest(id, op, body)) }
        // An error frame surfaces as the helper's RpcException; anything malformed is PROTOCOL.
        return try {
            val reply = HelperWire.decodeReply(replyBytes)
            if (reply.id != id) {
                throw RpcException(ErrorCode.PROTOCOL, "helper ${database.processName()} answered request ${reply.id}")
            }
            decode(reply.body)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.PROTOCOL, "helper ${database.processName()} reply is truncated", failure)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "helper ${database.processName()} reply is invalid", failure)
        }
    }

    private fun uidOf(database: MdmDatabase): Int = try {
        Framework.packageUid(database.packageName, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "${database.packageName} is not installed", failure)
    }

    private fun unavailable(database: MdmDatabase, failure: RpcException): RpcException =
        if (failure.code == ErrorCode.UNAVAILABLE || failure.code == ErrorCode.NOT_FOUND) {
            RpcException(ErrorCode.UNAVAILABLE, "MDM helper ${database.processName()} is unavailable: ${failure.message}", failure)
        } else {
            failure
        }

    private fun MdmDatabase.processName(): String = RootdClient.helperRole(role).processName
}
