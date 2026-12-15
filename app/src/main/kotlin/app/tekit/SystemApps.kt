package app.tekit

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.InstallFile
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState
import java.io.OutputStream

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
 * `managedApps` or `mdmScope`. Installing a system app never writes tekit's managed-app state; the
 * catalogue row is the only record of the install.
 */
internal object SystemApps {
    /** The catalogue rows the App may install and update, with their status. */
    suspend fun list(runtime: ProductRuntime): List<SystemApp> =
        systemAppsOf(runtime.daemonClient.call(Methods.MdmApps, Unit), runtime.state)

    /**
     * Downloads and installs one system app.
     *
     * Under [PackageOperations] the row is written, the APK is installed and, when the installed
     * version differs, the row is written again. The download streams through a pipe into the
     * daemon's install session and is read on the way: its MD5, package name, version code, signing
     * certificate and size must match the catalogue row, otherwise the pipe closes with an error and
     * the daemon abandons the session. No file is written and no tekit state is written: the package
     * stays out of `managedApps`, `mdmScope`, `installClaims`, `alwaysRunApps` and [PendingInstalls].
     */
    suspend fun install(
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
        return PackageOperations.withLock {
            installCatalogueRow(
                row = row,
                writeRow = { written ->
                    runtime.daemonClient.call(Methods.MdmRowWrite, written)
                },
                install = {
                    DaemonStreams.stream(listOf { sink -> download(api, row, sink) }) { descriptors ->
                        runtime.daemonClient.callWithFiles(
                            Methods.MdmInstall,
                            MdmInstallParams(
                                packageName = row.packageName,
                                versionCode = row.versionCode,
                                files = listOf(InstallFile(row.size, row.md5)),
                                timeoutMs = timeoutMs,
                            ),
                            descriptors,
                            installRpcTimeout(timeoutMs),
                        )
                    }
                },
            )
        }
    }

    /**
     * Downloads the APK of [row] into [sink] and reads it on the way. A download that does not
     * match the row throws before the pipe is closed, so the daemon never commits it.
     */
    private fun download(api: ApiClient, row: MdmRow, sink: OutputStream) {
        val streamed = api.download(row.downloadUrl, ApiClient.MAX_APK_BYTES) { body ->
            try {
                ApkStream.read(body, sink, ApiClient.MAX_APK_BYTES)
            } catch (failure: MalformedApkException) {
                throw RpcException(ErrorCode.PROTOCOL, "下载的 APK 不可读：${failure.describe()}", failure)
            }
        }
        requireDownloadedMd5(streamed.md5, row.md5)
        requireMatches(row, streamed)
    }

    /** Uninstalls one system-app package; its catalogue row is left untouched. */
    suspend fun uninstall(runtime: ProductRuntime, packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        requireNotManaged(runtime, packageName)
        PackageOperations.withLock {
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

    private fun requireMatches(row: MdmRow, apk: StreamedApk) {
        val manifest = apk.manifest
        if (manifest.packageName != row.packageName || manifest.split != null) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 包名 ${manifest.packageName} 与目录 ${row.packageName} 不符",
            )
        }
        if (manifest.versionCode != row.versionCode.toLong()) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 版本 ${manifest.versionCode} 与目录 ${row.versionCode} 不符",
            )
        }
        if (apk.signature != row.signature) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 签名 ${apk.signature} 与目录 ${row.signature} 不符",
            )
        }
        if (row.size > 0 && apk.size != row.size) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "下载的 APK 有 ${apk.size} 字节，目录记录 ${row.size} 字节",
            )
        }
    }
}

/**
 * The rows of [catalogue] that belong to the system-app tab: everything except tekit's own package
 * and the packages in `managedApps` or `mdmScope`.
 */
internal fun systemAppsOf(catalogue: MdmApps, state: AppState): List<SystemApp> {
    val excluded = (state.managedApps + state.mdmScope + Endpoints.APP_PACKAGE)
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
