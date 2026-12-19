package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.tekit.companion.activation.ActivationController

/**
 * The launcher entry. It has no window: the managed Primary opens [SettingsActivity], the
 * main-user Companion attempts [ActivationController.autoActivate] and starts its gated
 * [DockActivity] Assistant entry, and an Unsupported user sees the installation status.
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
        val app = application as TekitApplication
        when (app.role) {
            RuntimeRole.PRIMARY ->
                startActivity(Intent(this, SettingsActivity::class.java))
            RuntimeRole.COMPANION -> {
                ActivationController.autoActivate()
                startActivity(
                    Intent(this, DockActivity::class.java)
                        .setAction(Intent.ACTION_ASSIST)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            RuntimeRole.UNSUPPORTED -> ManagementStatusActivity.open(this, companion = false)
        }
        finish()
    }
}
