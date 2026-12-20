package app.tekit.primary.mdm

import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryState
import app.tekit.primary.apps.PackageOperations
import app.tekit.primary.apps.outsideAppPackages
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
import kotlinx.coroutines.CancellationException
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
    val keepPackages = state.outsideAppPackages()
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
 * One mutex serialises plan and apply so the retained rows cannot be replaced mid-flight.
 * [DaemonClient.callWithFile] takes ownership of the payload pipe's read end.
 */
internal class PrimaryAppList(
    private val record: PrimaryState,
    private val readyDaemonClient: () -> DaemonClient,
    private val publish: (message: String, error: String?) -> Unit,
) {
    private val mutex = Mutex()
    private val api = MdmApi()
    private val client = ApiClient()

    internal class PendingPlan(private val plan: AppListPlan, val entries: List<AppListEntry>, val daemon: DaemonClient) {
        // The review holds the exact plan it received, even if a later fetch yields identical changes.
        fun matches(review: AppListPlan): Boolean = plan === review && entries.size == review.synced
    }

    private var pendingPlan: PendingPlan? = null

    /** Fetches the OEM list and returns the proposed catalogue changes. */
    suspend fun plan(): AppListPlan =
        try {
            val plan = fetchPlan()
            publish("应用列表：${plan.synced} 条，待变更 ${plan.entries.size} 项", null)
            plan
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            throw failAppList("读取应用列表失败", failure)
        }

    private suspend fun fetchPlan(): AppListPlan = mutex.withLock {
        withContext(Dispatchers.IO) {
            pendingPlan = null
            val daemon = readyDaemonClient()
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
            val payload = appListPayload(record.state, decoded.entries)
            val plan = withPayloadFile(payload) { descriptor ->
                daemon.callWithFile(
                    Methods.SystemdAppListPlan,
                    Unit,
                    descriptor,
                    PLAN_TIMEOUT_MS,
                )
            }
            pendingPlan = PendingPlan(plan, decoded.entries, daemon)
            plan
        }
    }

    /**
     * Applies [selected] changes of [plan]. The retained rows are uploaded again with the keep set
     * of the current state, because an install may have started since [plan].
     */
    suspend fun apply(
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult =
        try {
            val result = PackageOperations.withLock {
                mutex.withLock { applyPlanned(plan, selected) }
            }
            publish(
                "应用列表已更新：新增 ${result.inserted}、更新 ${result.updated}、" +
                    "删除 ${result.deleted}，目录共 ${result.rows} 行",
                null,
            )
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            throw failAppList("更新系统应用失败", failure)
        }

    private suspend fun applyPlanned(
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult = withContext(Dispatchers.IO) {
        val pending = pendingPlan
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "没有待应用的应用列表，请重新获取")
        if (!pending.matches(plan) || !pending.daemon.isAvailable()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "应用列表计划已过期，请重新获取")
        }
        val payload = appListPayload(record.state, pending.entries)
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

    /** Saves the trimmed, sorted set of nonempty blocklist packages on the caller's I/O thread. */
    suspend fun updateBlocklist(packages: Set<String>) {
        val normalized = packages
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .sorted()
        record.persist { it.copy(appListBlocklist = normalized) }
    }

    private fun failAppList(prefix: String, failure: Exception): RpcException {
        val error = failure as? RpcException ?: RpcException(ErrorCode.INTERNAL, failure.describe(), failure)
        val message = "$prefix：${error.describe()}"
        publish(message, message)
        return error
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
        const val TAG = "PrimaryAppList"
        const val PLAN_TIMEOUT_MS = 60_000L
        const val APPLY_TIMEOUT_MS = 300_000L
    }
}
