package app.tekit.protocol

/** Fixed rendezvous points shared by every process. */
object Endpoints {
    const val PROTOCOL_VERSION = 4

    const val APP_PACKAGE = "app.tekit"
    const val BRIDGE_AUTHORITY = "app.tekit.bridge"
    const val BRIDGE_METHOD_ATTACH = "attach"
    const val BRIDGE_EXTRA_BINDER = "binder"

    const val USER_ID = 0

    /** Persistent state shared by the App and teksystemd lives on shared storage, below this directory. */
    const val SDCARD_TEKIT_DIR = "/sdcard/tekit"
    const val SDCARD_STATE_DIR = "$SDCARD_TEKIT_DIR/state"
    const val SDCARD_DEPLOY_STATE_PATH = "$SDCARD_STATE_DIR/deploy.json"
    const val SDCARD_UPDATE_STATE_PATH = "$SDCARD_STATE_DIR/update.json"
    const val SDCARD_LOGS_DIR = "$SDCARD_TEKIT_DIR/logs"
    const val SDCARD_INCOMING_DIR = "$SDCARD_TEKIT_DIR/incoming"

    /** The APK of the running build, stashed before a self-update so the old build can be reinstalled. */
    const val SDCARD_ROLLBACK_APK = "$SDCARD_TEKIT_DIR/rollback.apk"

    /** All deployed files live below this directory. */
    const val TEKIT_DIR = "/data/local/tmp/tekit"

    /** The active release: tekit.apk, tekrootd, teksystemd, version.json. */
    const val CURRENT_DIR = "$TEKIT_DIR/current"

    /** A release being unpacked or validated by the updater. */
    const val STAGING_DIR = "$TEKIT_DIR/staging"

    /** The release the updater replaced last; kept for rollback. */
    const val PREVIOUS_DIR = "$TEKIT_DIR/previous"

    /**
     * Runtime state only: deployment status, temporary update status, the rootd token and short
     * lived upload files. There is deliberately no configuration here.
     */
    const val STATE_DIR = "$TEKIT_DIR/state"

    /** Log items teksystemd collects; daemon-owned, neither configuration nor state. */
    const val LOGS_DIR = "$TEKIT_DIR/logs"
    const val LOG_ITEMS_DIR = "$LOGS_DIR/items"

    /**
     * The installer pushes a release over a running one here; that release's own tekboot boots from
     * it and exchanges it with `current/` while it holds the instance. Not part of the frozen
     * layout: an old release never reads it.
     */
    const val INCOMING_DIR = "$TEKIT_DIR/incoming"

    const val CURRENT_APK = "$CURRENT_DIR/tekit.apk"
    const val ROOTD_PATH = "$CURRENT_DIR/tekrootd"
    const val SYSTEMD_SCRIPT = "$CURRENT_DIR/teksystemd"
    const val VERSION_PATH = "$CURRENT_DIR/version.json"

    /** The single deployment record: `deploy` input + `status`, written by installer/daemons. */
    const val DEPLOY_STATE_PATH = "$STATE_DIR/deploy.json"

    /**
     * The deployment record the installer pushes; tekadbd adopts it as [DEPLOY_STATE_PATH] under
     * the [DEPLOY_LOCK_NAME] lock and removes it.
     */
    const val DEPLOY_SEED_PATH = "$STATE_DIR/deploy-seed.json"

    /** Temporary self-update state; survives a daemon restart in the middle of a switch. */
    const val UPDATE_STATE_PATH = "$STATE_DIR/update.json"

    /** Rootd control token shared across teksystemd restarts. */
    const val TOKEN_PATH = "$STATE_DIR/token"

    /** stdout/stderr of the last tekrootd launch command; diagnostics only. */
    const val ROOTD_LAUNCH_LOG_PATH = "$STATE_DIR/rootd-launch.log"

    /**
     * Copies of state records taken before a format upgrade (`<name>.v<N>`), the installer's
     * `installer-<ts>/` copies and unreadable records; see `docs/upgrade.md`.
     */
    const val STATE_BACKUP_DIR = "$STATE_DIR/backup"

    const val SYSTEMD_LOCK_NAME = "teksystemd"

    /**
     * The single byte a uid-1000 peer writes to the [SYSTEMD_LOCK_NAME] socket to make the running
     * teksystemd exit; the boot entrypoint of a redeployment sends it.
     */
    const val SYSTEMD_YIELD_REQUEST = 0x59

    /**
     * The single byte the App writes to the [SYSTEMD_LOCK_NAME] socket to ask the running teksystemd
     * to attach to it again; only the peer whose uid is the App package's is served. Connecting
     * without writing probes whether an instance holds the lock.
     */
    const val SYSTEMD_ATTACH_REQUEST = 0x41
    const val ADBD_LOCK_NAME = "tekadbd"

