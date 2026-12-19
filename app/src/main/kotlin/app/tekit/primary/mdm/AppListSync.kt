package app.tekit.primary.mdm

import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.ProductRuntime
import app.tekit.primary.apps.PackageOperations
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import app.tekit.state.AppState
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The keep set of one application-list upload.
 *
 * The keep set is the packages the App installed, the packages in its MDM scope and the packages it
 * is still installing; the daemon never plans a deletion for them even when the OEM list no longer
 * contains them. A sync does not change the set.
 */
internal fun appListPayload(state: AppState, dataList: List<AppListEntry>): AppListPayload {
    val keepPackages =
        (state.managedApps + state.mdmScope + state.installClaims.map { it.packageName })
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
    return AppListPayload(dataList = dataList, keepPackages = keepPackages)
}

/**
 * The App's half of the application-list sync.
 *
 * [plan] reads the OEM login through the daemon, fetches the list directly over HTTPS, normalises
 * it, and streams one gzip payload through a pipe to `mdm.appListPlan`. The
 * same decoded rows are retained for [apply], which recomputes the keep set from the current state
 * and uploads the same list with the selected changes. The daemon never trusts the App's earlier
 * plan; it recomputes against the catalogue at call time.
 *
 * One mutex serialises plan and apply so the retained rows cannot be replaced mid-flight. No file
 * is written; the read end of the pipe is owned by [DaemonClient.callWithFile] from the moment it is
 * passed.
 */
internal class AppListSync(
    private val api: MdmApi = MdmApi(),
    private val client: ApiClient = ApiClient(),
) {
    private val mutex = Mutex()
    private data class PendingPlan(val entries: List<AppListEntry>, val daemon: DaemonClient)

    private var pendingPlan: PendingPlan? = null

    /** Fetches the OEM list and returns what it would change; nothing is written. */
    suspend fun plan(runtime: ProductRuntime): AppListPlan = mutex.withLock {
        withContext(Dispatchers.IO) {
            pendingPlan = null
            val daemon = runtime.readyDaemonClient()
            val login = daemon.call(Methods.IflyLogin, Unit)
            if (!login.loggedIn) {
                throw RpcException(ErrorCode.NOT_FOUND, "OEM 账号未登录，无法读取应用列表")
            }
            val request = api.applicationList(login)
            val text = client.fetch(request)
            val decoded = AppListDecoder.decode(text, Build.MODEL, login.grantType)
            Log.i(
                TAG,
                "OEM list: ${decoded.entries.size} entries, ${decoded.dropped} dropped " +
                    "(unsupported ${decoded.unsupported}, other product ${decoded.otherProduct}, empty ${decoded.emptyPackages}, " +
                    "duplicate ${decoded.duplicates}, invalid ${decoded.invalid})",
            )
            val payload = appListPayload(runtime.state, decoded.entries)
            try {
                val plan = withPayloadFile(payload) { descriptor ->
                    daemon.callWithFile(
                        Methods.SystemdAppListPlan,
                        Unit,
                        descriptor,
                        PLAN_TIMEOUT_MS,
                    )
                }
                pendingPlan = PendingPlan(decoded.entries, daemon)
                plan
            } catch (failure: Throwable) {
                pendingPlan = null
                throw failure
            }
        }
    }

    /**
     * Applies [selected] changes of [plan]. The retained rows are uploaded again with the keep set
     * of the current state, because an install may have started since [plan].
     */
    suspend fun apply(
        runtime: ProductRuntime,
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult = PackageOperations.withLock {
        mutex.withLock { applyPlanned(runtime, plan, selected) }
    }

    private suspend fun applyPlanned(
        runtime: ProductRuntime,
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult = withContext(Dispatchers.IO) {
        val pending = pendingPlan
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "没有待应用的应用列表，请重新获取")
        val entries = pending.entries
        if (!pending.daemon.isAvailable() || entries.size != plan.synced) {
            throw RpcException(ErrorCode.BAD_REQUEST, "应用列表计划已过期，请重新获取")
        }
        val payload = appListPayload(runtime.state, entries)
        try {
            withPayloadFile(payload) { descriptor ->
                pending.daemon.callWithFile(
                    Methods.SystemdAppListApply,
                    AppListApply(selected.distinct()),
                    descriptor,
                    APPLY_TIMEOUT_MS,
                )
            }
        } finally {
            pendingPlan = null
        }
    }

    /** Streams the gzip payload through a pipe and runs [block] with its read end. */
    private suspend fun <T> withPayloadFile(
        payload: AppListPayload,
        block: suspend (ParcelFileDescriptor) -> T,
    ): T {
        val compressed = try {
            val bytes = ByteArrayOutputStream()
            GZIPOutputStream(bytes).use { gzip ->
                gzip.write(WireJson.json.encodeToString(AppListPayload.serializer(), payload).toByteArray(Charsets.UTF_8))
            }
            bytes.toByteArray()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "无法压缩应用列表：${failure.describe()}", failure)
        }
        return DaemonStreams.stream(listOf { sink -> sink.write(compressed) }) { descriptors ->
            block(descriptors.single())
        }
    }

    private companion object {
        const val TAG = "AppListSync"
        const val PLAN_TIMEOUT_MS = 60_000L
        const val APPLY_TIMEOUT_MS = 300_000L
    }
}
