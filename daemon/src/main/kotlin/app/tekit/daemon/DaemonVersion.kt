package app.tekit.daemon

/**
 * The build identity compiled into this daemon APK.
 *
 * The daemon sends this version in the bridge attach request, reports it through `system.hello`
 * and `system.status`, and compares it with the App's version in the bridge reply.
 *
 * The values come from `daemon/build.gradle.kts`; a release bumps them with the App's version.
 */
internal object DaemonVersion {
    val code: Int = BuildConfig.VERSION_CODE
    val name: String = BuildConfig.VERSION_NAME
}
