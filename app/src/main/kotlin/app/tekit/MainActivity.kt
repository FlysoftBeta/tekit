package app.tekit

import android.content.Intent
import android.os.Bundle
import app.tekit.companion.activation.ActivationController
import app.tekit.sharing.CompanionConnectionActivity
import app.tekit.ui.ManagementGatedActivity

/** The windowless launcher checks local management authority before dispatching either role. */
class MainActivity : ManagementGatedActivity() {
    override val requiredRole: RuntimeRole? get() = null

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val app = application as TekitApplication
        when (app.role) {
            RuntimeRole.PRIMARY ->
                startActivity(Intent(this, SettingsActivity::class.java))
            RuntimeRole.COMPANION -> if (app.companionRuntime?.liveConnection() == null) {
                startActivity(CompanionConnectionActivity.intent(this))
            } else {
                ActivationController.autoActivate()
                startActivity(
                    Intent(this, DockActivity::class.java)
                        .setAction(Intent.ACTION_ASSIST)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            RuntimeRole.UNSUPPORTED -> Unit // The management gate handles reinstall guidance.
        }
        finish()
    }
}
