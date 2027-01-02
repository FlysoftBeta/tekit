package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import app.tekit.protocol.Endpoints
import app.tekit.ui.TailscaleLoginPrompt
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme

/**
 * The console Activity. It only hosts the Compose shell; every product decision lives in
 * [ProductRuntime], [ActivationController] and their owners.
 *
 * The bootstrap starts it explicitly with the installer appConfig; the dock opens it as tekit's own
 * app entry.
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        enableEdgeToEdge()
        val runtime = (application as TekitApplication).runtime
        // The installer hands the opaque appConfig over as an intent extra. Applying it here, before
        // the content is composed, lets the first frame use the new config; a missing extra or an
        // already applied one is a no-op.
        val installerConfig = intent?.getStringExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG)
        if (!installerConfig.isNullOrEmpty()) {
            runtime.applyInstallerConfig(installerConfig)
        }
        setProductContent(runtime) {
            TekitTheme {
                TekitApp(runtime)
                TailscaleLoginPrompt()
            }
        }
    }
}
