package app.tekit.daemon.profile

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.InstalledPackage
import app.tekit.protocol.Methods
import app.tekit.protocol.ProfileActivateParams
import app.tekit.protocol.ProfileEnsureParams
import app.tekit.protocol.ProfileEnsureResult
import app.tekit.protocol.ProfileInstallSelfParams
import app.tekit.protocol.ProfileStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/**
 * The profile lifecycle methods: read the managed profile of the main user, create or adopt it,
 * install this App's own APK into one enabled ownerless managed profile, and hand the instance to
 * a daemon targeting that profile.
 *
 * All four methods are only served while the daemon targets the main user; a daemon running as a
 * profile cannot inspect or create profiles of another user. The session is the attached
 * `app.tekit`; its package binder is the only package service the daemon may use. The created
 * profile has no profile owner, is not enabled or un-quieted implicitly, and is never installed
 * into before it is running, unlocked and initialized.
 *
 * `profile.installSelf` reads the installed base APK from the App's `sourceDir` without copying
 * it, writes only the global install whitelist, installs through a session owned by this daemon
 * for the profile user, and reads the installed version back through that user's package view.
 * It never touches the main user's package, an MDM row or the mdmdservice refresh.
 *
 * `profile.activate` is the only path from a daemon targeting main to a daemon targeting a managed
 * profile. It validates the profile and the installed App in that user, writes nothing, and starts
 * the replacement daemon from the attached App's `sourceDir`. The old instance keeps serving until
 * the replacement requests the instance; a refusal or handoff failure leaves the old instance
 * serving. The replacement attaches to the profile user's App through the bridge provider, so
 * activating does not start the App with `am`. After the old instance exits, the main App has no
 * daemon connection; no companion session is created here.
 */
