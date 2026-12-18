package app.tekit.state

import app.tekit.logs.LogFilter
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.UpdatePhase
import kotlinx.serialization.Serializable

/**
 * The main-user Companion setup intent owned by the App.
 *
 * [PENDING] means a setup is owed; [DONE] means the setup completed and an external removal is not
 * re-created automatically, though an explicit setup retry can repair it; [REMOVED] means the user
 * removed the main Companion and only the explicit setup retry or a fresh install sets it up again.
 */
@Serializable
enum class CompanionSetupIntent {
    PENDING,
    DONE,
    REMOVED,
}

/**
 * The Primary's product state. It is the only persisted product state; the daemon keeps a derived
 * copy and never reads this file. The Companion holds the same type as an in-memory default.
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
)

/** User intent. The daemon only receives [toDevicePolicy]; the remaining fields stay in the App. */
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
) {
    /**
     * The policy the daemon enforces. Telemetry, local policy, process lookup and log collection
     * are App-side concerns absent from [DevicePolicy]; [autoActivation] is the App intent the
     * daemon mirrors to the main user, and [vpnEnabled] is the persisted switch owned by
     * [AppState.vpnWanted].
     */
    fun toDevicePolicy(vpnEnabled: Boolean): DevicePolicy =
        DevicePolicy(
            usbDebugging = usbDebugging,
            allowDocumentsUi = allowDocumentsUi,
            allowBluetooth = allowBluetooth,
            vpnEnabled = vpnEnabled,
            autoActivation = autoActivation,
            alwaysRunApps = alwaysRunApps,
        )
}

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

@Serializable
data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val targetVersionCode: Int = 0,
    val targetMd5: String = "",
    val startedAt: Long = 0,
    /** Why a settled update did not complete; null while a run is open or after success. */
    val detail: String? = null,
)
