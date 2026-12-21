package app.tekit.daemon.companion

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.daemon.MainScope
import app.tekit.daemon.PrimaryBinding
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.ensure.autoActivationMirrorValue
import app.tekit.daemon.ensure.isAccessibilityEnabled
import app.tekit.daemon.ensure.mainPackageInstalled
import app.tekit.daemon.install.FrameworkInstall
import app.tekit.daemon.install.frameworkInstall
import app.tekit.daemon.install.installFromFds
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.SelfRegistration
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

private const val PRIMARY_DETACHED = "the Primary detached during Companion setup"

/** The identity and APK build reported by a published Companion session. */
internal data class CompanionSessionIdentity(
    val packageName: String,
    val userId: Int,
    val versionCode: Int,
    val md5: String,
)

/** The Main User state read back after the post-install Ensure pass. */
internal data class PostInstallReadings(
    val installedVersion: Long?,
    val accessibility: Boolean,
    val assistant: String?,
    val autoActivation: String?,
    val companionSession: CompanionSessionIdentity?,
)

/** The required installation, policy and attachment checks that [readings] do not satisfy. */
internal fun postInstallProblems(
    policy: DevicePolicy,
    expectedCompanion: CompanionSessionIdentity,
    readings: PostInstallReadings,
): List<String> = buildList {
    val installed = readings.installedVersion
    val expectedVersion = expectedCompanion.versionCode.toLong()
    if (installed == null) {
        add("${Endpoints.APP_PACKAGE} is not installed")
    } else if (installed != expectedVersion) {
        add("${Endpoints.APP_PACKAGE} is version $installed, expected $expectedVersion")
    }
    if (!readings.accessibility) {
        add("the accessibility service is not enabled")
    }
    val isDockAssistant = EnsureTargets.isDockAssistant(readings.assistant)
    if (policy.dockAssistant && !isDockAssistant) {
        add(
            "the main user's assistant is ${readings.assistant ?: "unset"}, " +
                "expected ${EnsureTargets.ASSISTANT_COMPONENT}",
        )
    } else if (!policy.dockAssistant && isDockAssistant) {
        add("tekit's Dock is selected as the main user's assistant while the preference is off")
    }
    val expectedAutoActivation = autoActivationMirrorValue(policy.autoActivation)
    if (readings.autoActivation != expectedAutoActivation) {
        add(
            "the main user's auto activation mirror is " +
                "${readings.autoActivation ?: "unset"}, expected $expectedAutoActivation",
        )
    }
    if (readings.companionSession != expectedCompanion) {
        add("the expected Main User Companion attachment is unavailable")
    }
}

/**
 * Reads [read] back until [problems] is empty or the bounded window of [timeoutMs] elapsed,
 * sleeping [pollMs] between attempts. OEM settings writes and session publication can happen
 * asynchronously. The last problem list is returned when the window ends.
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
 * Reads Companion installation state and handles exclusive Companion setup. The managed Primary
 * session supplies the Main User services and the Companion APK.
 */
