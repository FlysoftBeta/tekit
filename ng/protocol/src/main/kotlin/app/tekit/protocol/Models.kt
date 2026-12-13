package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The strict wire DTOs. They are decoded with [WireJson], so every field is required unless the
 * contract marks it optional; there are no compatibility defaults.
 */

@Serializable
data class HelloResult(
    val protocolVersion: Int,
    val daemonVersionCode: Int,
    val pid: Int,
    val uid: Int,
    val state: DaemonState,
)

@Serializable
enum class DaemonState {
    STARTING,
    SERVING,
    EXCLUSIVE,
    STOPPING,
}

@Serializable
data class DaemonStatus(
    val protocolVersion: Int,
    val pid: Int,
    val uid: Int,
    val state: DaemonState,
    val daemonVersionCode: Int,
    val appUid: Int,
    val appConnected: Boolean,
    val selfRegistered: Boolean,
    val cgroupDetached: Boolean,
    val lastError: String?,
)

@Serializable
data class DevicePolicy(
    val usbDebugging: Boolean,
    val allowDocumentsUi: Boolean,
    val allowBluetooth: Boolean,
    val blockVpnConsent: Boolean,
    val alwaysRunApps: List<String>,
)

@Serializable
data class PermissionSnapshot(
    val accessibility: Boolean,
    val vpnAppOp: Boolean,
    val alwaysOnVpn: Boolean,
    val lockdown: Boolean,
)

@Serializable
data class StartActivityParams(val component: String)

@Serializable
data class DisplayBaselineParams(val measure: Boolean)

@Serializable
data class DisplayBaseline(val density: Int)

@Serializable
data class DisplayDensityParams(val density: Int)

@Serializable
data class DisplayTrial(val previousDensity: Int)

@Serializable
data class IflyLoginState(
    val userId: String = "",
    val schoolId: String = "",
    val classId: String = "",
) {
    val loggedIn: Boolean get() = userId.isNotEmpty() && userId != "0"
}

/** One `APP_INFO` row. [rating] is a Float and [appId] a Long because the provider stores them so. */
@Serializable
data class MdmRow(
    val appId: Long,
    val name: String,
    val iconUrl: String? = null,
    val packageName: String,
    val downloadUrl: String,
    val type: Int,
    val size: Long,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val rating: Float,
)

/** The row to write and how long the install may take; the APK files travel as AIDL descriptors. */
@Serializable
data class MdmInstallParams(
    val row: MdmRow,
    val timeoutMs: Long,
)

@Serializable
data class PackageParams(val packageName: String)

@Serializable
data class MdmReconcileParams(
    val scope: List<String>,
    val managed: List<String>,
)

@Serializable
data class MdmReconcileResult(
    val deleted: Int,
    val rows: Int,
    val missing: List<String>,
)

/** The self update to install; the APK travels as the AIDL file descriptor. */
@Serializable
data class UpdateInstallParams(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val timeoutMs: Long,
)

@Serializable
enum class UpdatePhase {
    IDLE,
    INSTALLING,
    INSTALLED,
    COMPLETE,
    FAILED,
}

@Serializable
data class UpdateStatus(
    val phase: UpdatePhase,
    val targetVersionCode: Int,
    val detail: String? = null,
)

@Serializable
enum class TeardownStep {
    @SerialName("uninstall_apps") UNINSTALL_APPS,
    @SerialName("mdm_rows") MDM_ROWS,
    @SerialName("mdm_policy") MDM_POLICY,
    @SerialName("system") SYSTEM,
    @SerialName("uninstall_self") UNINSTALL_SELF,
}

@Serializable
data class TeardownParams(
    val steps: List<TeardownStep>,
    val managedApps: List<String>,
    val mdmPackages: List<String>,
)

@Serializable
data class TeardownFailure(val step: TeardownStep, val error: RpcError)

@Serializable
data class TeardownResult(val failures: List<TeardownFailure>)
