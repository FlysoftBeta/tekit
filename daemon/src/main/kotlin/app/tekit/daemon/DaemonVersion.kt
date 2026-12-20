package app.tekit.daemon

/**
 * The Android package metadata and product version compiled into the Daemon's APK.
 * The product version identifies the build during bridge attachment and in the system RPCs.
 */
internal object DaemonVersion {
    val code: Int = BuildConfig.VERSION_CODE
    val name: String = BuildConfig.VERSION_NAME
    val productVersion: String = BuildConfig.PRODUCT_VERSION
}
