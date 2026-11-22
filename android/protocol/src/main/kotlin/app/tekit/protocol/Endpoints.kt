package app.tekit.protocol

/** Fixed rendezvous points shared by every process. */
object Endpoints {
    const val PROTOCOL_VERSION = 1

    const val APP_PACKAGE = "app.tekit"
    const val BRIDGE_AUTHORITY = "app.tekit.bridge"
    const val BRIDGE_METHOD_ATTACH = "attach"
    const val BRIDGE_EXTRA_BINDER = "binder"

    const val ADB_SOCKET_PATH = "/data/local/tmp/tekit-adb-eng.sock"
    const val CMDSRV_SOCKET_NAME = "tekit-cmdsrv"
    const val ENG_LOCK_NAME = "tekit-eng"

    /** Pushed by the boot installer; read by eng at startup. */
    const val BOOTSTRAP_CONFIG_PATH = "/data/local/tmp/tekit-bootstrap.json"

    /** Pushed by the boot installer; served by eng's local APK listener during bootstrap. */
    const val BOOTSTRAP_APK_PATH = "/data/local/tmp/tekit.apk"
    const val BOOTSTRAP_APK_PORT = 18080

    /** Written by eng during bootstrap; polled by the boot installer. */
    const val BOOTSTRAP_STATUS_PATH = "/data/local/tmp/tekit-bootstrap-status.json"

    /** Launcher script App activation types into the engineering mode shell. */
    const val ENG_SCRIPT_PATH = "/data/local/tmp/tekit-eng"

    const val ENG_MAIN = "app.tekit.daemon.eng.EngMain"
    const val ADB_MAIN = "app.tekit.daemon.adb.AdbMain"
}
