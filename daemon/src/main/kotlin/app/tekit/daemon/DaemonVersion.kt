package app.tekit.daemon

/**
 * The build identity compiled into this daemon APK.
 *
 * The daemon sends this version in the bridge attach request, reports it through `system.hello`
 * and `system.status`, and compares it with the App's version in the bridge reply.
 *
 * The App and Daemon compile their own constants from the shared Gradle version catalog.
 */
internal object DaemonVersion {
    val code: Int = BuildConfig.VERSION_CODE
    val name: String = BuildConfig.VERSION_NAME
}
