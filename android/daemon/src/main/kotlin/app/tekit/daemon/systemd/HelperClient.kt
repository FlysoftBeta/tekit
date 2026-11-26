package app.tekit.daemon.systemd

import app.tekit.daemon.helper.DeletedReply
import app.tekit.daemon.helper.HelperWire
import app.tekit.daemon.helper.HideReply
import app.tekit.daemon.helper.PackageParams
import app.tekit.daemon.helper.PackagesReply
import app.tekit.daemon.helper.PingParams
import app.tekit.daemon.helper.PingReply
import app.tekit.daemon.helper.ReplaceParams
import app.tekit.daemon.helper.ReplaceReply
import app.tekit.daemon.helper.RowIdReply
import app.tekit.daemon.helper.RowParams
import app.tekit.daemon.helper.RowsReply
import app.tekit.daemon.helper.SyncParams
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HelperStatus
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * Typesafe client for one MDM database helper. The helper is a JVM process running as the OEM
 * package's UID; tekrootd forwards opaque frames between the two.
 */
internal class HelperClient(
    private val rootd: RootdLink,
) {
    private val nextId = java.util.concurrent.atomic.AtomicInteger(1)

    suspend fun ping(role: Int, uid: Int): PingReply = call(role, uid, "ping", encode(PingParams.serializer(), PingParams()), PingReply.serializer())

    suspend fun upsertRow(role: Int, uid: Int, row: MdmAppRow): Long =
        call(role, uid, "upsertRow", encode(RowParams.serializer(), RowParams(row)), RowIdReply.serializer()).rowId

    suspend fun removePackage(role: Int, uid: Int, packageName: String): Int =
        call(
            role,
            uid,
            "removePackage",
            encode(PackageParams.serializer(), PackageParams(packageName)),
            DeletedReply.serializer(),
        ).deleted

    suspend fun listPackages(role: Int, uid: Int): List<String> =
        call(role, uid, "listPackages", JsonNull, PackagesReply.serializer()).packages

    suspend fun listRows(role: Int, uid: Int): List<MdmAppRow> =
        call(role, uid, "listRows", JsonNull, RowsReply.serializer()).rows

    suspend fun replaceAll(role: Int, uid: Int, rows: List<MdmAppRow>): Int =
        call(
            role,
            uid,
            "replaceAll",
            encode(ReplaceParams.serializer(), ReplaceParams(rows)),
            ReplaceReply.serializer(),
        ).rows

    suspend fun hidePackage(role: Int, uid: Int, packageName: String): Int =
        call(
            role,
            uid,
            "hidePackage",
            encode(PackageParams.serializer(), PackageParams(packageName)),
            HideReply.serializer(),
        ).updated

    suspend fun sync(role: Int, uid: Int, params: SyncParams): SyncReply =
        call(role, uid, "sync", encode(SyncParams.serializer(), params), SyncReply.serializer())

    suspend fun open(role: Int, uid: Int): HelperStatus = rootd.withClient { it.openHelper(role, uid) }

    private suspend fun <R> call(
        role: Int,
        uid: Int,
        op: String,
        params: JsonElement,
        resultSerializer: KSerializer<R>,
    ): R {
        val opened = rootd.withClient { client ->
            try {
                client.openHelper(role, uid)
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.UNAVAILABLE || failure.code == ErrorCode.NOT_FOUND) {
                    throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        "MDM helper ${RootdClient.helperRole(role).processName} is unavailable: ${failure.message}",
                        failure,
                    )
                }
                throw failure
            }
        }
        if (opened.uid != uid) {
            throw RpcException(ErrorCode.PROTOCOL, "helper runs as uid ${opened.uid}, expected $uid")
        }
        val request = HelperWire.Request(nextId.getAndIncrement(), op, params)
        val replyBytes = rootd.withClient { it.forward(role, HelperWire.encodeFrame(request)) }
        val reply = HelperWire.decodeFrame(replyBytes)
        if (!reply.ok) {
            throw RpcException(codeOf(reply.code), reply.message ?: "helper $op failed")
        }
        val element = reply.result ?: throw RpcException(ErrorCode.PROTOCOL, "helper $op returned no result")
        return WireJson.json.decodeFromJsonElement(resultSerializer, element)
    }

    private fun codeOf(value: String?): ErrorCode =
        ErrorCode.entries.firstOrNull { it.name.lowercase() == value } ?: ErrorCode.INTERNAL

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
        WireJson.json.encodeToJsonElement(serializer, value)
}