internal class CompanionSetupHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.CompanionInstalled) {
            val binding = runtime.requirePrimaryBinding()
            val installed = binding.mainPackages.isInstalledForUser(Endpoints.APP_PACKAGE)
            runtime.requireCurrentPrimary(binding)
            installed
        }
        on(Methods.CompanionSetup) { setup() }
    }

    private fun setup(): CompanionSetupResult {
        if (!DaemonTarget.isValid(runtime.targetUserId)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "companion.setup requires a managed daemon target",
            )
        }
        val binding = runtime.requirePrimaryBinding()
        val token = binding.token
        val isAttached = { runtime.primaryBinding?.token === token }
        val result = CompanionSetupFlow(HandlerSteps(binding, runtime, isAttached)).run()
        if (isAttached()) return result
        if (result.failures.isNotEmpty()) {
            return result.copy(installationConfirmed = false)
        }
        val error = RpcError(ErrorCode.UNAVAILABLE, PRIMARY_DETACHED)
        return CompanionSetupResult(listOf(CompanionSetupFailure(error)), installationConfirmed = false)
    }

    /**
     * Captures the Primary and its Main User services together. Cleanup uses the captured services
     * to restore the resources changed by this setup.
     */
    private class HandlerSteps(
        binding: PrimaryBinding,
        private val runtime: DaemonRuntime,
        private val isAttached: () -> Boolean,
    ) : CompanionSetupSteps {
        private val primary = binding.session
        private val mainScope: MainScope = runtime.mainScope
        private val settings: SettingsStore = mainScope.settings
        private val packages = binding.mainPackages
        private val installer = binding.mainInstaller
        private val engine = mainScope.ensureEngine
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
        private val catalog: MdmCatalog = runtime.mdmCatalog
        private val providers: ProviderClient = runtime.providers
        private val framework: FrameworkInstall =
            frameworkInstall(settings)
        private lateinit var captured: CompanionSetupState

        override fun stopEnsure() {
            requirePrimaryAttached()
            engine.stopForSetup(isAttached)
        }

        override fun hasRecordedPolicy(): Boolean = engine.currentPolicy() != null

        override fun readPreviousJournal(): String? = settings.global(COMPANION_SETUP_JOURNAL_KEY)

        override fun clearJournal() {
            if (settings.global(COMPANION_SETUP_JOURNAL_KEY) == null) {
                return
            }
            putJournal(null, "cleared")
        }

        override fun writeJournal(state: CompanionSetupState) {
            requirePrimaryAttached()
            if (settings.global(COMPANION_SETUP_JOURNAL_KEY) != null) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "a previous setup journal is still recorded; recover it before a new setup",
                )
            }
            putJournal(CompanionSetupJournalCodec.encode(state), "written")
        }

        override fun checkRecoverySafety(state: CompanionSetupState) {
            restartableMdmserviceUid(state.mdmserviceUid)
        }

        override fun captureState(): CompanionSetupState {
            val uid = restartableMdmserviceUid(mdmserviceUid())
            val state = CompanionSetupState(
                privateDns = PrivateDnsState(
                    mode = settings.global(PRIVATE_DNS_MODE),
                    specifier = settings.global(PRIVATE_DNS_SPECIFIER),
                ),
                mdmserviceUid = uid,
            )
            captured = state
            return state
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
            val uid = restartableMdmserviceUid(captured.mdmserviceUid) ?: return
            providers.killUid(uid, KILL_REASON)
        }

        override fun awaitMdmserviceRestart() {
            val uid = restartableMdmserviceUid(captured.mdmserviceUid) ?: return
            awaitMdmservice(uid)
        }

        override fun writeSelfRow() {
            requirePrimaryAttached()
            SelfRegistration.assert(primary, catalog)
        }

        override fun mainCompanionInstalled(): Boolean =
            mainPackageInstalled { packages.getPackageUid(Endpoints.APP_PACKAGE) }

        override fun ensureExistingInstallRegistration() {
            requirePrimaryAttached()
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
            requirePrimaryAttached()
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

        override fun applyPostInstallEnsure() {
            requirePrimaryAttached()
            val policy = engine.reconcileSetup() ?: run {
                requirePrimaryAttached()
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the post-install Ensure pass is unavailable",
                )
            }
            val expectedCompanion = CompanionSessionIdentity(
                packageName = Endpoints.APP_PACKAGE,
                userId = Endpoints.USER_ID,
                versionCode = primary.versionCode,
                md5 = primary.md5,
            )
            val problems = awaitPostInstallProblems(
                timeoutMs = POST_INSTALL_VERIFY_TIMEOUT_MS,
                pollMs = POST_INSTALL_VERIFY_POLL_MS,
                sleep = { SystemClock.sleep(it) },
                read = {
                    requirePrimaryAttached()
                    readPostInstall()
                },
                problems = { postInstallProblems(policy, expectedCompanion, it) },
            )
            if (problems.isNotEmpty()) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the post-install state is not verified: ${problems.joinToString("; ")}",
                )
            }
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

        override fun restoreMdmservice(uid: Int?) {
            val currentUid = restartableMdmserviceUid(uid) ?: return
            providers.killUid(currentUid, KILL_REASON)
            awaitMdmservice(currentUid)
        }

        override fun restartEnsureIfInstalled() {
            if (!isAttached()) {
                return
            }
            engine.restartAfterSetup(runtime.scope)
            engine.reconcileSetup()
        }

        private fun requirePrimaryAttached() {
            if (!isAttached()) {
                throw RpcException(ErrorCode.UNAVAILABLE, PRIMARY_DETACHED)
            }
        }

        private fun readPostInstall(): PostInstallReadings = PostInstallReadings(
            installedVersion = installedVersion(),
            accessibility = isAccessibilityEnabled(
                services = settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES),
                enabled = settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED),
            ),
            assistant = settings.secure(EnsureTargets.ASSISTANT),
            autoActivation = settings.global(Endpoints.AUTO_ACTIVATION_ENABLED_KEY),
            companionSession = runtime.companionSession?.let {
                CompanionSessionIdentity(it.packageName, it.userId, it.versionCode, it.md5)
            },
        )

        private fun installedVersion(): Long? = try {
            packages.versionCode(Endpoints.APP_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
        }

        private fun restartableMdmserviceUid(uid: Int?): Int? {
            if (uid == null) return null
            val currentUid = mdmserviceUid() ?: return null
            if (currentUid != uid) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the main mdmservice UID has changed")
            }
            if (settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) == Endpoints.MDM_SERVICE_PACKAGE) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the main profile's always-on VPN is provided by mdmservice",
                )
            }
            return currentUid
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
         * start changing Private DNS before the journal is visible, and must not treat a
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
