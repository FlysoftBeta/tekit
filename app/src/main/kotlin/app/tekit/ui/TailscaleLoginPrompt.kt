package app.tekit.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.R
import app.tekit.SettingsActivity
import app.tekit.vpn.TailscaleLogin
import app.tekit.vpn.VpnController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal object TailscaleLoginNotifications {
    private const val CHANNEL = "tailscale-login"
    private const val NOTIFICATION_ID = 9098
    private val visibleSettings = MutableStateFlow(0)

    fun start(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        CoroutineScope(Dispatchers.Main.immediate).launch {
            combine(VpnController.tailscaleLogins, visibleSettings) { requests, visible ->
                requests.firstOrNull()?.takeIf { visible == 0 }
            }.collect { request ->
                if (request == null) {
                    manager.cancel(NOTIFICATION_ID)
                } else if (manager.areNotificationsEnabled()) {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL,
                            context.getString(R.string.tailscale_login_title),
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                    )
                    val settings = Intent(context, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    val openSettings = PendingIntent.getActivity(
                        context, NOTIFICATION_ID, settings, PendingIntent.FLAG_IMMUTABLE,
                    )
                    val notification = Notification.Builder(context, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                        .setContentTitle(context.getString(R.string.tailscale_login_title))
                        .setContentText(request.name)
                        .setContentIntent(openSettings)
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setLocalOnly(true)
                        .setOnlyAlertOnce(true)
                        .setAutoCancel(true)
                        .build()
                    manager.notify(NOTIFICATION_ID, notification)
                }
            }
        }
    }

    fun settingsShown() = visibleSettings.update { it + 1 }

    fun settingsHidden() = visibleSettings.update { it - 1 }
}

@Composable
internal fun TailscaleLoginPrompt() {
    val requests by VpnController.tailscaleLogins.collectAsStateWithLifecycle()
    val dismissed = remember { mutableStateListOf<TailscaleLogin>() }
    LifecycleStartEffect(Unit) {
        dismissed.clear()
        TailscaleLoginNotifications.settingsShown()
        onStopOrDispose { TailscaleLoginNotifications.settingsHidden() }
    }
    LaunchedEffect(requests) { dismissed.retainAll(requests) }
    val request = requests.firstOrNull { it !in dismissed } ?: return
    val context = LocalContext.current
    val title = stringResource(R.string.tailscale_login_title)
    val dismiss: () -> Unit = { dismissed.add(request) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            SelectionContainer {
                Text("${request.name}\n${request.url}")
            }
        },
        confirmButton = {
            TextButton(onClick = {
                try {
                    val browser = Intent(Intent.ACTION_VIEW, Uri.parse(request.url))
                        .addCategory(Intent.CATEGORY_BROWSABLE)
                    context.startActivity(browser)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, R.string.tailscale_login_no_browser, Toast.LENGTH_SHORT).show()
                }
            }) { Text(stringResource(R.string.tailscale_login_open)) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    val clip = ClipData.newPlainText(title, request.url)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                }) { Text(stringResource(R.string.tailscale_login_copy)) }
                TextButton(onClick = dismiss) { Text(stringResource(R.string.tailscale_login_later)) }
            }
        },
    )
}