internal class ProfileHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.ProfileStatus) { profileStatus() }
        on(Methods.ProfileEnsure) { params -> ensure(params) }
        on(Methods.ProfileInstallSelf) { params -> installSelf(params) }
        on(Methods.ProfileActivate) { params -> activate(params) }
    }

    private fun profileStatus(): ProfileStatus {
        val session = mainSession(METHOD_STATUS)
        return statusOf(snapshot(session))
    }

    private fun ensure(params: ProfileEnsureParams): ProfileEnsureResult {
        ProfileRequests.requireValidEnsure(params)
        val session = mainSession(METHOD_ENSURE)
        val first = snapshot(session)
        return when (first.decision.action) {
            ProfileAction.CONFLICT -> ProfileEnsureResult(false, statusOf(first))
            ProfileAction.ADOPT -> {
                val profileId = first.profile?.userId
                    ?: throw RpcException(
                        ErrorCode.INTERNAL,
                        "the managed profile disappeared before it could be adopted",
                    )
                awaitReady(
                    devices = first.devices,
                    userId = profileId,
                    timeoutMs = params.timeoutMs,
                    startNow = false,
                )
                ProfileEnsureResult(false, statusOf(snapshot(session)))
            }
            ProfileAction.CREATE -> {
                val disallowed = disallowedPackages(session)
                val createdId = first.devices.createProfile(
                    params.name,
                    Endpoints.USER_ID,
                    disallowed.toTypedArray(),
                ) ?: throw RpcException(
                    ErrorCode.INTERNAL,
                    "the system did not create managed profile '${params.name}' " +
                        "(createProfileForUserEvenWhenDisallowed returned null)",
                )
                if (createdId <= 0 || createdId == Endpoints.USER_ID) {
                    throw RpcException(
                        ErrorCode.INTERNAL,
                        "the system created managed profile with invalid user id $createdId",
                    )
                }
                awaitReady(
                    devices = first.devices,
                    userId = createdId,
                    timeoutMs = params.timeoutMs,
                    startNow = true,
                )
                ProfileEnsureResult(true, statusOf(snapshot(session)))
            }
        }
    }

    private fun installSelf(params: ProfileInstallSelfParams): InstalledPackage {
        ProfileRequests.requireValidInstallSelf(params)
        val session = mainSession(METHOD_INSTALL_SELF)
        if (session.packageName != Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "$METHOD_INSTALL_SELF is only available to ${Endpoints.APP_PACKAGE}, " +
                    "not ${session.packageName}",
            )
        }
        val devices = ProfileDevices(runtime)
        val profiles = devices.profiles(Endpoints.USER_ID)
        val profile = profiles.firstOrNull {
            it.userId == params.profileUserId &&
                it.userId != Endpoints.USER_ID &&
                it.managed &&
                it.enabled &&
                !it.quietMode
        } ?: throw RpcException(
            ErrorCode.BAD_REQUEST,
            "user ${params.profileUserId} is not an enabled, non-quiet managed profile of " +
                "user ${Endpoints.USER_ID}",
        )
        val owner = ProfileOwnerLookup(runtime).lookup(profile.userId)
        if (!owner.ownerKnown) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the profile owner of user ${profile.userId} is unknown; " +
                    "refusing to install ${Endpoints.APP_PACKAGE}",
            )
        }
        if (owner.owner != null) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "user ${profile.userId} has profile owner ${owner.owner}; " +
                    "refusing to install ${Endpoints.APP_PACKAGE}",
            )
        }
        val packages = Packages(session.packageManager, profile.userId)
        val installed = readInstalled(packages, SIGNING_FLAGS)
        if (installed != null && signerMd5(installed) != session.signature) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "${Endpoints.APP_PACKAGE} in user ${profile.userId} is signed by a " +
                    "different certificate than the attached App",
            )
        }
        when (selfInstallPlan(installed?.longVersionCode?.toInt(), session.versionCode)) {
            SelfInstallPlan.ALREADY_INSTALLED -> {
                val info = installed
                    ?: throw RpcException(
                        ErrorCode.INTERNAL,
                        "the self-install plan expected an installed ${Endpoints.APP_PACKAGE}",
                    )
                return installedPackage(info, profile.userId)
            }
            SelfInstallPlan.REFUSE_NEWER -> throw RpcException(
                ErrorCode.BAD_REQUEST,
                "${Endpoints.APP_PACKAGE} version ${installed?.longVersionCode?.toInt()} is " +
                    "already installed in user ${profile.userId}, newer than the session version " +
                    "${session.versionCode}",
            )
            SelfInstallPlan.INSTALL -> Unit
        }
        awaitReady(
            devices = devices,
            userId = profile.userId,
            timeoutMs = params.timeoutMs,
            startNow = false,
        )
        val mainInstalled = readInstalled(Packages(session.packageManager, Endpoints.USER_ID))
        if (hasSplits(installed) || hasSplits(mainInstalled)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "installing ${Endpoints.APP_PACKAGE} from its base APK into user ${profile.userId} " +
                    "is not supported while the installed App has splits",
            )
        }
        runtime.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
        val fd = openBaseApk(session.sourceDir)
        try {
            Installer(packages, session.packageInstaller, profile.userId).installFromFds(
                listOf(fd),
                listOf(ExpectedFile(session.size, session.md5)),
                InstallMetadata(Endpoints.APP_PACKAGE, session.versionCode),
                params.timeoutMs,
            )
        } finally {
            closeQuietly(fd)
        }
        val after = readInstalled(packages)
            ?: throw RpcException(
                ErrorCode.INTERNAL,
                "installed ${Endpoints.APP_PACKAGE} in user ${profile.userId} but " +
                    "PackageManager reports it absent",
            )
        return installedPackage(after, profile.userId)
    }

    /**
     * Hands the instance to a daemon targeting the managed profile [ProfileActivateParams.profileUserId].
     *
     * The target must be an enabled, non-quiet managed child of user 0 with a known absent owner;
     * `app.tekit` in that user must be installed with the session's version and certificate and
     * without splits; and the user must be running, unlocked and not initialized=false. Every check
     * reads system state, with package facts coming from the target user's package view. A disabled
     * or quiet profile is refused rather than changed. The replacement runs
     * `DaemonMain daemon <profileUserId>` from the attached App's APK and reaches the profile App
     * through the bridge provider. Only the replacement's request for the instance lets this handler
     * schedule its exit after the reply; a failed handoff leaves this instance serving.
     */
    private fun activate(params: ProfileActivateParams) {
        ProfileRequests.requireValidActivate(params)
        val session = mainSession(METHOD_ACTIVATE)
        if (session.packageName != Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "$METHOD_ACTIVATE is only available to ${Endpoints.APP_PACKAGE}, " +
                    "not ${session.packageName}",
            )
        }
        val devices = ProfileDevices(runtime)
        val users = devices.profiles(Endpoints.USER_ID)
        val profile = users.firstOrNull { it.userId == params.profileUserId }
        ProfileActivation.profileRefusal(profile, Endpoints.USER_ID)?.let { refusal ->
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                activationMessage(refusal, params.profileUserId),
            )
        }
        val owner = ProfileOwnerLookup(runtime).lookup(params.profileUserId)
        ProfileActivation.ownerRefusal(owner)?.let { refusal ->
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                activationMessage(refusal, params.profileUserId, owner = owner),
            )
        }
        val packages = Packages(session.packageManager, params.profileUserId)
        val installedInfo = readInstalled(packages, SIGNING_FLAGS)
        val installed = installedInfo?.let {
            ActivationApp(
                versionCode = it.longVersionCode.toInt(),
                signerMd5 = signerMd5(it),
                splits = hasSplits(it),
            )
        }
        ProfileActivation.appRefusal(installed, session.versionCode, session.signature)
            ?.let { refusal ->
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    activationMessage(
                        refusal,
                        params.profileUserId,
                        installed = installed,
                        sessionVersionCode = session.versionCode,
                    ),
                )
            }
        val running = devices.isUserRunning(params.profileUserId)
        val unlocked = devices.isUserUnlocked(params.profileUserId)
        val initialized = initializedOf(devices, params.profileUserId)
        ProfileActivation.readinessRefusal(running, unlocked, initialized)?.let { refusal ->
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                activationMessage(refusal, params.profileUserId),
            )
        }
        // The replacement is started only after every check passed. It attaches to the profile
        // App itself; this instance keeps serving while that process starts and until the
        // replacement asks for the instance. A failed handoff is reported and leaves this instance
        // serving. On success the reply leaves before this process exits, which frees the lock.
        if (!runtime.restartFrom(session.sourceDir, params.profileUserId)) {
            throw RpcException(
                ErrorCode.INTERNAL,
                runtime.lastError ?: "the daemon handoff failed",
            )
        }
        runtime.scheduleExitAfterReply()
    }

    private fun activationMessage(
        refusal: ActivationRefusal,
        profileUserId: Int,
        owner: ProfileOwner? = null,
        installed: ActivationApp? = null,
        sessionVersionCode: Int? = null,
    ): String = when (refusal) {
        ActivationRefusal.NOT_MANAGED_PROFILE ->
            "user $profileUserId is not a managed profile of user ${Endpoints.USER_ID}"
        ActivationRefusal.DISABLED ->
            "managed profile $profileUserId is disabled; refusing to activate"
        ActivationRefusal.QUIET ->
            "managed profile $profileUserId is in quiet mode; refusing to activate"
        ActivationRefusal.OWNER_UNKNOWN ->
            "the profile owner of user $profileUserId is unknown; refusing to activate"
        ActivationRefusal.OWNER_PRESENT ->
            "user $profileUserId has profile owner ${owner?.owner}; refusing to activate"
        ActivationRefusal.APP_NOT_INSTALLED ->
            "${Endpoints.APP_PACKAGE} is not installed in user $profileUserId; " +
                "run profile.installSelf before activating"
        ActivationRefusal.APP_VERSION_MISMATCH ->
            "${Endpoints.APP_PACKAGE} version ${installed?.versionCode} in user $profileUserId " +
                "does not match the session version $sessionVersionCode; " +
                "run profile.installSelf before activating"
        ActivationRefusal.APP_SIGNATURE_UNREADABLE ->
            "could not read the signing certificate of ${Endpoints.APP_PACKAGE} in user " +
                "$profileUserId; refusing to activate"
        ActivationRefusal.APP_SIGNATURE_MISMATCH ->
            "${Endpoints.APP_PACKAGE} in user $profileUserId is signed by a different " +
                "certificate than the attached App"
        ActivationRefusal.APP_SPLITS ->
            "${Endpoints.APP_PACKAGE} in user $profileUserId has split APKs; reinstall the base " +
                "APK through profile.installSelf before activating"
        ActivationRefusal.USER_NOT_RUNNING ->
            "managed profile $profileUserId is not running; refusing to activate"
        ActivationRefusal.USER_NOT_UNLOCKED ->
            "managed profile $profileUserId is not unlocked; refusing to activate"
        ActivationRefusal.USER_NOT_INITIALIZED ->
            "managed profile $profileUserId is not initialized; refusing to activate"
    }

    private fun snapshot(session: AppSession): Snapshot {
        val devices = ProfileDevices(runtime)
        val users = devices.profiles(Endpoints.USER_ID)
        val profile = managedProfile(users)
        val owner = if (profile == null) {
            ProfileOwners.known(null)
        } else {
            ProfileOwnerLookup(runtime).lookup(profile.userId)
        }
        val canCreate = if (profile == null) {
            devices.canCreate(
                Endpoints.USER_ID,
                Packages(session.packageManager, Endpoints.USER_ID),
            )
        } else {
            false
        }
        val decision = ProfileRules.decide(
            Endpoints.USER_ID,
            users,
            owner.ownerKnown,
            owner.owner,
            canCreate,
        )
        val installed = profile?.let {
            readInstalled(Packages(session.packageManager, it.userId))
        }
        return Snapshot(
            devices = devices,
            profile = profile,
            owner = owner,
            decision = decision,
            installed = installed,
            running = profile?.let { devices.isUserRunning(it.userId) } ?: false,
            unlocked = profile?.let { devices.isUserUnlocked(it.userId) } ?: false,
        )
    }

    private fun statusOf(snapshot: Snapshot): ProfileStatus {
        val profile = snapshot.profile
        val installed = snapshot.installed
        return ProfileStatus(
            parentUserId = Endpoints.USER_ID,
            profileUserId = profile?.userId,
            managed = profile != null,
            ownerKnown = snapshot.owner.ownerKnown,
            owner = snapshot.owner.owner,
            enabled = profile?.enabled ?: false,
            quietMode = profile?.quietMode ?: false,
            initialized = profile?.initialized ?: false,
            running = snapshot.running,
            unlocked = snapshot.unlocked,
            packageInstalled = installed != null,
            installedVersionCode = installed?.longVersionCode?.toInt(),
            installedVersionName = installed?.installedVersionName(),
            sourceDir = installed?.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() },
            canCreate = snapshot.decision.canCreate,
            conflict = snapshot.decision.conflict,
        )
    }

    private fun managedProfile(users: List<ProfileUser>): ProfileUser? =
        users.filter { it.managed && it.userId != Endpoints.USER_ID }
            .minByOrNull { it.userId }

    private fun disallowedPackages(session: AppSession): List<String> {
        val installed = Packages(session.packageManager, Endpoints.USER_ID)
            .installedPackages(MATCH_ANY_USER or MATCH_UNINSTALLED_PACKAGES)
        return SystemPackageFilter.disallowedPackages(
            installed.map { info ->
                SystemPackage(
                    name = info.packageName,
                    isSystem = SystemPackageFilter.isSystemPackage(
                        info.applicationInfo?.flags ?: 0,
                    ),
                )
            },
        )
    }

    /**
     * Starts [userId] when needed and waits until it is running, unlocked and initialized. A
     * profile whose initialized flag cannot be read because the profile list query failed is
     * judged by its running and unlocked state; a readable false value keeps waiting. The profile
     * is left in place on every failure.
     */
    private fun awaitReady(
        devices: ProfileDevices,
        userId: Int,
        timeoutMs: Long,
        startNow: Boolean,
    ) {
        if (startNow || !isReady(devices, userId)) {
            val started = devices.startUserInBackground(userId)
            if (!started && !devices.isUserRunning(userId)) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "the system did not start managed profile $userId in the background",
                )
            }
        }
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val running = devices.isUserRunning(userId)
            val unlocked = devices.isUserUnlocked(userId)
            val initialized = initializedOf(devices, userId)
            if (running && unlocked && initialized != false) {
                return
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw RpcException(
                    ErrorCode.TIMEOUT,
                    "managed profile $userId did not become ready within ${timeoutMs}ms " +
                        "(running=$running, unlocked=$unlocked, initialized=$initialized)",
                )
            }
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
    }

    private fun isReady(devices: ProfileDevices, userId: Int): Boolean =
        devices.isUserRunning(userId) &&
            devices.isUserUnlocked(userId) &&
            initializedOf(devices, userId) != false

    /** Null means the profile list query failed, so the flag is unavailable; false means not yet. */
    private fun initializedOf(devices: ProfileDevices, userId: Int): Boolean? = try {
        val profile = devices.profiles(Endpoints.USER_ID).firstOrNull { it.userId == userId }
        if (profile == null) false else profile.initialized
    } catch (_: RpcException) {
        null
    }

    private fun readInstalled(packages: Packages, flags: Int = 0): PackageInfo? = try {
        packages.getPackageInfo(Endpoints.APP_PACKAGE, flags)
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
    }

    /** The signer fingerprint the bridge reports for the attached App; null when it cannot be read. */
    @Suppress("DEPRECATION")
    private fun signerMd5(info: PackageInfo): String? {
        val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: info.signatures?.firstOrNull()
            ?: return null
        return try {
            MessageDigest.getInstance("MD5")
                .digest(signer.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } catch (_: NoSuchAlgorithmException) {
            null
        }
    }

    private fun hasSplits(info: PackageInfo?): Boolean =
        info?.applicationInfo?.splitSourceDirs?.isNotEmpty() == true

    private fun installedPackage(info: PackageInfo, userId: Int): InstalledPackage {
        val sourceDir = info.applicationInfo?.sourceDir
        if (sourceDir.isNullOrBlank()) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "installed ${Endpoints.APP_PACKAGE} in user $userId but " +
                    "PackageManager reports no source directory",
            )
        }
        return InstalledPackage(
            packageName = Endpoints.APP_PACKAGE,
            versionCode = info.longVersionCode.toInt(),
            versionName = info.installedVersionName(),
            sourceDir = sourceDir,
        )
    }

    private fun PackageInfo.installedVersionName(): String =
        versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

    private fun openBaseApk(sourceDir: String): ParcelFileDescriptor {
        if (sourceDir.isBlank()) {
            throw RpcException(ErrorCode.INTERNAL, "the App APK path is blank")
        }
        return try {
            ParcelFileDescriptor.open(File(sourceDir), ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not open the App APK at $sourceDir: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "not allowed to read the App APK at $sourceDir: ${failure.describe()}",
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

    private fun mainSession(method: String): AppSession {
        if (runtime.targetUserId != Endpoints.USER_ID) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "$method is only available when the daemon targets the main user " +
                    "(target is ${runtime.targetUserId})",
            )
        }
        return runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
    }

    private data class Snapshot(
        val devices: ProfileDevices,
        val profile: ProfileUser?,
        val owner: ProfileOwner,
        val decision: ProfileDecision,
        val installed: PackageInfo?,
        val running: Boolean,
        val unlocked: Boolean,
    )

    private companion object {
        const val METHOD_STATUS = "profile.status"
        const val METHOD_ENSURE = "profile.ensure"
        const val METHOD_INSTALL_SELF = "profile.installSelf"
        const val METHOD_ACTIVATE = "profile.activate"
        const val POLL_INTERVAL_MS = 500L

        /** PackageManager.MATCH_ANY_USER. */
        const val MATCH_ANY_USER = 0x00400000

        /** PackageManager.MATCH_UNINSTALLED_PACKAGES. */
        const val MATCH_UNINSTALLED_PACKAGES = 0x00002000

        /** Signing info is only filled when the query asks for it. */
        @Suppress("DEPRECATION")
        const val SIGNING_FLAGS =
            PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
    }
}
