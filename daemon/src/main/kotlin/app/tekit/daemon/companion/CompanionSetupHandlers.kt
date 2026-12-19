package app.tekit.daemon.companion

import android.app.AppOpsManager
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.daemon.MainScope
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.ensure.autoActivationMirrorValue
import app.tekit.daemon.ensure.mainPackageInstalled
import app.tekit.daemon.install.FrameworkInstall
import app.tekit.daemon.install.frameworkInstall
import app.tekit.daemon.install.installFromFds
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.SelfRegistration
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * The main-user state read back after the post-install ensure pass.
 *
 * [installedVersion] is the version of the device-wide main Companion package and is null when the
 * package is absent. [autoActivation] is the main user's `Settings.Global` mirror of
 * [DevicePolicy.autoActivation] and is null when the key is missing. [confirmDialogDisabled] is
 * true when the VPN confirmation dialog is disabled or its package is not installed.
 * [mdmserviceVpnIgnored] is null when mdmservice is not installed.
 */
internal data class PostInstallReadings(
    val installedVersion: Int?,
    val snapshot: PermissionSnapshot,
    val assistant: String?,
    val autoActivation: String?,
    val confirmDialogDisabled: Boolean,
    val mdmserviceVpnIgnored: Boolean?,
)

/**
 * The required post-install gates that [readings] do not satisfy. An empty list proves the main
 * Companion installation, accessibility, Assistant, the [autoActivation] mirror and, while
 * [vpnEnabled] is true, the VPN protection agree with the setup. The auto activation mirror is
 * required regardless of [vpnEnabled]. When the policy keeps the VPN off, the VPN gates are not
 * required and the cleanup restores the captured VPN settings.
 */
internal fun postInstallProblems(
    vpnEnabled: Boolean,
    autoActivation: Boolean,
    expectedVersion: Int,
    readings: PostInstallReadings,
): List<String> = buildList {
    val installed = readings.installedVersion
    if (installed == null) {
        add("${Endpoints.APP_PACKAGE} is not installed")
    } else if (installed != expectedVersion) {
        add("${Endpoints.APP_PACKAGE} is version $installed, expected $expectedVersion")
    }
    if (!readings.snapshot.accessibility) {
        add("the accessibility service is not enabled")
    }
    if (readings.assistant != EnsureTargets.ASSISTANT_COMPONENT) {
        add(
            "the main user's assistant is ${readings.assistant ?: "unset"}, " +
                "expected ${EnsureTargets.ASSISTANT_COMPONENT}",
        )
    }
    val expectedAutoActivation = autoActivationMirrorValue(autoActivation)
    if (readings.autoActivation != expectedAutoActivation) {
        add(
            "the main user's auto activation mirror is " +
                "${readings.autoActivation ?: "unset"}, expected $expectedAutoActivation",
        )
    }
    if (vpnEnabled) {
        if (!readings.snapshot.vpnAppOp) {
            add("${Endpoints.APP_PACKAGE}'s activate_vpn app op is not allowed")
        }
        if (!readings.snapshot.alwaysOnVpn) {
            add("the always-on VPN is not ${Endpoints.APP_PACKAGE}")
        }
        if (!readings.snapshot.lockdown) {
            add("the always-on VPN lockdown is not 1")
        }
        if (!readings.confirmDialogDisabled) {
            add("the VPN confirmation dialog is not disabled")
        }
        if (readings.mdmserviceVpnIgnored == false) {
            add("${Endpoints.MDM_SERVICE_PACKAGE}'s activate_vpn app op is not ignored")
        }
    }
}

/**
 * Reads [read] back until [problems] is empty or the bounded window of [timeoutMs] elapsed,
 * sleeping [pollMs] between attempts. OEM settings and AppOps writes can land asynchronously, so a
 * single immediate read can be a false negative; the last problem list is returned either way.
 */
internal fun awaitPostInstallProblems(
    timeoutMs: Long,
    pollMs: Long,
    sleep: (Long) -> Unit,
    read: () -> PostInstallReadings,
    problems: (PostInstallReadings) -> List<String>,
): List<String> {
    require(pollMs > 0) { "the post-install read-back poll interval must be positive" }
    val attempts = (timeoutMs / pollMs).toInt().coerceAtLeast(0) + 1
    var attempt = 0
    while (true) {
        val remaining = problems(read())
        attempt += 1
        if (remaining.isEmpty() || attempt >= attempts) return remaining
        sleep(pollMs)
    }
}

