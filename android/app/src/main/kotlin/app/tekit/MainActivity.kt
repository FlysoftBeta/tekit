package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tekit.ui.TekitTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                TekitApp()
            }
        }
    }
}

private enum class Screen { HOME, ENVIRONMENT, MIHOMO }

private val screenSaver = Saver<Screen, String>(
    save = { it.name },
    restore = { value -> Screen.entries.firstOrNull { it.name == value } },
)

@Composable
private fun TekitApp() {
    var screen by rememberSaveable(stateSaver = screenSaver) { mutableStateOf(Screen.HOME) }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        EngineerModeActivation.refreshEnabled(context)
        StartupCoordinator.start(context)
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) EngineerModeActivation.refreshEnabled(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    BackHandler(enabled = screen != Screen.HOME) { screen = Screen.HOME }
    when (screen) {
        Screen.HOME -> HomeScreen(onEnvironment = { screen = Screen.ENVIRONMENT })
        Screen.ENVIRONMENT -> EnvironmentScreen(
            onBack = { screen = Screen.HOME },
            onMihomo = { screen = Screen.MIHOMO },
        )
        Screen.MIHOMO -> MihomoScreen(onBack = { screen = Screen.ENVIRONMENT })
    }
}
