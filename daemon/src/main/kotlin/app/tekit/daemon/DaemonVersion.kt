package app.tekit.daemon

/**
 * The build identity compiled into this daemon APK.
 *
 * The daemon reports this value through `system.hello` and `system.status`; it never reports the
 * version of the App that attached. A daemon started from an older App APK therefore keeps
 * reporting that APK's version until `system.restart` starts it from the current one, which is the
 * signal the App uses to notice a stale daemon after an App update.
 *
 * The values come from `daemon/build.gradle.kts`; a release bumps them with the App's version.
 */
internal object DaemonVersion {
    val code: Int = BuildConfig.VERSION_CODE
    val name: String = BuildConfig.VERSION_NAME
}