/**
 * `companion.setup`: installs and configures the main-user Companion and the main-user VPN
 * protection as one callee-scheduled operation.
 *
 * The call is primary-only through the method table and holds the dispatcher's exclusive gate for
 * its whole run, so `system.policy`, `vpn.restore`, `update.install`, `companion.remove` and
 * `managedProfile.delete` cannot interleave with the protection window. The handler checks the
 * attached primary session and captures the session, source directory and package/installer/ensure
 * services before any install can replace the managed App or end the session.
 *
 * The main ensure is stopped for the window. A journal left by an interrupted earlier setup is
 * recovered first: its Private DNS/VPN settings are restored, mdmservice is restarted under the
 * restored DNS, and only then is the journal cleared; a failed recovery keeps the journal and
 * stops the run before any new capture or device write. The main user's Private DNS and VPN
 * settings are captured and written to the operation journal in the main-user settings scope
 * before the one-shot pre-install protection is applied. A surviving journal is never overwritten,
 * and a failed journal write stops before any protection/DNS write.
 *
 * Private DNS is forced to `127.0.0.1` strict, mdmservice is killed by its exact main-user UID and
 * restarted under that DNS, and the self MDM row is written from the Managed Primary session. The
 * main Companion is then installed from the managed installed APK through the framework install
 * primitive, or only its install whitelist is ensured when it already exists (the shared
 * device-wide code is never installed twice); either path sends the MDM catalogue refresh
 * explicitly. While the forced-offline window is still active the recorded main policy is applied
 * and the ensure loop is revived, and the resulting install/accessibility/Assistant/auto-activation
 * mirror/VPN state is read back and verified: the ensurers log their failures, so a completed pass
 * is not itself a proof. The auto-activation mirror is verified regardless of the VPN policy. The
 * finally path restores Private DNS/mdmservice and the captured VPN settings unless
 * this run verified the post-install VPN protection, clears the journal only after those restore
 * steps succeeded, then restarts the main ensure when the main Companion is installed.
 *
 * A run without a recorded Primary policy fails before any device write. The operation holds the
 * exclusive gate for its whole run, so the policy cannot change while the proof is read back. The
 * journal is transient operation recovery in `Settings.Global`; the App remains the product source
 * of truth.
 */
