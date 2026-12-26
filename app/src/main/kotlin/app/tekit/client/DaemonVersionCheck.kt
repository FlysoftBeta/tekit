package app.tekit.client

import app.tekit.BuildConfig

/** How the build a daemon is running relates to the build of this App. */
internal enum class DaemonVersionRelation {
    MATCH,
    DAEMON_OLDER,
    DAEMON_NEWER,
}

/**
 * The version decision of the daemon handshake.
 *
 * The daemon reports the version compiled into the APK it was started from, so after an App update
 * it still reports the previous App version until `system.restart` starts it from the new APK. Only
 * an older daemon may be restarted; a newer daemon means the App was rolled back and must not drive
 * device state that its build does not understand.
 */
internal object DaemonVersionCheck {
    /** The App build this process runs; the daemon's `system.hello` is compared with it. */
    val appCode: Int = BuildConfig.VERSION_CODE

    fun relation(daemonVersionCode: Int): DaemonVersionRelation =
        relation(daemonVersionCode, appCode)

    /** The comparison itself, with both sides explicit so it stays a pure decision. */
    fun relation(daemonVersionCode: Int, appVersionCode: Int): DaemonVersionRelation =
        when {
            daemonVersionCode < appVersionCode -> DaemonVersionRelation.DAEMON_OLDER
            daemonVersionCode > appVersionCode -> DaemonVersionRelation.DAEMON_NEWER
            else -> DaemonVersionRelation.MATCH
        }
}
