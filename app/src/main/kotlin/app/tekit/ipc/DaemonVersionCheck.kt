package app.tekit.ipc

import app.tekit.BuildConfig

/** The build identity required for both directions of the daemon handshake. */
internal object DaemonVersionCheck {
    fun matches(daemonVersionCode: Int, appVersionCode: Int = BuildConfig.VERSION_CODE): Boolean =
        daemonVersionCode > 0 && daemonVersionCode == appVersionCode
}
