package app.tekit

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Main's foreground anchor while hydration runs. It shows a gray overlay with alpha 10 and
 * finishes as soon as [ProductRuntime] clears the hydration block, so the process stays in the
 * foreground only for the duration of the recovery.
 */
class HydrationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
        val runtime = (application as TekitApplication).runtime
        if (isHydrationComplete(runtime)) {
            finish()
            return
        }
        lifecycleScope.launch {
            runtime.snapshotFlow.first { isHydrationComplete(it) }
            RuntimeService.ensureStarted(this@HydrationActivity)
            finish()
        }
    }

    private fun isHydrationComplete(runtime: ProductRuntime): Boolean {
        val snapshot = runtime.snapshot
        return snapshot.stateLoaded && !snapshot.state.notHydrated
    }

    private fun isHydrationComplete(snapshot: ProductRuntime.Snapshot): Boolean =
        snapshot.stateLoaded && !snapshot.state.notHydrated
}