    /**
     * Abstract socket held for one read-modify-write of `state/deploy.json` (and for adopting
     * [DEPLOY_SEED_PATH]); tekadbd and tekboot both write the record.
     */
    const val DEPLOY_LOCK_NAME = "tekdeploy"
    const val ROOTD_SOCKET_NAME = "tekrootd"

    const val APP_PROCESS = "/system/bin/app_process"

    /** teksystemd entrypoints, split by responsibility. */
    const val TEKBOOT_MAIN = "app.tekit.daemon.boot.TekbootMain"
    const val TEKDAEMON_MAIN = "app.tekit.daemon.daemon.TekdaemonMain"

    /** The shell-uid bootstrap helper that drives the engineering-mode UI. */
    const val TEKADBD_MAIN = "app.tekit.daemon.adbd.TekAdbdMain"

    /**
     * Commands typed into the engineering-mode shell. A deployment boots the release it pushed,
     * from `current/` or `incoming/`; the runtime daemon always starts from `current/`.
     */
    fun engineerBootCommand(releaseDir: String): String = "sh $releaseDir/teksystemd boot"
    const val ENGINEER_DAEMON_COMMAND = "sh $SYSTEMD_SCRIPT daemon"

    const val MDM_STORE_PACKAGE = "com.iflytek.mdmstore"
    const val MDM_SERVICE_PACKAGE = "com.iflytek.mdmservice"

    /**
     * The OEM login provider. teksystemd reads the file on demand; the App only watches the URI to
     * notice a user switch.
     */
    const val IFLYLOGIN_AUTHORITY = "com.iflytek.iflylogin.userdata"
    const val IFLYLOGIN_FILE = "cylogin.json"
    const val IFLYLOGIN_URI = "content://$IFLYLOGIN_AUTHORITY/$IFLYLOGIN_FILE"

    /** Stable path of the network module's private API on api.changyan.com:44752. */
    const val PRIVATE_API_PATH = "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b"
    const val NETWORK_PRIVATE_PORT = 44752
    const val NETWORK_HOST = "api.changyan.com"

    /** Other OEM cloud hosts the MITM intercepts. */
    const val XKTPTAPI_HOST = "xktptapi.changyan.com"
    const val DCP_HOST = "dcp.changyan.com"

    /**
     * The in-process passthrough listener: the App posts one `PassthroughRequest` frame per MDM
     * request and the listener relays it through the boot network when one is present, otherwise it
     * requests the origin directly.
     */
    const val PASSTHROUGH_PATH = "/passthrough"
    const val PASSTHROUGH_TOKEN_HEADER = "X-Tekit-Token"

    /** MDM APK download location; compiled in, never configured. */
    const val DOWNLOAD_SCHEME = "https"
    const val DOWNLOAD_HOST = NETWORK_HOST
    const val DOWNLOAD_PATH_PREFIX = "/tekit/apk/"

    fun downloadUrl(md5: String): String = "$DOWNLOAD_SCHEME://$DOWNLOAD_HOST$DOWNLOAD_PATH_PREFIX$md5.apk"

    const val NETWORK_STATUS_URL = "https://$NETWORK_HOST:$NETWORK_PRIVATE_PORT$PRIVATE_API_PATH/status"
    const val NETWORK_PASSTHROUGH_URL = "wss://$NETWORK_HOST:$NETWORK_PRIVATE_PORT$PRIVATE_API_PATH/passthrough"
    const val NETWORK_STATUS_REQUIRED_NETWORK = "tekit"
    const val NETWORK_ROLE_BOOT = "boot"
    const val NETWORK_ROLE_DEVICE = "device"

    /** MDM cloud endpoint that carries the application list. */
    const val MDM_APP_LIST_PATH = "/mdm/dev/queryApplicationByConditionV7"
    const val MDM_APP_LIST_URL = "https://$NETWORK_HOST$MDM_APP_LIST_PATH"

    /**
     * The mdmservice application-list provider. Rows written through it land in mdmservice's own
     * database; the keys below are the writable camelCase column names.
     */
    const val MDM_APP_INFO_AUTHORITY = "com.iflytek.mdmservice.provider.AppInfoProvider"
    const val MDM_APP_INFO_URI = "content://$MDM_APP_INFO_AUTHORITY/policy"
    const val MDM_APP_INFO_APP_ID = "appId"
    const val MDM_APP_INFO_NAME = "name"
    const val MDM_APP_INFO_ICON = "icon"
    const val MDM_APP_INFO_PACKAGE_NAME = "packageName"
    const val MDM_APP_INFO_DOWNLOAD_URL = "downloadUrl"
    const val MDM_APP_INFO_TYPE = "type"
    const val MDM_APP_INFO_SIZE = "size"
    const val MDM_APP_INFO_VERSION_CODE = "versionCode"
    const val MDM_APP_INFO_VERSION_NAME = "versionName"
    const val MDM_APP_INFO_IS_LIMIT_VERSION = "isLimitVersion"
    const val MDM_APP_INFO_APP_SIGNATURE = "appSignature"
    const val MDM_APP_INFO_MD5 = "md5"
    const val MDM_APP_INFO_INSTALL_TIME = "installTime"
    const val MDM_APP_INFO_UNINSTALL_TIME = "uninstallTime"
    const val MDM_APP_INFO_RATING = "rating"

