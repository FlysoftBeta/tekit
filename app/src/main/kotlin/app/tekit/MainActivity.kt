package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** What a launcher tap does in the resolved [RuntimeRole]. */
internal enum class LauncherEntryAction {
    /** The managed Primary opens its settings page. */
    OPEN_SETTINGS,

    /** The main-user Companion opens its Assistant trampoline [DockActivity]. */
    OPEN_DOCK,

    /** No page is opened. */
    FINISH,
}

/** The role table of [MainActivity]. */
internal object LauncherEntryPolicy {
    fun action(role: RuntimeRole?): LauncherEntryAction = when (role) {
        RuntimeRole.PRIMARY -> LauncherEntryAction.OPEN_SETTINGS
        RuntimeRole.COMPANION -> LauncherEntryAction.OPEN_DOCK
        RuntimeRole.UNSUPPORTED, null -> LauncherEntryAction.FINISH
    }
}

/**
 * The launcher entry. It has no window: the managed Primary opens [SettingsActivity], the
 * main-user Companion starts its [DockActivity] Assistant trampoline, and Unsupported finishes
 * without opening a page.
 *
 * The Companion trampoline composes no dock UI; it forwards the request to the managed Primary
 * through the daemon and finishes. The explicit start keeps the launcher independent of how the
 * system resolves an implicit ASSIST intent.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (LauncherEntryPolicy.action((application as? TekitApplication)?.role)) {
            LauncherEntryAction.OPEN_SETTINGS ->
                startActivity(Intent(this, SettingsActivity::class.java))
            LauncherEntryAction.OPEN_DOCK ->
                startActivity(
                    Intent(this, DockActivity::class.java)
                        .setAction(Intent.ACTION_ASSIST)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            LauncherEntryAction.FINISH -> Unit
        }
        finish()
    }
}
