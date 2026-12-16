package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The launcher entry. It has no window: the Console opens [DockActivity], the managed Primary opens
 * [SettingsActivity], and Companion or Unsupported finishes without opening the dock.
 *
 * Phase 3B has no Companion page yet; its minimal page and session are separate from this gate.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when ((application as TekitApplication).role) {
            RuntimeRole.CONSOLE ->
                startActivity(
                    Intent(this, DockActivity::class.java)
                        .setAction(Intent.ACTION_ASSIST)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            RuntimeRole.PRIMARY -> startActivity(Intent(this, SettingsActivity::class.java))
            RuntimeRole.COMPANION, RuntimeRole.UNSUPPORTED -> Unit
        }
        finish()
    }
}
