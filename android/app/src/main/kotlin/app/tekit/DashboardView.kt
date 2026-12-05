package app.tekit

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.tekit.protocol.describe
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView

/**
 * metacubexd is served by the embedded mihomo controller at `/ui`. It uses hash routing and only its
 * `/setup` route takes connection parameters, overriding the endpoint saved from an earlier start.
 */
internal fun dashboardUri(controller: String, secret: String): String {
    val host = controller.substringBeforeLast(':')
    val port = controller.substringAfterLast(':')
    val query = Uri.Builder()
        .appendQueryParameter("hostname", host)
        .appendQueryParameter("port", port)
        .appendQueryParameter("secret", secret)
        .build()
        .encodedQuery
    return "http://$controller/ui/#/setup?$query"
}

@Composable
internal fun DashboardView(controller: String, secret: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var runtime by remember { mutableStateOf<GeckoRuntime?>(null) }
    var runtimeError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var pageError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(context) {
        try {
            runtime = DashboardRuntime.get(context)
        } catch (failure: RuntimeException) {
            runtimeError = "could not start GeckoView: ${failure.describe()}"
        } catch (failure: LinkageError) {
            runtimeError = "could not load GeckoView: ${failure.describe()}"
        }
    }

    val activeRuntime = runtime
    if (activeRuntime == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (runtimeError == null) {
                CircularProgressIndicator()
            } else {
                Text(
                    text = stringResource(R.string.proxy_web_error, runtimeError.orEmpty()),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(24.dp),
                )
            }
        }
        return
    }

    val session = remember(activeRuntime) {
        GeckoSession(
            GeckoSessionSettings.Builder()
                .allowJavascript(true)
                .build(),
        ).apply {
            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) {
                    loading = true
                    pageError = null
                }

                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    loading = false
                    if (!success) pageError = "page load failed"
                }
            }
            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onCrash(session: GeckoSession) {
                    loading = false
                    pageError = "content process crashed"
                }

                override fun onKill(session: GeckoSession) {
                    loading = false
                    pageError = "content process was killed"
                }
            }
            open(activeRuntime)
        }
    }
    DisposableEffect(session) {
        onDispose { session.close() }
    }
    LaunchedEffect(session, controller, secret) {
        loading = true
        pageError = null
        // index.html keeps its URL across App updates while the files it references do not.
        session.load(
            GeckoSession.Loader()
                .uri(dashboardUri(controller, secret))
                .flags(GeckoSession.LOAD_FLAGS_BYPASS_CACHE),
        )
    }

    Box(modifier.fillMaxSize()) {
        AndroidView(
            factory = { viewContext ->
                GeckoView(viewContext).apply { setSession(session) }
            },
            modifier = Modifier.fillMaxSize(),
            update = { view ->
                if (view.session !== session) view.setSession(session)
            },
        )
        if (loading) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp)
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(stringResource(R.string.proxy_loading), style = MaterialTheme.typography.bodySmall)
            }
        }
        pageError?.let { message ->
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(16.dp)
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = stringResource(R.string.proxy_web_error, message),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** Reuses one GeckoRuntime for the App process; creating it twice kills the first one. */
private object DashboardRuntime {
    @Volatile
    private var runtime: GeckoRuntime? = null

    fun get(context: Context): GeckoRuntime {
        runtime?.let { return it }
        return synchronized(this) {
            runtime ?: GeckoRuntime.create(
                context.applicationContext,
                GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    .aboutConfigEnabled(false)
                    .consoleOutput(false)
                    .build(),
            ).also { runtime = it }
        }
    }
}
