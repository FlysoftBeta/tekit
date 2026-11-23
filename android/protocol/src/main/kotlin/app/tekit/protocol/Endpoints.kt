package app.tekit.protocol

/** Fixed rendezvous points shared by every process. */
object Endpoints {
    const val PROTOCOL_VERSION = 1

    const val APP_PACKAGE = "app.tekit"
    const val BRIDGE_AUTHORITY = "app.tekit.bridge"
    const val BRIDGE_METHOD_ATTACH = "attach"
    const val BRIDGE_EXTRA_BINDER = "binder"

    const val ADB_SOCKET_PATH = "/data/local/tmp/tekit/adb-eng.sock"
    const val CMDSRV_SOCKET_NAME = "tekit-cmdsrv"
    const val ENG_LOCK_NAME = "tekit-eng"

    /** All deployed files live below this directory. */
    const val TEKIT_DIR = "/data/local/tmp/tekit"

    /** Pushed by the boot installer; read by eng at startup. */
    const val BOOTSTRAP_CONFIG_PATH = "$TEKIT_DIR/bootstrap.json"

    /** Pushed by the boot installer; served by eng's local APK listener during bootstrap. */
    const val BOOTSTRAP_APK_PATH = "$TEKIT_DIR/tekit.apk"
    const val BOOTSTRAP_APK_PORT = 18080

    /** Written by eng during bootstrap; polled by the boot installer. */
    const val BOOTSTRAP_STATUS_PATH = "$TEKIT_DIR/state.json"

    /** Launcher script App activation types into the engineering mode shell. */
    const val ENG_SCRIPT_PATH = "$TEKIT_DIR/activate.sh"

    const val BOOTSTRAP_SCRIPT_PATH = "$TEKIT_DIR/bootstrap.sh"
    const val UI_AUTOMATOR_JAR_PATH = "$TEKIT_DIR/ui.jar"
    const val UI_DUMP_PATH = "$TEKIT_DIR/ui.xml"
    const val CMDSRV_PATH = "$TEKIT_DIR/cmdsrv"

    const val ENG_MAIN = "app.tekit.daemon.eng.EngMain"
    const val ADB_MAIN = "app.tekit.daemon.adb.AdbMain"
}
