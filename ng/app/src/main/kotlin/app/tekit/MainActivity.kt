package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
        val runtime = (application as TekitApplication).runtime
        setContent {
            TekitTheme {
                TekitApp(runtime)
            }
        }
    }
}
