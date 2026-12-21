package app.tekit.state

import app.tekit.logs.LogFilter
import app.tekit.protocol.DevicePolicy
import kotlinx.serialization.Serializable

/**
 * The main-user Companion setup intent owned by the App.
 *
 * [PENDING] requests automatic setup. [DONE] records a completed setup. [MANUAL_ONLY] disables
 * automatic setup when the user skips it during installation or requests removal, independent of
 * the Main User installation state.
 */
@Serializable
enum class CompanionSetupIntent {
    PENDING,
    DONE,
    MANUAL_ONLY,
}

@Serializable
enum class DockOpenMode {
    OFF,
    HOME,
    OVERLAY,
}

/**
 * Primary owns the product record. Daemon receives [DevicePolicy] and an authorized
 * Companion can query [SharedPrimaryPreferences].
 */
@Serializable
data class AppState(
    val version: Int = 3,
    val config: AppConfig = AppConfig(),
    /**
     * The main Companion setup intent. The constructor default is the safe
     * [CompanionSetupIntent.DONE]; a fresh install seeds [CompanionSetupIntent.PENDING] before its
     * record is used.
     */
    val companionSetupIntent: CompanionSetupIntent = CompanionSetupIntent.DONE,
    /** The user wants the VPN enabled; only the Network page's master switch changes it. */
    val vpnWanted: Boolean = true,
    val managedApps: List<String> = emptyList(),
    val mdmScope: List<String> = emptyList(),
    val installClaims: List<InstallClaim> = emptyList(),
    val appListBlocklist: List<String> = emptyList(),
    val display: DisplayState = DisplayState(),
    val update: UpdateState = UpdateState(),
    /** The filter the log page was left with. */
    val logFilter: LogFilter = LogFilter(),
    /** A fresh Primary record awaits its first Settings preparation or explicit config save. */
    val installerConfigPending: Boolean = false,
    /** Whether Primary last confirmed the Main User Companion was installed. */
    val companionInstalled: Boolean = false,
    val dockOpenMode: DockOpenMode = DockOpenMode.OFF,
) {
    /** Controls both the Assistant assignment and Dock requests from a live Companion. */
    internal val homeDockEnabled: Boolean
        get() = dockOpenMode == DockOpenMode.HOME && companionInstalled

    /**
     * Primary submits these settings to Daemon for Main User policy reconciliation.
     * VPN intent travels through the cross-profile session. Primary handles telemetry,
     * local policy, process lookup configuration and log collection locally.
     */
    fun toDevicePolicy(): DevicePolicy =
        DevicePolicy(
            usbDebugging = config.usbDebugging,
            allowDocumentsUi = config.allowDocumentsUi,
            allowBluetooth = config.allowBluetooth,
            autoActivation = config.autoActivation,
            alwaysRunApps = config.alwaysRunApps,
            dockAssistant = homeDockEnabled,
        )
}

/** User intent. Daemon receives the subset in [AppState.toDevicePolicy]. */
@Serializable
data class AppConfig(
    val blockTelemetry: Boolean = true,
    val useLocalPolicy: Boolean = true,
    val localPolicy: LocalPolicyConfig = LocalPolicyConfig(),
    val usbDebugging: Boolean = false,
    val allowDocumentsUi: Boolean = false,
    val allowBluetooth: Boolean = false,
    val alwaysRunApps: List<String> = emptyList(),
    val autoActivation: Boolean = true,
    val findProcess: Boolean = false,
    val logCollect: LogCollectConfig = LogCollectConfig(),
)

@Serializable
data class LocalPolicyConfig(
    val teaManage: Boolean = true,
    val userStrategy: Boolean = true,
    val devStrategy: Boolean = true,
    val wobSite: Boolean = true,
    val appSite: Boolean = true,
)

@Serializable
data class LogCollectConfig(
    val enabled: Boolean = false,
    val bootTrigger: Boolean = false,
    val keywords: List<String> = emptyList(),
    val presets: List<String> = emptyList(),
    /** The lines each trigger stores, keyed by trigger; a trigger without an entry uses the default. */
    val windows: Map<String, LogWindow> = emptyMap(),
    /** The size of the log buffer file. */
    val bufferMegabytes: Int = 64,
)

/** How many logcat lines a trigger stores: [before] it, null for the whole system buffer, and [after] it. */
@Serializable
data class LogWindow(
    val before: Int? = 1_000,
    val after: Int = 500,
) {
    companion object {
        const val MAX_BEFORE = 10_000
    }
}

/** An install that was started but whose result is not known yet; reconciled on the next run. */
@Serializable
data class InstallClaim(
    val packageName: String,
    val versionCode: Int,
    val claimedAt: Long,
)

@Serializable
data class DisplayState(
    val baseDensity: Int? = null,
    val targetDensity: Int? = null,
    val trial: DisplayTrialState? = null,
)

/** A density change the user has not confirmed yet; used to roll back after a daemon restart. */
@Serializable
data class DisplayTrialState(
    val density: Int,
    val startedAt: Long,
)

/** Phase of Primary's self-update record. */
@Serializable
enum class UpdatePhase {
    IDLE,
    INSTALLING,
    INSTALLED,
    COMPLETE,
    FAILED,
}

@Serializable
data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val targetVersionCode: Int = 0,
    val targetMd5: String = "",
    val startedAt: Long = 0,
    /** Why a settled update did not complete; null while a run is open or after success. */
    val detail: String? = null,
    val targetProductVersion: String = "",
) {
    val awaitingConfirmation: Boolean
        get() = phase == UpdatePhase.INSTALLING || phase == UpdatePhase.INSTALLED
}
