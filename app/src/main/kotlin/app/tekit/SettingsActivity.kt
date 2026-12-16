package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.tekit.protocol.Endpoints
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme

/**
 * The Primary Activity. It only hosts the Compose shell; every product decision lives in
 * [ProductRuntime] and its owners. Every other runtime role finishes without hosting the shell, so
 * an explicit Activity start on the Companion or an Unsupported user shows no Primary UI.
 *
 * The bootstrap starts it explicitly with the installer appConfig; the launcher entry
 * [MainActivity] opens it for the Primary.
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tekit = application as TekitApplication
        if (tekit.role != RuntimeRole.PRIMARY) {
            finish()
            return
        }
        enableEdgeToEdge()
        val runtime = tekit.runtime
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
