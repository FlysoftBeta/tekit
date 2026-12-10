package app.tekit.daemon.core

import app.tekit.daemon.common.Framework
import app.tekit.daemon.helper.HelperWire
import app.tekit.daemon.helper.SyncParams
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Typesafe client for one native database helper. The helper is the tekrootd binary itself, forked
 * and setuid'ed to the owning package's UID; rootd forwards opaque frames between the two.
 */
internal class HelperClient(private val rootd: RootdLink) {
    private val nextId = AtomicInteger(1)

    suspend fun listRows(database: MdmDatabase): List<MdmAppRow> = call(
        database = database,
        op = HelperWire.OP_LIST_ROWS,
        body = HelperWire.listRowsBody(),
    ) { body -> HelperWire.parseRows(body) }

    suspend fun sync(database: MdmDatabase, plan: SyncPlan): SyncReply = call(
        database = database,
        op = HelperWire.OP_SYNC,
        body = HelperWire.syncBody(
            SyncParams(
                deletePackages = plan.deletePackages,
                updateRows = plan.updateRows,
                insertRows = plan.insertRows,
                ensureRow = plan.ensureRow,
                hidePackages = emptyList(),
                unhidePackages = emptyList(),
            ),
        ),
    ) { body -> HelperWire.parseSyncReply(body) }

    private suspend fun <R> call(
        database: MdmDatabase,
        op: Int,
        body: ByteArray,
        decode: (ByteArray) -> R,
    ): R {
        val processName = database.processName()
        val uid = uidOf(database.packageName)
        val id = nextId.getAndIncrement()
        // One client for both requests: a helper opened on one tekrootd link is unknown to the
        // tekrootd behind the next one.
        val replyBytes = rootd.withClient { client ->
            val opened = try {
                client.openHelper(database.role, uid)
            } catch (failure: RpcException) {
                throw unavailable(processName, failure)
            }
            if (opened.uid != uid) {
                throw RpcException(
                    ErrorCode.PROTOCOL,
                    "helper $processName runs as uid ${opened.uid}, expected $uid",
                )
            }
            client.forward(database.role, HelperWire.encodeRequest(id, op, body))
        }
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

    private fun unavailable(processName: String, failure: RpcException): RpcException =
        if (failure.code == ErrorCode.UNAVAILABLE || failure.code == ErrorCode.NOT_FOUND) {
            RpcException(
                ErrorCode.UNAVAILABLE,
                "MDM helper $processName is unavailable: ${failure.describe()}",
                failure,
            )
        } else {
            failure
        }

    private fun MdmDatabase.processName(): String = RootdClient.helperRole(role).processName
}
