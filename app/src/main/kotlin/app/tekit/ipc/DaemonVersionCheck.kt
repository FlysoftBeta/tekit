package app.tekit.ipc

import app.tekit.BuildConfig

/** The product identity required from the daemon at attach and over RPC. */
internal object DaemonVersionCheck {
    fun matches(daemonVersion: String?): Boolean =
        !daemonVersion.isNullOrBlank() && daemonVersion == BuildConfig.PRODUCT_VERSION
}
