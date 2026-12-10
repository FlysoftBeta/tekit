package app.tekit.state

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.tekit.R
import app.tekit.install.LocalApk
import app.tekit.install.LocalSplit
import app.tekit.install.MdmInstaller
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.transient
import app.tekit.vpn.AppState
import app.tekit.vpn.InstallClaim
import app.tekit.vpn.PendingInstalls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one owner of the operations on the packages tekit manages: installs, uninstalls, the startup
 * reconcile of the OEM databases and the application-list apply. They all change the managed set,
 * the MDM scope and the OEM rows, so they run one at a time. They run in the App's scope: a screen
 * that goes away stops waiting for the result, never the operation itself.
 */
internal object ManagedApps {
    private const val TAG = "ManagedApps"

    private lateinit var application: Application
    private val installer by lazy { MdmInstaller(application) }
    private val network by lazy { NetworkRepository(application) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val mutableBusy = MutableStateFlow<Set<String>>(emptySet())

    /** Packages with an install or uninstall queued or running. */
    val busy: StateFlow<Set<String>> = mutableBusy.asStateFlow()

    fun start(application: Application) {
        this.application = application
    }

    /**
     * Installs [apk] with [splits] through teksystemd, which writes the MDM row to both databases
     * and installs the package in one call; [discard] then deletes the staged files. The package is
     * claimed in the MDM scope first, so a failure leaves the row for the next reconcile: a
     * timed-out install can still complete, and removing the row would also drop the whitelist
     * entry. [displayName] keeps an installed app's label on update.
     */
    suspend fun install(apk: LocalApk, splits: List<LocalSplit>, displayName: String?, discard: () -> Unit) {
        val operation = try {
            launch(apk.packageName) {
                try {
                    installClaimed(apk, splits, displayName)
                } finally {
                    discard()
                }
            }
        } catch (refused: RpcException) {
            discard()
            throw refused
        }
        operation.await()
    }

    /**
     * Uninstalls [packageName], then removes its MDM rows and forgets it: a row without its package
     * is harmless, a package without its row is not managed by the OEM store any more.
     */
    suspend fun uninstall(packageName: String) = operate(packageName) {
        SystemdConnection.call(Methods.SystemdUninstall, PackageParams(packageName))
        SystemdConnection.call(Methods.SystemdMdmRemove, PackageParams(packageName))
        ProductRuntime.update { state ->
            state.copy(
                managedApps = state.managedApps - packageName,
                mdmScope = state.mdmScope - packageName,
                installClaims = state.installClaims.filter { it.packageName != packageName },
            ).withoutAlwaysRun(listOf(packageName))
        }
    }

    /**
     * Forces [packageName] into or out of the managed set, for a state that no longer matches the
     * device. A package moved in also enters the MDM scope, so its row is kept; one moved out leaves
     * both and its claims, and its row is no longer tekit's to delete. No OEM row is written here.
     */
    suspend fun setManaged(packageName: String, managed: Boolean) = operate(packageName) {
        ProductRuntime.update { state ->
            if (managed) {
                state.copy(
                    managedApps = (state.managedApps + packageName).distinct().sorted(),
                    mdmScope = (state.mdmScope + packageName).distinct().sorted(),
                )
            } else {
                state.copy(
                    managedApps = state.managedApps - packageName,
                    mdmScope = state.mdmScope - packageName,
                    installClaims = state.installClaims.filter { it.packageName != packageName },
                ).withoutAlwaysRun(listOf(packageName))
            }
        }
    }

    /**
     * Startup reconcile of the OEM databases against this App's ownership. Claimed installs that
     * reached their version are adopted first; the rows of the MDM scope that are neither managed
     * nor claimed within [InstallClaim.WINDOW_MS] are deleted, and the scope collapses to what is
     * left. Returns true once it is settled (reconciled or a permanent failure), false while the
     * daemon is not ready.
     */
    suspend fun reconcile(): Boolean = operate(null) {
        val state = resolveClaims()
        val young = state?.installClaims.orEmpty().map { it.packageName }.toSet()
        val result = try {
            SystemdConnection.call(
                Methods.SystemdMdmReconcile,
                MdmReconcileParams(
                    scope = (state?.mdmScope.orEmpty() - young).sorted(),
                    managed = state?.managedApps.orEmpty(),
                ),
            )
        } catch (failure: RpcException) {
            if (failure.code.transient) return@operate false
            Log.w(TAG, "Could not reconcile the MDM databases", failure)
            return@operate true
        }
        if (result.missing.isNotEmpty()) {
            Log.w(TAG, "Managed packages missing an MDM row: ${result.missing}")
        }
        if (state != null) {
            try {
                ProductRuntime.update { it.copy(mdmScope = (it.managedApps + young).distinct().sorted()) }
            } catch (failure: RpcException) {
                Log.e(TAG, "Could not collapse the MDM scope after reconcile", failure)
            }
        }
        Log.i(TAG, "Reconciled MDM: deleted ${result.deleted}, store ${result.storeRows}, service ${result.serviceRows}")
        true
    }

    /**
     * Applies the [selected] changes of the reviewed plan. The keep set is taken now, so an install
     * that started after the plan keeps its row.
     */
    suspend fun applyAppList(review: AppListReview, selected: List<AppListChangeKey>): AppListSyncResult = operate(null) {
        val state = ProductRuntime.state.value
        val keep = (state?.managedApps.orEmpty() + state?.mdmScope.orEmpty()).distinct()
        network.applyAppList(review, selected, keep)
    }

    /**
     * Forgets the managed packages of [candidates] that PackageManager still reports as absent; they
     * were removed outside tekit. Their rows stay in the MDM scope for the next reconcile.
     */
    suspend fun dropAbsent(candidates: Set<String>) = operate(null) {
        val absent = candidates.filter { installedVersion(it) == null }.toSet()
        if (absent.isEmpty()) return@operate
        ProductRuntime.update { it.copy(managedApps = it.managedApps - absent).withoutAlwaysRun(absent) }
    }

    private suspend fun installClaimed(apk: LocalApk, splits: List<LocalSplit>, displayName: String?) {
        val packageName = apk.packageName
        val claim = InstallClaim(packageName, apk.versionCode.toLong(), System.currentTimeMillis())
        ProductRuntime.update { state ->
            state.copy(
                mdmScope = (state.mdmScope + packageName).distinct().sorted(),
                installClaims = state.installClaims.filter { it.packageName != packageName } + claim,
            )
        }
        PendingInstalls.add(packageName)
        try {
            val files = listOf(apk.base) + splits.map { it.file }
            try {
                installer.install(files, apk.toMdmApp(displayName, files.sumOf { it.length() }), apk.md5)
            } catch (failure: RpcException) {
                if (!failure.code.mayHaveExecuted) {
                    ProductRuntime.update { state ->
                        state.copy(installClaims = state.installClaims.filter { it.packageName != packageName })
                    }
                    throw failure
                }
                // The reply was lost; the package may be installed all the same.
                val installed = installedVersion(packageName)
                if (installed == null || installed < claim.versionCode) throw failure
                Log.w(TAG, "$packageName reached ${claim.versionCode} although the install reported ${failure.code}")
            }
            ProductRuntime.update { state ->
                state.copy(
                    managedApps = (state.managedApps + packageName).distinct().sorted(),
                    installClaims = state.installClaims.filter { it.packageName != packageName },
                )
            }
        } finally {
            PendingInstalls.remove(packageName)
        }
    }

    /**
     * Adopts every claimed package that is installed at its claimed version or newer, and drops
     * the claims older than [InstallClaim.WINDOW_MS]. The claims that remain are installs that may
     * still be running in teksystemd.
     */
    private suspend fun resolveClaims(): AppState? {
        val state = ProductRuntime.state.value ?: return null
        if (state.installClaims.isEmpty()) return state
        val now = System.currentTimeMillis()
        val reached = state.installClaims
            .filter { claim -> (installedVersion(claim.packageName) ?: -1) >= claim.versionCode }
            .map { it.packageName }
            .toSet()
        if (reached.isNotEmpty()) Log.i(TAG, "Adopting claimed installs: $reached")
        return try {
            ProductRuntime.update { current ->
                current.copy(
                    managedApps = (current.managedApps + reached).distinct().sorted(),
                    installClaims = current.installClaims.filter {
                        it.packageName !in reached && now - it.claimedAt < InstallClaim.WINDOW_MS
                    },
                )
            }
        } catch (failure: RpcException) {
            Log.e(TAG, "Could not resolve the install claims", failure)
            state
        }
    }

    private suspend fun <T> operate(packageName: String?, block: suspend () -> T): T =
        launch(packageName, block).await()

    /**
     * Starts [block] after every earlier operation, in the App's scope. [packageName] is marked busy
     * from the call until the operation ends; a second operation on it is refused at once.
     */
    private fun <T> launch(packageName: String?, block: suspend () -> T): Deferred<T> {
        if (packageName != null) {
            synchronized(this) {
                if (packageName in mutableBusy.value) {
                    throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        application.getString(R.string.apps_local_busy, packageName),
                    )
                }
                mutableBusy.value += packageName
            }
        }
        return scope.async {
            try {
                mutex.withLock { block() }
            } finally {
                if (packageName != null) synchronized(this@ManagedApps) { mutableBusy.value -= packageName }
            }
        }
    }

    /** The installed version code of [packageName], or null when it is not installed. */
    private fun installedVersion(packageName: String): Long? = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            application.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            application.packageManager.getPackageInfo(packageName, 0)
        }
        info.longVersionCode
    } catch (failure: PackageManager.NameNotFoundException) {
        null
    }

    /** The row teksystemd writes for a local APK; [displayName] keeps an installed app's label on update. */
    private fun LocalApk.toMdmApp(displayName: String?, size: Long): MdmApp {
        val signature = signature
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "APK $packageName has no readable signature")
        return MdmApp(
            appId = 0,
            name = displayName?.takeIf { it.isNotBlank() } ?: name,
            packageName = packageName,
            downloadUrl = Endpoints.downloadUrl(md5),
            versionCode = versionCode,
            versionName = versionName,
            size = size,
            rating = 0,
            signature = signature,
            md5 = md5,
        )
    }
}
