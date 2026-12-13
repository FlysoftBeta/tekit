package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.tekit.protocol.Endpoints
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme

/**
 * The single Activity of the App. It only hosts the Compose shell; every product decision lives in
 * [ProductRuntime], [ActivationController] and their owners.
 *
 * The bootstrap or the user starts this activity explicitly, so it has no MAIN/LAUNCHER filter.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val runtime = (application as TekitApplication).runtime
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
