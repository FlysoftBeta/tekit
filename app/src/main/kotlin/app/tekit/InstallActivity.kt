package app.tekit

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.install.InstallViewModel
import app.tekit.ui.HydrationWaitScreen
import app.tekit.ui.InstallScreen

/**
 * Opens an APK, APKS, APKM or XAPK that another app or the App's own file picker hands over.
 *
 * Any app can start it, so it only inspects the file; the managed install starts when the user
 * confirms.
 */
class InstallActivity : ComponentActivity() {
    private val model: InstallViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        enableEdgeToEdge()
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        val runtime = (application as TekitApplication).runtime
        setContent {
            val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
            if (!snapshot.stateLoaded || snapshot.state.notHydrated) {
                HydrationWaitScreen(snapshot, onRefresh = runtime::refreshHydration)
                return@setContent
            }
            LaunchedEffect(Unit) { model.prepare(uri) }
            val state by model.state.collectAsStateWithLifecycle()
            val selected by model.selected.collectAsStateWithLifecycle()
            InstallScreen(
                state = state,
                selected = selected,
                connected = snapshot.daemonConnected,
                onToggleSplit = model::toggleSplit,
                onResetSplits = model::resetSplits,
                onReview = model::review,
                onInstall = model::install,
                onOpenTekit = {
                    startActivity(
                        Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
                onLaunch = { launch ->
                    startActivity(launch)
                    finish()
                },
                onClose = ::finish,
            )
        }
    }
}