    const val MDM_STORE_DB = "/data/user/0/$MDM_STORE_PACKAGE/databases/mdm_store.db"
    const val MDM_SERVICE_DB = "/data/user/0/$MDM_SERVICE_PACKAGE/databases/mdm_db"

    /**
     * `Settings.Global` list of packages the OEM framework lets be installed without a user prompt,
     * delimited and bounded by semicolons (`;a;b;`). teksystemd adds the target package before each
     * install and leaves it there.
     */
    const val INSTALL_WHITELIST_KEY = "install_whitelist"

    /** The installer package the OEM framework trusts for a silent install session. */
    const val PACKAGE_INSTALLER_PACKAGE = "com.android.packageinstaller"

    const val MDM_ADMIN_PACKAGE = "com.iflytek.mdmadmin"
    const val MDM_ADMIN_LOGIN_ACTIVITY = "$MDM_ADMIN_PACKAGE/$MDM_ADMIN_PACKAGE.ui.LoginActivity"

    const val MDM_REFRESH_RECEIVER = "$MDM_SERVICE_PACKAGE/com.iflytek.mdmservice.receiver.MdmRefeshServiceData"
    const val ACTION_REFRESH_SERVICE_DATA = "com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA"

    /**
     * The mdmservice helper-policy provider. Writing a row through it both persists it in mdmservice's
     * own database (so its UID owns the write) and notifies its policy observer, which merges the
     * sources and re-applies the device policy. tekit owns exactly the row whose `DEVICE` equals
     * [MDM_USB_DEBUG_DEVICE_POLICY]; it never touches other rows.
     */
    const val MDM_POLICY_HELPER_AUTHORITY = "com.iflytek.mdmservice.provider.PolicyHelperProvider"
    const val MDM_POLICY_HELPER_URI = "content://$MDM_POLICY_HELPER_AUTHORITY/policy"

    /** `HELPER_POLICY` columns/keys: the provider's insert reads the lowercase keys, delete selects the column. */
    const val MDM_POLICY_DEVICE_COLUMN = "DEVICE"
    const val MDM_POLICY_DEVICE_KEY = "device"
    const val MDM_POLICY_TYPE_KEY = "type"

    /** Helper policy type that is read when > 0 (`HelperPolicyType.HELPER_POLICY_USB_ENABLE`). */
    const val MDM_HELPER_POLICY_TYPE = 1

    /**
     * tekit's device-policy payload allowing USB (component 3) and ADB (component 19). The OEM writes
     * unquoted integer keys and reads them back as integers, so this matches that shape exactly; the
     * same literal identifies tekit's row for removal.
     */
    const val MDM_USB_DEBUG_DEVICE_POLICY = "{3:1,19:1}"

    /**
     * tekit's device-policy payload allowing Bluetooth (component 2). Same shape and provider as
     * [MDM_USB_DEBUG_DEVICE_POLICY], in its own helper-policy row so the Bluetooth switch owns it
     * alone; the same literal identifies tekit's row for removal.
     */
    const val MDM_BLUETOOTH_DEVICE_POLICY = "{2:1}"

    const val ENGINEER_MODE_PACKAGE = "com.sprd.engineermode"
    const val ENGINEER_MODE_ACTIVITY = "$ENGINEER_MODE_PACKAGE.EngineerModeActivity"
    const val CMD_SKT = "cmd_skt"
    const val CMD_SERVICE_PROPERTY = "persist.sys.cmdservice.enable"
    const val CMD_SERVICE_ENABLED = "enable"

    /**
     * `Settings.Secure`/`Settings.Global` keys: always-on VPN and lockdown (ensure engine), and
     * `adb_enabled` (USB-debugging ensure).
     */
    const val SETTING_ALWAYS_ON_VPN_APP = "always_on_vpn_app"
    const val SETTING_ALWAYS_ON_VPN_LOCKDOWN = "always_on_vpn_lockdown"
    const val SETTING_ADB_ENABLED = "adb_enabled"
    const val SETTING_PERSISTENT_APP_WHITE_LIST = "persistent_app_white_list"
    const val DOCUMENTS_UI_PACKAGE = "com.android.documentsui"

    const val APP_OP_ACTIVATE_VPN = "android:activate_vpn"
    const val ASSISTANT_COMPONENT = "$APP_PACKAGE/$APP_PACKAGE.AssistantActivity"
}
