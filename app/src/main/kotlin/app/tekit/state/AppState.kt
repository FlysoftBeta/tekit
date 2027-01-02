package app.tekit.state

import app.tekit.logs.LogFilter
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.DevicePolicyUpdate
import app.tekit.protocol.UpdatePhase
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * The runtime state owned by the App. It is the only persisted product state; the daemon keeps a
 * derived copy and never reads this file.
 */
@Serializable
data class AppState(
    val version: Int = AppStateCodec.CURRENT_VERSION,
    val config: AppConfig = AppConfig(),
    /** The App is in the dehydrated suspension and only the hydration flow may run. */
    val notHydrated: Boolean = false,
    val managedApps: List<String> = emptyList(),
    val mdmScope: List<String> = emptyList(),
    val installClaims: List<InstallClaim> = emptyList(),
    /** Stable disguise package and its cached display values, keyed by tekit-owned package. */
    val mdmDisguises: Map<String, MdmDisguiseAssignment> = emptyMap(),
    /** Owned packages whose cached disguise still has to be applied to their catalogue row. */
    val mdmDisguisePending: List<String> = emptyList(),
    val blockedSystemApps: List<String> = emptyList(),
    val display: DisplayState = DisplayState(),
    val update: UpdateState = UpdateState(),
    /** The filter the log page was left with. */
    val logFilter: LogFilter = LogFilter(),
)

@Serializable
data class MdmDisguiseAssignment(
    val targetPackage: String,
    val name: String,
    val iconUrl: String? = null,
)

/** User intent. [toDevicePolicyUpdate] selects the configuration enforced by the daemon. */
@Serializable
data class AppConfig(
    val blockTelemetry: Boolean = true,
    val useLocalPolicy: Boolean = true,
    val localPolicy: LocalPolicyConfig = LocalPolicyConfig(),
    val usbDebugging: Boolean = false,
    val allowDocumentsUi: Boolean = false,
    val allowBluetooth: Boolean = false,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val autoStopOemComponents: Boolean = true,
    val alwaysRunApps: List<String> = emptyList(),
    val autoActivation: Boolean = true,
    val allowActionKeyUninstall: Boolean = false,
    val findProcess: Boolean = false,
    val logCollect: LogCollectConfig = LogCollectConfig(),
) {
    /**
     * The policy the daemon enforces. Telemetry, local policy, auto-activation, process lookup and
     * log collection are App-side concerns and stay in the App.
     */
    fun toDevicePolicyUpdate(managedApps: List<String>? = null): DevicePolicyUpdate {
        val persistentApps = managedApps?.let { scope ->
            val managed = scope.toSet()
            alwaysRunApps.map(String::trim).filter { it in managed }.distinct()
        } ?: alwaysRunApps
        return DevicePolicyUpdate(
            policy = DevicePolicy(
                usbDebugging = usbDebugging,
                allowDocumentsUi = allowDocumentsUi,
                allowBluetooth = allowBluetooth,
                vpnEnabled = true,
                alwaysRunApps = persistentApps,
            ),
            autoStopOemComponents = autoStopOemComponents,
            managedApps = managedApps,
        )
    }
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
