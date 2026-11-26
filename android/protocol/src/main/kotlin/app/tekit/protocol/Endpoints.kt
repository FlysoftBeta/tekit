package app.tekit.protocol

/** Fixed rendezvous points shared by every process. */
object Endpoints {
    const val PROTOCOL_VERSION = 2

    const val APP_PACKAGE = "app.tekit"
    const val BRIDGE_AUTHORITY = "app.tekit.bridge"
    const val BRIDGE_METHOD_ATTACH = "attach"
    const val BRIDGE_EXTRA_BINDER = "binder"

    const val USER_ID = 0
    const val OWNER_USER_ID = 0

    /** All deployed files live below this directory. */
    const val TEKIT_DIR = "/data/local/tmp/tekit"

    /** The active release: tekit.apk, tekrootd, teksystemd, version.json. */
    const val CURRENT_DIR = "$TEKIT_DIR/current"

    /** A release being unpacked or validated by the updater. */
    const val STAGING_DIR = "$TEKIT_DIR/staging"

    /** The release the updater replaced last; kept for rollback. */
    const val PREVIOUS_DIR = "$TEKIT_DIR/previous"

    /** Everything writable at runtime. Owned by uid 2000 so rootd can write it for systemd. */
    const val STATE_DIR = "$TEKIT_DIR/state"

    const val CURRENT_APK = "$CURRENT_DIR/tekit.apk"
    const val ROOTD_PATH = "$CURRENT_DIR/tekrootd"
    const val SYSTEMD_SCRIPT = "$CURRENT_DIR/teksystemd"
    const val VERSION_PATH = "$CURRENT_DIR/version.json"

    /** Pushed by the boot installer; read by teksystemd. */
    const val BOOTSTRAP_CONFIG_PATH = "$STATE_DIR/bootstrap.json"

    /** Written by teksystemd during bootstrap; polled by the boot installer. */
    const val STATE_PATH = "$STATE_DIR/state.json"

    /** Rootd control token shared across teksystemd restarts. */
    const val TOKEN_PATH = "$STATE_DIR/token"

    /** Extracted update package before it is verified. */
    const val UPDATE_INCOMING_PATH = "$STAGING_DIR/incoming.tar.zst"

    const val UI_AUTOMATOR_JAR_PATH = "$TEKIT_DIR/ui.jar"
    const val UI_DUMP_PATH = "$TEKIT_DIR/ui.xml"

    const val SYSTEMD_LOCK_NAME = "teksystemd"
    const val ROOTD_SOCKET_NAME = "tekrootd"

    const val APP_PROCESS = "/system/bin/app_process"
    const val SYSTEMD_MAIN = "app.tekit.daemon.systemd.SystemdMain"
    const val STORE_HELPER_MAIN = "app.tekit.daemon.helper.StoreDbHelper"
    const val SERVICE_HELPER_MAIN = "app.tekit.daemon.helper.ServiceDbHelper"

    const val MDM_STORE_PACKAGE = "com.iflytek.mdmstore"
    const val MDM_SERVICE_PACKAGE = "com.iflytek.mdmservice"

    /** Stable path of the network module's private API on api.changyan.com:44752. */
    const val PRIVATE_API_PATH = "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b"
    const val NETWORK_PRIVATE_PORT = 44752
    const val NETWORK_HOST = "api.changyan.com"
    const val NETWORK_STATUS_URL = "https://$NETWORK_HOST:$NETWORK_PRIVATE_PORT$PRIVATE_API_PATH/status"
    const val NETWORK_STATUS_REQUIRED_NETWORK = "tekit"

    const val MDM_STORE_DB = "/data/user/0/$MDM_STORE_PACKAGE/databases/mdm_store.db"
    const val MDM_SERVICE_DB = "/data/user/0/$MDM_SERVICE_PACKAGE/databases/mdm_db"

    const val MDM_SDK_SERVICE = "$MDM_SERVICE_PACKAGE/com.iflytek.mdmservice.service.MdmSdkService"
    const val MDM_SDK_INTERFACE = "com.iflytek.mdmservice.IMdmInterface"
    const val MDM_SDK_SILENT_INSTALL_TRANSACTION = 6
    const val MDM_REFRESH_RECEIVER = "$MDM_SERVICE_PACKAGE/com.iflytek.mdmservice.receiver.MdmRefeshServiceData"
    const val ACTION_REFRESH_SERVICE_DATA = "com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA"

    const val ENGINEER_MODE_PACKAGE = "com.sprd.engineermode"
    const val ENGINEER_MODE_ACTIVITY = "$ENGINEER_MODE_PACKAGE.EngineerModeActivity"
    const val CMD_SKT = "cmd_skt"
    const val CMD_SERVICE_PROPERTY = "persist.sys.cmdservice.enable"
    const val CMD_SERVICE_ENABLED = "enable"

    /** Always-on VPN and app-op keys the permission guard enforces. */
    const val SETTING_ALWAYS_ON_VPN_APP = "always_on_vpn_app"
    const val SETTING_ALWAYS_ON_VPN_LOCKDOWN = "always_on_vpn_lockdown"
    const val APP_OP_ACTIVATE_VPN = "android:activate_vpn"
    const val ASSISTANT_COMPONENT = "$APP_PACKAGE/$APP_PACKAGE.AssistantActivity"
}
