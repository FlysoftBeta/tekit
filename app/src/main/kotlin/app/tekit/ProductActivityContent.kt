package app.tekit

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Hosts product UI only after the process runtime has established that Main is hydrated. */
internal fun ComponentActivity.setProductContent(runtime: ProductRuntime, content: @Composable () -> Unit) {
    val initial = runtime.snapshot
    if (initial.stateLoaded && initial.state.notHydrated) {
        finish()
        return
    }
    setContent {
        val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
        if (!snapshot.stateLoaded) return@setContent
        if (snapshot.state.notHydrated) {
            LaunchedEffect(Unit) { finish() }
            return@setContent
        }
        LifecycleResumeEffect(Unit) {
            RuntimeService.ensureStarted(this@setProductContent)
            onPauseOrDispose {}
        }
        content()
    }
}
