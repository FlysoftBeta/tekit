package app.tekit.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.tekit.R
import app.tekit.protocol.describe
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoPreferenceController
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
    val density = LocalDensity.current.density
    var runtime by remember { mutableStateOf<GeckoRuntime?>(null) }
    var runtimeError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var pageError by remember { mutableStateOf<Int?>(null) }
    val prompt = remember { mutableStateOf<PendingPrompt?>(null) }

    LaunchedEffect(context) {
        try {
            runtime = DashboardRuntime.get(context)
        } catch (failure: RuntimeException) {
            runtimeError = failure.describe()
        } catch (failure: LinkageError) {
            runtimeError = failure.describe()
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
    LaunchedEffect(activeRuntime, density) { DashboardRuntime.applyDensity(density) }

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
                    if (!success) pageError = R.string.proxy_page_failed
                }
            }
            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onCrash(session: GeckoSession) {
                    loading = false
                    pageError = R.string.proxy_page_crashed
                }

                override fun onKill(session: GeckoSession) {
                    loading = false
                    pageError = R.string.proxy_page_crashed
                }
            }
            promptDelegate = WebPromptDelegate(prompt)
            open(activeRuntime)
        }
    }
    val viewHolder = remember { GeckoViewHolder() }
    DisposableEffect(session) {
        onDispose {
            prompt.value?.dismiss()
            // A session must be detached before it is closed, and GeckoView.setSession does not
            // accept null; releaseSession detaches without closing. A release that already ran has
            // cleared the holder, so this is a no-op then.
            viewHolder.view?.releaseSession()
            session.close()
        }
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
    prompt.value?.let { WebPromptDialog(it) }

    val background = MaterialTheme.colorScheme.surface.toArgb()
    Box(modifier.fillMaxSize()) {
        AndroidView(
            factory = { viewContext ->
                GeckoView(viewContext).apply {
                    // A SurfaceView punches a hole through the window and shows black for a frame
                    // when it is detached; a TextureView composes with the rest of the UI.
                    setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                    coverUntilFirstPaint(background)
                    setSession(session)
                    viewHolder.view = this
                }
            },
            modifier = Modifier.fillMaxSize(),
            update = { view ->
                if (view.session !== session) view.setSession(session)
            },
            onRelease = { view ->
                view.releaseSession()
                if (viewHolder.view === view) viewHolder.view = null
            },
        )
        if (loading) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                shadowElevation = 2.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.proxy_loading), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        pageError?.let { message ->
            Surface(
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Text(
                    text = stringResource(message),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

/** Holds the view AndroidView created so [DashboardView] can detach it before closing the session. */
private class GeckoViewHolder {
    var view: GeckoView? = null
}

/** Reuses one GeckoRuntime for the App process; creating it twice kills the first one. */
private object DashboardRuntime {
    @Volatile
    private var runtime: GeckoRuntime? = null

    fun get(context: Context): GeckoRuntime {
        runtime?.let { return it }
        return synchronized(this) {
            runtime ?: run {
                GeckoRuntime.create(
                    context.applicationContext,
                    GeckoRuntimeSettings.Builder()
                        .javaScriptEnabled(true)
                        .aboutConfigEnabled(false)
                        .consoleOutput(false)
                        .build(),
                )
            }.also { runtime = it }
        }
    }

    /**
     * Gecko takes the page scale from the display density once and keeps it, so a smallest width
     * changed while the App runs would not reach the page. The `devPixelsPerPx` pref overrides that
     * scale and Gecko re-lays out open pages when it changes.
     */
    @androidx.annotation.OptIn(markerClass = [ExperimentalGeckoViewApi::class])
    fun applyDensity(density: Float) {
        GeckoPreferenceController.setGeckoPref(
            DEV_PIXELS_PER_PX,
            density.toString(),
            GeckoPreferenceController.PREF_BRANCH_USER,
        ).exceptionally<Void> { failure ->
            Log.e(TAG, "could not set the GeckoView page scale: ${failure.describe()}", failure)
            null
        }
    }

    private const val DEV_PIXELS_PER_PX = "layout.css.devPixelsPerPx"
    private const val TAG = "DashboardRuntime"
}
