package app.tekit.protocol

/**
 * Identifiers shared by every process. They are wire-visible: changing one changes the bridge or the
 * OEM contract, so every peer must change in the same release.
 */
object Endpoints {
    const val APP_PACKAGE = "app.tekit"
    const val USER_ID = 0
    const val USER_ID_RANGE = 100_000
    const val MAX_USER_ID = 99_999
    const val SYSTEM_UID = 1000
    const val SHELL_UID = 2000
    const val BRIDGE_AUTHORITY = "app.tekit.bridge"
    const val BRIDGE_METHOD_ATTACH = "attach"
    const val BRIDGE_EXTRA_DAEMON = "daemon"
    const val BRIDGE_EXTRA_PRODUCT_VERSION = "productVersion"
    const val BRIDGE_EXTRA_PID = "pid"
    const val BRIDGE_EXTRA_UID = "uid"
    const val BRIDGE_REPLY_PACKAGE_MANAGER = "packageManager"
    const val BRIDGE_REPLY_PACKAGE_INSTALLER = "packageInstaller"
    const val BRIDGE_REPLY_WINDOW_MANAGER = "windowManager"
    const val BRIDGE_REPLY_ACTIVITY_TASK_MANAGER = "activityTaskManager"
    const val BRIDGE_REPLY_USAGE_STATS_MANAGER = "usageStatsManager"
    const val BRIDGE_REPLY_APP_UID = "appUid"
    const val BRIDGE_REPLY_APP_USER_ID = "userId"
    const val BRIDGE_REPLY_PACKAGE = "packageName"
    const val BRIDGE_REPLY_SOURCE_DIR = "sourceDir"
    const val BRIDGE_REPLY_PROCESS_SOURCE_DIR = "processSourceDir"
    const val BRIDGE_REPLY_VERSION_CODE = "versionCode"
    const val BRIDGE_REPLY_PRODUCT_VERSION = "productVersion"
    const val BRIDGE_REPLY_VERSION_NAME = "versionName"
    const val BRIDGE_REPLY_SIGNATURE = "signature"
    const val BRIDGE_REPLY_MD5 = "md5"
    const val BRIDGE_REPLY_SIZE = "size"
    const val INSTANCE_LOCK_NAME = "app.tekit.daemon"
    const val DAEMON_NICE_NAME = "tekit-daemon"
    const val BOOTSTRAP_NICE_NAME = "tekit-adb"
    const val EXTRA_INSTALLER_APP_CONFIG = "app.tekit.installer.APP_CONFIG"
    const val EXTRA_INSTALL_COMPANION = "app.tekit.installer.INSTALL_COMPANION"
    const val EXTRA_PRIMARY_STARTUP_REQUEST = "app.tekit.installer.PRIMARY_STARTUP_REQUEST"
    const val PRIMARY_STARTUP_AUTHORITY = "app.tekit.primary-startup"
    const val PRIMARY_STARTUP_METHOD = "receipt"
    const val PRIMARY_STARTUP_RECEIPT = "receipt"
    const val PRIMARY_STARTUP_PREPARATION_FAILED = "preparationFailed"
    const val PRIMARY_STARTUP_TIMEOUT_MS = 30_000L
    const val PRIMARY_DAEMON_SESSION_METHOD = "daemonSession"
    const val PRIMARY_DAEMON_READY_USER = "readyUserId"
    const val ENGINEER_MODE_PACKAGE = "com.sprd.engineermode"
    const val ENGINEER_MODE_ACTIVITY = "com.sprd.engineermode.EngineerModeActivity"
    const val ACCESSIBILITY_COMPONENT = "app.tekit/app.tekit.EngineerModeActivationService"
    const val MDM_SERVICE_PACKAGE = "com.iflytek.mdmservice"
    const val MDM_SERVICE_APP_INFO_AUTHORITY = "com.iflytek.mdmservice.provider.AppInfoProvider"
    const val MDM_SERVICE_HELPER_AUTHORITY = "com.iflytek.mdmservice.provider.PolicyHelperProvider"
    const val MDM_STORE_PACKAGE = "com.iflytek.mdmstore"
    const val MDM_ADMIN_PACKAGE = "com.iflytek.mdmadmin"
    const val IFly_LOGIN_AUTHORITY = "com.iflytek.iflylogin.userdata"
    const val PACKAGE_INSTALLER_PACKAGE = "com.android.packageinstaller"
    const val INSTALL_WHITELIST_KEY = "install_whitelist"

    /**
     * `Settings.Global` key where Bootstrap, running as the ADB shell user, records the provisioned
     * work profile user ID.
     */
    const val MANAGED_PROFILE_USER_KEY = "tekit_managed_profile_user"

    /** Parses a profile user ID in `1..MAX_USER_ID` written as a canonical ASCII decimal string. */
    fun parseManagedProfileUserId(raw: String?): Int? =
        raw?.toIntOrNull()?.takeIf { it in 1..MAX_USER_ID && raw == it.toString() }

    /**
     * `Settings.Global` key holding the `BOOT_COUNT` string observed when the user stopped the
     * daemon. The companion auto activation compares it with the current boot count and stays
     * suppressed for that boot. The daemon writes it before `system.stop` shuts down.
     */
    const val AUTO_ACTIVATION_SUPPRESSION_KEY = "tekit_auto_activation_suppressed_boot"

    /**
     * `Settings.Global` key of the main user that mirrors `DevicePolicy.autoActivation` from the
     * managed App's policy. The main-scope ensure pass writes `1` or `0`; the Companion automatic
     * activation reads it. A missing value means disabled.
     */
    const val AUTO_ACTIVATION_ENABLED_KEY = "tekit_auto_activation_enabled"
    const val SELF_APP_ID = 1922656L
    const val SELF_DOWNLOAD_PREFIX = "https://api.changyan.com/tekit/apk/"

    /**
     * The boot host's private status API. The device proves it reaches the boot network by reading
     * this over TLS with the rewriter certificate pinned; the boot rewriter serves it on
     * [NETWORK_PRIVATE_PORT]. The path must stay identical in `boot/rewriter/private.js`.
     */
    const val PRIVATE_API_PATH = "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b"
    const val NETWORK_HOST = "api.changyan.com"
    const val NETWORK_PRIVATE_PORT = 44752
    const val NETWORK_STATUS_URL =
        "https://$NETWORK_HOST:$NETWORK_PRIVATE_PORT$PRIVATE_API_PATH/status"

    /**
     * The boot host's private request passthrough. The App uses it when the boot network is present,
     * because the public listener deliberately answers the V7 application-list route with 403. The
     * path must stay identical in `boot/rewriter/private.js`.
     */
    const val NETWORK_PASSTHROUGH_PATH = "$PRIVATE_API_PATH/passthrough"
    const val NETWORK_PASSTHROUGH_URL =
        "https://$NETWORK_HOST:$NETWORK_PRIVATE_PORT$NETWORK_PASSTHROUGH_PATH"
    const val NETWORK_STATUS_NETWORK = "tekit"
    const val NETWORK_STATUS_ROLE = "boot"
    const val NETWORK_STATUS_VERSION = 1
}
