package app.tekit.daemon.core

import app.tekit.daemon.common.Framework
import app.tekit.daemon.helper.HelperWire
import app.tekit.daemon.helper.HideReply
import app.tekit.daemon.helper.PackageParams
import app.tekit.daemon.helper.RowsReply
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement

/**
 * Typesafe client for one MDM database helper. The helper is a JVM process running as the OEM
 * package's UID; tekrootd forwards opaque frames between the two.
 */
internal class HelperClient(private val rootd: RootdLink) {
    private val nextId = AtomicInteger(1)

    suspend fun listRows(database: MdmDatabase): List<MdmAppRow> =
        call(database, OP_LIST_ROWS, null, RowsReply.serializer()).rows

    suspend fun sync(database: MdmDatabase, plan: SyncPlan): SyncReply = call(
        database,
        OP_SYNC,
        WireJson.json.encodeToJsonElement(app.tekit.daemon.helper.SyncParams.serializer(), plan.toParams()),
        SyncReply.serializer(),
    )

    suspend fun hidePackage(database: MdmDatabase, packageName: String): Int = call(
        database,
        OP_HIDE_PACKAGE,
        WireJson.json.encodeToJsonElement(PackageParams.serializer(), PackageParams(packageName)),
        HideReply.serializer(),
    ).updated

    private suspend fun <R> call(
        database: MdmDatabase,
        op: String,
        params: JsonElement?,
        resultSerializer: KSerializer<R>,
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
        val request = HelperWire.Request(nextId.getAndIncrement(), op, params)
        val replyBytes = rootd.withClient { it.forward(database.role, HelperWire.encodeFrame(request)) }
        val reply = try {
            HelperWire.decodeFrame(replyBytes)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "helper ${database.processName()} reply is invalid", failure)
        }
        if (reply.id != request.id) {
            throw RpcException(ErrorCode.PROTOCOL, "helper ${database.processName()} answered request ${reply.id}")
        }
        if (!reply.ok) {
            throw RpcException(codeOf(reply.code), reply.message ?: "helper $op failed")
        }
        val element = reply.result ?: throw RpcException(
            ErrorCode.PROTOCOL,
            "helper ${database.processName()} returned no result for $op",
        )
        return WireJson.json.decodeFromJsonElement(resultSerializer, element)
    }

    private fun uidOf(database: MdmDatabase): Int = try {
        Framework.packageUid(database.packageName, app.tekit.protocol.Endpoints.USER_ID)
    } catch (failure: RpcException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "${database.packageName} is not installed", failure)
    }

    private fun unavailable(database: MdmDatabase, failure: RpcException): RpcException =
        if (failure.code == ErrorCode.UNAVAILABLE || failure.code == ErrorCode.NOT_FOUND) {
            RpcException(ErrorCode.UNAVAILABLE, "MDM helper ${database.processName()} is unavailable: ${failure.message}", failure)
        } else {
            failure
        }

    private fun codeOf(value: String?): ErrorCode =
        ErrorCode.entries.firstOrNull { it.name.lowercase() == value } ?: ErrorCode.INTERNAL

    private fun MdmDatabase.processName(): String = RootdClient.helperRole(role).processName

    private companion object {
        const val OP_LIST_ROWS = "listRows"
        const val OP_SYNC = "sync"
        const val OP_HIDE_PACKAGE = "hidePackage"
    }
}