internal class CompanionSetupHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.CompanionSetup) { setup() }
    }

    private fun setup(): CompanionSetupResult {
        if (!DaemonTarget.isValid(runtime.targetUserId)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "companion.setup requires a managed daemon target",
            )
        }
        val primary = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        return CompanionSetupFlow(HandlerSteps(primary, runtime)).run()
    }

    /**
     * One setup run bound to the services captured at its start. The main package service and
     * installer are captured objects, so a primary session that ends during the install cannot
     * change the install or row path.
     */
    private class HandlerSteps(
        private val primary: AppSession,
        private val runtime: DaemonRuntime,
    ) : CompanionSetupSteps {
        private val mainScope: MainScope = runtime.mainScope
        private val settings: SettingsStore = mainScope.settings
        private val packages: Packages = mainScope.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the main package service is not available")
        private val installer: Installer = mainScope.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the main installer is not available")
        private val engine = mainScope.ensureEngine
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
        private val appOps: AppOps = runtime.appOps
        private val catalog: MdmCatalog = runtime.mdmCatalog
        private val providers: ProviderClient = runtime.providers
        private val framework: FrameworkInstall =
            frameworkInstall(settings)
        private lateinit var captured: CompanionSetupState

        override fun stopEnsure() {
            engine.stop()
        }

        override fun hasRecordedPolicy(): Boolean = engine.currentPolicy() != null

        override fun readPreviousJournal(): CompanionSetupState? {
            val stored = settings.global(COMPANION_SETUP_JOURNAL_KEY) ?: return null
            return try {
                CompanionSetupJournalCodec.decode(stored)
            } catch (failure: IllegalArgumentException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the setup journal is not valid: ${failure.describe()}",
                    failure,
                )
            }
        }

        override fun clearJournal() {
            if (settings.global(COMPANION_SETUP_JOURNAL_KEY) == null) {
                return
            }
            putJournal(null, "cleared")
        }

        override fun writeJournal(state: CompanionSetupState) {
            if (settings.global(COMPANION_SETUP_JOURNAL_KEY) != null) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "a previous setup journal is still recorded; recover it before a new setup",
                )
            }
            putJournal(CompanionSetupJournalCodec.encode(state), "written")
        }

        override fun captureState(): CompanionSetupState {
            val mdmserviceUid = mdmserviceUid()
            val state = CompanionSetupState(
                privateDns = PrivateDnsState(
                    mode = settings.global(PRIVATE_DNS_MODE),
                    specifier = settings.global(PRIVATE_DNS_SPECIFIER),
                ),
                vpn = VpnSetupState(
                    alwaysOnApp = settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP),
                    alwaysOnLockdown = settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN),
                    confirmDialogState = confirmDialogState(),
                    mdmserviceUid = mdmserviceUid,
                    mdmserviceAppOpMode = mdmserviceUid?.let { uid ->
                        appOps.mode(AppOps.ACTIVATE_VPN, uid, Endpoints.MDM_SERVICE_PACKAGE)
                    },
                ),
            )
            captured = state
            return state
        }

        override fun protectVpn() {
            clearAlwaysOnVpn()
            disableVpnConfirmDialog()
            ignoreMdmserviceVpn()
        }

        override fun forceOfflineDns() {
            if (settings.global(PRIVATE_DNS_SPECIFIER) != FORCED_DNS) {
                settings.putGlobal(PRIVATE_DNS_SPECIFIER, FORCED_DNS)
            }
            if (settings.global(PRIVATE_DNS_MODE) != FORCED_DNS_MODE) {
                settings.putGlobal(PRIVATE_DNS_MODE, FORCED_DNS_MODE)
            }
        }

        override fun killMdmservice() {
            val uid = captured.vpn.mdmserviceUid ?: return
            providers.killUid(uid, KILL_REASON)
        }

        override fun awaitMdmserviceRestart() {
            val uid = captured.vpn.mdmserviceUid ?: return
            awaitMdmservice(uid)
        }

        override fun writeSelfRow() {
            SelfRegistration.assert(primary, catalog)
        }

        override fun mainCompanionInstalled(): Boolean =
            mainPackageInstalled { packages.getPackageUid(Endpoints.APP_PACKAGE) }

        override fun ensureExistingInstallRegistration() {
            framework.ensureWhitelist(metadata(), expected(), 1, INSTALL_TIMEOUT_MS)
            catalog.sendRefreshBroadcast(runtime.system)
            if (!mainCompanionInstalled()) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the main Companion is not installed after registration",
                )
            }
        }

        override fun installMainCompanion() {
            val fd = openSourceApk()
            try {
                framework.installFromFds(
                    installer = installer,
                    fds = listOf(fd),
                    expected = expected(),
                    metadata = metadata(),
                    timeoutMs = INSTALL_TIMEOUT_MS,
                )
            } finally {
                closeQuietly(fd)
            }
            catalog.sendRefreshBroadcast(runtime.system)
        }

        override fun applyPostInstallEnsure(): Boolean {
            if (!mainCompanionInstalled()) {
                throw RpcException(ErrorCode.INTERNAL, "the main Companion is not installed")
            }
            ensureMainServices()
            mainScope.restartEnsure(runtime.scope)
            // The pass is synchronous under the engine pass lock; wait for it before the cleanup.
            engine.repair()
            val policy = engine.currentPolicy()
                ?: throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the Primary policy is not recorded after the post-install ensure",
                )
            val problems = awaitPostInstallProblems(
                timeoutMs = POST_INSTALL_VERIFY_TIMEOUT_MS,
                pollMs = POST_INSTALL_VERIFY_POLL_MS,
                sleep = { SystemClock.sleep(it) },
                read = { readPostInstall() },
                problems = {
                    postInstallProblems(
                        policy.vpnEnabled,
                        policy.autoActivation,
                        primary.versionCode,
                        it,
                    )
                },
            )
            if (problems.isNotEmpty()) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the post-install state is not verified: ${problems.joinToString("; ")}",
                )
            }
            return policy.vpnEnabled
        }

        override fun verifySelfRow() {
            val row = catalog.queryByPackage(Endpoints.APP_PACKAGE)
                ?: throw RpcException(
                    ErrorCode.NOT_FOUND,
                    "the self MDM row of ${Endpoints.APP_PACKAGE} is missing after setup",
                )
            if (row.versionCode != primary.versionCode) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the self MDM row has version ${row.versionCode}, expected ${primary.versionCode}",
                )
            }
            if (row.md5 != primary.md5) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the self MDM row has md5 ${row.md5}, expected ${primary.md5}",
                )
            }
            if (!mainCompanionInstalled()) {
                throw RpcException(ErrorCode.INTERNAL, "the main Companion is not installed")
            }
        }

        override fun restorePrivateDns(state: PrivateDnsState) {
            if (settings.global(PRIVATE_DNS_MODE) != state.mode) {
                settings.putGlobal(PRIVATE_DNS_MODE, state.mode)
            }
            if (settings.global(PRIVATE_DNS_SPECIFIER) != state.specifier) {
                settings.putGlobal(PRIVATE_DNS_SPECIFIER, state.specifier)
            }
        }

        override fun restoreVpnSettings(state: VpnSetupState, keepVpnProtection: Boolean) {
            if (keepVpnProtection) {
                Log.i(TAG, "the verified post-install VPN protection stays in place; keeping it")
                return
            }
            restoreAlwaysOnVpn(state)
            restoreVpnConfirmDialog(state)
            restoreMdmserviceVpnAppOp(state)
        }

        override fun restoreMdmservice(state: VpnSetupState) {
            val uid = state.mdmserviceUid ?: return
            // The forced-offline restart left mdmservice running under the loopback DNS; restart it
            // again after the Private DNS is restored so it resolves normally.
            providers.killUid(uid, KILL_REASON)
            awaitMdmservice(uid)
        }

        override fun restartEnsureIfInstalled() {
            if (!mainCompanionInstalled()) {
                return
            }
            ensureMainServices()
            mainScope.restartEnsure(runtime.scope)
            engine.repair()
        }

        /**
         * The primary session may end while the main Companion is installed or replaced. The
         * captured package binder keeps the main-user install state visible and lets the main
         * ensure run if the live session was withdrawn during the call.
         */
        private fun ensureMainServices() {
            if (runtime.mainScope.packages == null) {
                runtime.mainScope.attach(primary)
            }
        }

        private fun readPostInstall(): PostInstallReadings = PostInstallReadings(
            installedVersion = installedVersion(),
            snapshot = engine.snapshot(),
            assistant = settings.secure(EnsureTargets.ASSISTANT),
            autoActivation = settings.global(Endpoints.AUTO_ACTIVATION_ENABLED_KEY),
            confirmDialogDisabled = confirmDialogDisabled(),
            mdmserviceVpnIgnored = mdmserviceVpnIgnored(),
        )

        private fun installedVersion(): Int? = try {
            packages.versionCode(Endpoints.APP_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
        }

        private fun confirmDialogDisabled(): Boolean = try {
            packages.getComponentEnabledSetting(EnsureTargets.VPN_CONFIRM_DIALOG) ==
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
            // No dialog package means there is no dialog to disable.
            true
        }

        private fun mdmserviceVpnIgnored(): Boolean? {
            val uid = mdmserviceUid() ?: return null
            return appOps.mode(AppOps.ACTIVATE_VPN, uid, Endpoints.MDM_SERVICE_PACKAGE) ==
                AppOpsManager.MODE_IGNORED
        }

        private fun clearAlwaysOnVpn() {
            val app = settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP)
            val lockdown = settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN)
            if (lockdown != null) {
                settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN, null)
            }
            if (app != null) {
                settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_APP, null)
            }
        }

        private fun disableVpnConfirmDialog() {
            try {
                if (packages.getComponentEnabledSetting(EnsureTargets.VPN_CONFIRM_DIALOG) !=
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                ) {
                    packages.setComponentEnabledSetting(
                        EnsureTargets.VPN_CONFIRM_DIALOG,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        0,
                    )
                }
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
        }

        private fun ignoreMdmserviceVpn() {
            val uid = captured.vpn.mdmserviceUid ?: return
            if (appOps.mode(AppOps.ACTIVATE_VPN, uid, Endpoints.MDM_SERVICE_PACKAGE) !=
                AppOpsManager.MODE_IGNORED
            ) {
                appOps.setMode(
                    AppOps.ACTIVATE_VPN,
                    uid,
                    Endpoints.MDM_SERVICE_PACKAGE,
                    AppOpsManager.MODE_IGNORED,
                )
            }
        }

        private fun restoreAlwaysOnVpn(state: VpnSetupState) {
            if (settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) != state.alwaysOnApp) {
                settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_APP, state.alwaysOnApp)
            }
            if (settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN) != state.alwaysOnLockdown) {
                settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN, state.alwaysOnLockdown)
            }
        }

        private fun restoreVpnConfirmDialog(state: VpnSetupState) {
            val original = state.confirmDialogState ?: return
            try {
                if (packages.getComponentEnabledSetting(EnsureTargets.VPN_CONFIRM_DIALOG) != original) {
                    packages.setComponentEnabledSetting(
                        EnsureTargets.VPN_CONFIRM_DIALOG,
                        original,
                        0,
                    )
                }
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
        }

        private fun restoreMdmserviceVpnAppOp(state: VpnSetupState) {
            val uid = state.mdmserviceUid ?: return
            val original = state.mdmserviceAppOpMode ?: return
            if (appOps.mode(AppOps.ACTIVATE_VPN, uid, Endpoints.MDM_SERVICE_PACKAGE) != original) {
                appOps.setMode(
                    AppOps.ACTIVATE_VPN,
                    uid,
                    Endpoints.MDM_SERVICE_PACKAGE,
                    original,
                )
            }
        }

        private fun confirmDialogState(): Int? = try {
            packages.getComponentEnabledSetting(EnsureTargets.VPN_CONFIRM_DIALOG)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
        }

        private fun mdmserviceUid(): Int? = try {
            packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
        }

        private fun awaitMdmservice(uid: Int) {
            val deadline = SystemClock.uptimeMillis() + MDM_RESTART_TIMEOUT_MS
            while (providers.isUidRunning(uid)) {
                if (SystemClock.uptimeMillis() >= deadline) {
                    throw RpcException(
                        ErrorCode.TIMEOUT,
                        "mdmservice uid $uid did not stop within ${MDM_RESTART_TIMEOUT_MS}ms",
                    )
                }
                SystemClock.sleep(MDM_RESTART_POLL_MS)
            }
            while (true) {
                try {
                    // Opening the provider starts the process under the current Private DNS.
                    catalog.queryByPackage(Endpoints.APP_PACKAGE)
                    return
                } catch (failure: Exception) {
                    if (SystemClock.uptimeMillis() >= deadline) {
                        throw RpcException(
                            ErrorCode.TIMEOUT,
                            "mdmservice uid $uid did not restart within " +
                                "${MDM_RESTART_TIMEOUT_MS}ms: ${failure.describe()}",
                            failure,
                        )
                    }
                    SystemClock.sleep(MDM_RESTART_POLL_MS)
                }
            }
        }

        private fun metadata(): InstallMetadata =
            InstallMetadata(Endpoints.APP_PACKAGE, primary.versionCode)

        private fun expected(): List<ExpectedFile> =
            listOf(ExpectedFile(primary.size, primary.md5))

        private fun openSourceApk(): ParcelFileDescriptor {
            val path = primary.sourceDir
            if (path.isBlank()) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the managed ${Endpoints.APP_PACKAGE} APK path is blank",
                )
            }
            return try {
                ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (failure: FileNotFoundException) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "could not open the managed App APK at $path: ${failure.describe()}",
                    failure,
                )
            } catch (failure: SecurityException) {
                throw RpcException(
                    ErrorCode.PERMISSION_DENIED,
                    "not allowed to read the managed App APK at $path: ${failure.describe()}",
                    failure,
                )
            }
        }

        private fun closeQuietly(fd: ParcelFileDescriptor) {
            try {
                fd.close()
            } catch (_: IOException) {
                // The descriptor was read only; there is no other local resource to release.
            }
        }

        /**
         * Writes the journal value and reads it back within a bounded window. The setup must not
         * start the protection/DNS writes before the journal is visible, and must not treat a
         * journal as cleared while the old value still reads back.
         */
        private fun putJournal(value: String?, action: String) {
            val deadline = SystemClock.uptimeMillis() + JOURNAL_READ_BACK_TIMEOUT_MS
            while (true) {
                settings.putGlobal(COMPANION_SETUP_JOURNAL_KEY, value)
                if (settings.global(COMPANION_SETUP_JOURNAL_KEY) == value) {
                    return
                }
                if (SystemClock.uptimeMillis() >= deadline) {
                    throw RpcException(
                        ErrorCode.INTERNAL,
                        "the setup journal could not be $action within " +
                            "${JOURNAL_READ_BACK_TIMEOUT_MS}ms",
                    )
                }
                SystemClock.sleep(JOURNAL_READ_BACK_POLL_MS)
            }
        }

        private companion object {
            const val TAG = "tekit-daemon-companion-setup"
            const val PRIVATE_DNS_MODE = "private_dns_mode"
            const val PRIVATE_DNS_SPECIFIER = "private_dns_specifier"
            const val FORCED_DNS_MODE = "hostname"
            const val FORCED_DNS = "127.0.0.1"
            const val KILL_REASON = "tekit: companion setup"
            const val INSTALL_TIMEOUT_MS = 120_000L
            const val MDM_RESTART_TIMEOUT_MS = 20_000L
            const val MDM_RESTART_POLL_MS = 200L
            const val POST_INSTALL_VERIFY_TIMEOUT_MS = 5_000L
            const val POST_INSTALL_VERIFY_POLL_MS = 200L
            const val JOURNAL_READ_BACK_TIMEOUT_MS = 2_000L
            const val JOURNAL_READ_BACK_POLL_MS = 200L
        }
    }
}
