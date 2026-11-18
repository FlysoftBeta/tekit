package app.tekit.protocol

/** Fixed rendezvous points shared by every process. */
object Endpoints {
    const val PROTOCOL_VERSION = 1

    const val APP_PACKAGE = "app.tekit"
    const val BRIDGE_AUTHORITY = "app.tekit.bridge"
    const val BRIDGE_METHOD_ATTACH = "attach"
    const val BRIDGE_EXTRA_BINDER = "binder"
    const val BRIDGE_EXTRA_UID = "uid"

    const val ADB_SOCKET_PATH = "/data/local/tmp/tekit-adb-eng.sock"
    const val CMDSRV_SOCKET_NAME = "tekit-cmdsrv"
    const val ENG_LOCK_NAME = "tekit-eng"

    const val ENG_MAIN = "app.tekit.daemon.eng.EngMain"
    const val ADB_MAIN = "app.tekit.daemon.adb.AdbMain"
    const val CMDSRV_MAIN = "app.tekit.daemon.cmdsrv.CmdSrvMain"
    const val PRIV_MAIN = "app.tekit.daemon.priv.PrivMain"
}
