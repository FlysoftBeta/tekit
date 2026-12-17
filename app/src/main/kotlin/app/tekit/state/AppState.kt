package app.tekit.state

import app.tekit.logs.LogFilter
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.UpdatePhase
import kotlinx.serialization.Serializable

/**
 * The Primary's product state. It is the only persisted product state; the daemon keeps a derived
 * copy and never reads this file. The Companion holds the same type as an in-memory default.
 */
@Serializable
data class AppState(
    val version: Int = 2,
    val config: AppConfig = AppConfig(),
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
    /** The hold-length thresholds that classify an AI-key press. */
    val aiKey: AiKeyConfig = AiKeyConfig(),
    /** The AI-key hold clears `Settings.Secure.assistant`; this is the inverse switch. */
    val assistantEnabled: Boolean = true,
    /** Whether holding the AI key toggles the assistant silently or also shows a toast. */
    val aiKeyToast: Boolean = true,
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
            assistantEnabled = assistantEnabled,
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

/** Hold-length thresholds of the AI key: ignore below [ignoreSeconds], unlock inside the window, lock otherwise. */
@Serializable
data class AiKeyConfig(
    val ignoreSeconds: Int = 2,
    val unlockMinSeconds: Int = 60,
    val unlockMaxSeconds: Int = 600,
) {
    /** The thresholds in milliseconds; negative values are treated as zero. */
    fun thresholdsMs(): Triple<Long, Long, Long> {
        val ignore = ignoreSeconds.coerceAtLeast(0).toLong() * 1_000L
        val min = unlockMinSeconds.coerceAtLeast(0).toLong() * 1_000L
        val max = unlockMaxSeconds.coerceAtLeast(0).toLong() * 1_000L
        return Triple(ignore, min, max)
    }
}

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
