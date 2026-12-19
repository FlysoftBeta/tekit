package app.tekit

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.tekit.primary.ProductRuntime
import app.tekit.protocol.Endpoints
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme

/**
 * The Primary Activity. It only hosts the Compose shell; every product decision lives in
 * [ProductRuntime] and its owners. The management gate checks access before the shell is created.
 *
 * The bootstrap starts it explicitly with the installer appConfig; the launcher entry
 * [MainActivity] opens it for the Primary.
 */
class SettingsActivity : ManagementGatedActivity() {
    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val runtime = tekit.primaryRuntime
        // The installer hands the opaque appConfig over as an intent extra. Applying it here, before
        // the content is composed, lets the first frame use the new config; a missing extra or an
        // already applied one is a no-op.
        val installerConfig = intent?.getStringExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG)
        if (!installerConfig.isNullOrEmpty()) {
            runtime.applyInstallerConfig(installerConfig)
        }
        setContent {
            TekitTheme {
                TekitApp(runtime)
            }
        }
    }
}
