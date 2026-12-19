package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** What a launcher tap does in the resolved [RuntimeRole]. */
internal enum class LauncherEntryAction {
    /** The managed Primary opens its settings page. */
    OPEN_SETTINGS,

    /** The main-user Companion attempts automatic activation and opens its Assistant trampoline [DockActivity]. */
    OPEN_DOCK,

    OPEN_MANAGEMENT_STATUS,
}

/** The role table of [MainActivity]. */
internal object LauncherEntryPolicy {
    fun action(role: RuntimeRole?): LauncherEntryAction = when (role) {
        RuntimeRole.PRIMARY -> LauncherEntryAction.OPEN_SETTINGS
        RuntimeRole.COMPANION -> LauncherEntryAction.OPEN_DOCK
        RuntimeRole.UNSUPPORTED, null -> LauncherEntryAction.OPEN_MANAGEMENT_STATUS
    }
}

/**
 * The launcher entry. It has no window: the managed Primary opens [SettingsActivity], the
 * main-user Companion attempts [ActivationController.autoActivate] and starts its [DockActivity]
 * Assistant trampoline, and an Unsupported user sees the installation status.
 *
 * The automatic activation attempt is subject to the same mirror, target, service, unlock,
 * attempt and suppression conditions as every other trigger. The Companion trampoline composes no
 * dock UI; it forwards the request to the managed Primary through the daemon and finishes. The
 * explicit start keeps the launcher independent of how the system resolves an implicit ASSIST
 * intent.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (LauncherEntryPolicy.action((application as? TekitApplication)?.role)) {
            LauncherEntryAction.OPEN_SETTINGS ->
                startActivity(Intent(this, SettingsActivity::class.java))
            LauncherEntryAction.OPEN_DOCK -> {
                ActivationController.autoActivate()
                startActivity(
                    Intent(this, DockActivity::class.java)
                        .setAction(Intent.ACTION_ASSIST)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            LauncherEntryAction.OPEN_MANAGEMENT_STATUS -> ManagementStatusActivity.open(this, companion = false)
        }
        finish()
    }
}
