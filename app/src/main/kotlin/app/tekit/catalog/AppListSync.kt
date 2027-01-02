package app.tekit.catalog

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.ProductRuntime
import app.tekit.network.ApiClient
import app.tekit.network.MdmApi
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListChange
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
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The keep set of one application-list upload.
 *
 * The keep set protects App-owned rows and gives blocklist enforcement sole control over blocked
 * rows. Blocked packages are also filtered from the OEM entries sent for planning and applying.
 */
internal fun appListPayload(state: AppState, dataList: List<AppListEntry>): AppListPayload {
    val keepPackages =
        (state.managedApps + state.mdmScope + state.installClaims.map { it.packageName } + state.blockedSystemApps)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
    val blocked = state.blockedSystemApps.toHashSet()
    return AppListPayload(
        dataList = dataList.filterNot { it.packageName in blocked },
        keepPackages = keepPackages,
    )
}

/**
 * The App's half of the application-list sync.
 *
 * [plan] reads the OEM login through the daemon, fetches the list directly over HTTPS, normalises
 * it, writes one gzip payload to a cache file and offers its descriptor to `mdm.appListPlan`. The
 * same decoded rows are retained for [apply], which recomputes the keep set from the current state
 * and uploads the same list with the selected changes. The daemon never trusts the App's earlier
 * plan; it recomputes against the catalogue at call time.
 *
 * One mutex serialises plan and apply so the retained rows cannot be replaced mid-flight. The
 * temporary gzip file is deleted whether the call succeeds or fails; the descriptor itself is
 * owned by [DaemonClient.callWithFile] from the moment it is passed.
 */
internal class AppListSync(
    private val context: Context,
    private val api: MdmApi = MdmApi(),
    private val client: ApiClient = ApiClient(),
) {
    private val mutex = Mutex()
    private var plannedEntries: List<AppListEntry>? = null

    /** Fetches the OEM list and returns what it would change; nothing is written. */
    suspend fun plan(runtime: ProductRuntime): AppListPlan = mutex.withLock {
        withContext(Dispatchers.IO) {
            plannedEntries = null
            val login = runtime.iflyLogin()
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
                    runtime.daemonClient.callWithFile(
                        Methods.SystemdAppListPlan,
                        Unit,
                        descriptor,
                        PLAN_TIMEOUT_MS,
                    )
                }
                plannedEntries = payload.dataList
                plan
            } catch (failure: Throwable) {
                plannedEntries = null
                throw failure
            }
        }
    }

    /**
     * Applies [selected] changes of [plan]. The App sends the retained rows using the current
     * keep set and blocklist.
     */
    suspend fun apply(
        runtime: ProductRuntime,
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = plannedEntries
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "没有待应用的应用列表，请重新获取")
            if (entries.size != plan.synced) {
                throw RpcException(ErrorCode.BAD_REQUEST, "应用列表计划已过期，请重新获取")
            }
            val payload = appListPayload(runtime.state, entries)
            val result = try {
                withPayloadFile(payload) { descriptor ->
                    runtime.daemonClient.callWithFile(
                        Methods.SystemdAppListApply,
                        AppListApply(selected.distinct()),
                        descriptor,
                        APPLY_TIMEOUT_MS,
                    )
                }
            } finally {
                plannedEntries = null
            }
            val removed = selected
                .filter { it.change == AppListChange.DELETE }
                .map { it.packageName }
            if (removed.isNotEmpty()) {
                OwnedApps.sync(runtime, refresh = true)
            }
            result
        }
    }

    /** Writes the gzip payload, opens it read-only, runs [block] and always deletes the file. */
    private suspend fun <T> withPayloadFile(
        payload: AppListPayload,
        block: suspend (ParcelFileDescriptor) -> T,
    ): T {
        val file = writePayload(payload)
        try {
            val descriptor = try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "无法打开应用列表临时文件：${failure.describe()}",
                    failure,
                )
            }
            return block(descriptor)
        } finally {
            if (!file.delete()) {
                Log.w(TAG, "could not delete the app list cache file ${file.name}")
            }
        }
    }

    private fun writePayload(payload: AppListPayload): File {
        val directory = File(context.cacheDir, CACHE_DIRECTORY)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.INTERNAL, "无法创建应用列表缓存目录 $directory")
        }
        val file = try {
            File.createTempFile("applist-", ".json.gz", directory)
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "无法创建应用列表临时文件：${failure.describe()}",
                failure,
            )
        }
        val json = WireJson.json.encodeToString(AppListPayload.serializer(), payload)
        try {
            FileOutputStream(file).use { output ->
                GZIPOutputStream(output).use { gzip ->
                    gzip.write(json.toByteArray(Charsets.UTF_8))
                }
            }
        } catch (failure: IOException) {
            file.delete()
            throw RpcException(
                ErrorCode.INTERNAL,
                "无法写入应用列表临时文件：${failure.describe()}",
                failure,
            )
        }
        return file
    }

    private companion object {
        const val TAG = "AppListSync"
        const val CACHE_DIRECTORY = "applist"
        const val PLAN_TIMEOUT_MS = 60_000L
        const val APPLY_TIMEOUT_MS = 300_000L
    }
}
