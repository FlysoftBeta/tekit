package app.tekit.catalog

import android.content.Context
import app.tekit.ProductRuntime
import app.tekit.install.LocalApk
import app.tekit.install.ManagedApps
import app.tekit.install.PendingInstalls
import app.tekit.install.installCatalogueRow
import app.tekit.install.installRpcTimeout
import app.tekit.install.openForInstall
import app.tekit.network.ApiClient
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState
import java.io.File
import java.io.IOException

/**
 * One row of the system-app store as the App shows it: the catalogue row, its relation to the
 * installed package and the installed version facts.
 */
data class SystemApp(
    val row: MdmRow,
    val status: SystemAppStatus,
    val installedVersionCode: Int? = null,
    val installedVersionName: String? = null,
)

/**
 * The system-app tab: the MDM catalogue rows that are not managed by the App.
 *
 * The tab and "我的应用" are disjoint: [list] drops tekit's own package and every package in
 * `managedApps`, `mdmScope` or the blocklist. Installing a system app records its catalogue row
 * and package installation.
 */
internal object SystemApps {
    private const val DOWNLOAD_DIRECTORY = "mdm-download"

    /** The catalogue rows the App may install and update, with their status. */
    suspend fun list(runtime: ProductRuntime): List<SystemApp> =
        systemAppsOf(runtime.daemonClient.call(Methods.MdmApps, Unit), runtime.state)

    /**
     * Downloads and installs one system app.
     *
     * The APK is streamed into `cache/mdm-download`, hashed and inspected locally; its package name,
     * version code and signing certificate must match the catalogue row. Under the package lock
     * the row is written, the APK is installed and, when the installed version differs, the row is
     * written again. The cached file is deleted in every case. No tekit state is written: the
     * package stays out of `managedApps`, `mdmScope`, `installClaims`, `alwaysRunApps` and
     * [PendingInstalls].
     */
    suspend fun install(
        context: Context,
        runtime: ProductRuntime,
        app: SystemApp,
        timeoutMs: Long = ManagedApps.DEFAULT_INSTALL_TIMEOUT_MS,
        api: ApiClient = ApiClient(),
    ): MdmRow {
        val row = app.row
        if (row.packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit is installed by self-update, not by the system-app store",
            )
        }
        requireNotManaged(runtime, row.packageName)
        SystemAppBlocklist.requireUnblocked(runtime.state, row.packageName)
        when (SystemAppStatus.classify(row, app.installedVersionCode)) {
            SystemAppStatus.NOT_INSTALLED, SystemAppStatus.UPDATE_AVAILABLE -> Unit
            SystemAppStatus.INVALID ->
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "系统应用 ${row.packageName} 的目录信息无效",
                )
            SystemAppStatus.INSTALLED ->
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "系统应用 ${row.packageName} 已安装目录版本 ${row.versionCode}",
                )
            SystemAppStatus.VERSION_AHEAD ->
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "系统应用 ${row.packageName} 的已安装版本高于目录版本 ${row.versionCode}",
                )
        }
        val apk = createDownloadFile(context)
        try {
            val size = api.download(row.downloadUrl, apk, ApiClient.MAX_APK_BYTES, row.md5)
            if (row.size > 0 && size != row.size) {
                throw RpcException(
                    ErrorCode.PROTOCOL,
                    "下载的 APK 有 $size 字节，目录记录 ${row.size} 字节",
                )
            }
            val local = inspectDownloaded(context, apk)
            requireMatches(row, local)
            return runtime.withPackageMutation {
                requireNotManaged(runtime, row.packageName)
                SystemAppBlocklist.requireUnblocked(runtime.state, row.packageName)
                installCatalogueRow(
                    row = row,
                    writeRow = { written ->
                        runtime.daemonClient.call(Methods.MdmRowWrite, written)
                    },
                    install = {
                        runtime.daemonClient.callWithFile(
                            Methods.MdmInstall,
                            MdmInstallParams(
                                packageName = row.packageName,
                                versionCode = row.versionCode,
                                size = size,
                                timeoutMs = timeoutMs,
                            ),
                            openForInstall(apk),
                            installRpcTimeout(timeoutMs),
                        )
                    },
                )
            }
        } finally {
            apk.delete()
        }
    }

    /** Uninstalls one system-app package; its catalogue row is left untouched. */
    suspend fun uninstall(runtime: ProductRuntime, packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        runtime.withPackageMutation {
            requireNotManaged(runtime, packageName)
            runtime.daemonClient.call(Methods.MdmUninstall, PackageParams(packageName))
        }
    }

    /**
     * The system-app path never operates on a package the App manages: those belong to the
     * "我的应用" tab and to the managed state machine.
     */
    private fun requireNotManaged(runtime: ProductRuntime, packageName: String) {
        val state = runtime.state
        if (packageName in state.managedApps || packageName in state.mdmScope) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "package $packageName is managed by tekit; use 我的应用",
            )
        }
    }

    private fun createDownloadFile(context: Context): File {
        val directory = File(context.cacheDir, DOWNLOAD_DIRECTORY)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.INTERNAL, "无法创建下载缓存目录 $directory")
        }
        return try {
            File.createTempFile("mdm-", ".apk", directory)
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "无法创建下载文件：${failure.describe()}",
                failure,
            )
        }
    }

    private fun inspectDownloaded(context: Context, apk: File): LocalApk =
        try {
            ManagedApps.inspect(context, apk)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 不可读：${failure.describe()}",
                failure,
            )
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 不可读：${failure.describe()}",
                failure,
            )
        }

    private fun requireMatches(row: MdmRow, local: LocalApk) {
        if (local.packageName != row.packageName) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 包名 ${local.packageName} 与目录 ${row.packageName} 不符",
            )
        }
        if (local.versionCode != row.versionCode) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 版本 ${local.versionCode} 与目录 ${row.versionCode} 不符",
            )
        }
        if (local.signature != row.signature) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 签名 ${local.signature} 与目录 ${row.signature} 不符",
            )
        }
        if (row.size > 0 && local.size != row.size) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 有 ${local.size} 字节，目录记录 ${row.size} 字节",
            )
        }
    }
}

/**
 * The rows of [catalogue] that belong to the system-app tab: everything except tekit's own package
 * and the packages in `managedApps`, `mdmScope` or the system-app blocklist.
 */
internal fun systemAppsOf(catalogue: MdmApps, state: AppState): List<SystemApp> {
    val excluded = (state.managedApps + state.mdmScope + state.blockedSystemApps + Endpoints.APP_PACKAGE)
        .map(String::trim)
        .filter(String::isNotEmpty)
        .toSet()
    return catalogue.apps
        .filter { app ->
            app.row.packageName.isNotBlank() && app.row.packageName.trim() !in excluded
        }
        .map { app -> app.toSystemApp() }
        .sortedWith(compareBy({ it.row.name.lowercase() }, { it.row.packageName }))
}

private fun MdmApp.toSystemApp(): SystemApp =
    SystemApp(
        row = row,
        status = SystemAppStatus.classify(row, installedVersionCode),
        installedVersionCode = installedVersionCode,
        installedVersionName = installedVersionName,
    )
