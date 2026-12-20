package app.tekit

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/** A private callback for each active PackageInstaller session. */
class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        callbacks[intent.data]?.trySend(intent)
    }

    companion object {
        private val callbacks = ConcurrentHashMap<Uri, Channel<Intent>>()

        internal suspend fun awaitResult(
            context: Context,
            operation: suspend (IntentSender, ReceiveChannel<Intent>) -> Unit,
        ) {
            val key = Uri.fromParts("tekit-install", UUID.randomUUID().toString(), null)
            val status = Intent(context, InstallStatusReceiver::class.java).setData(key)
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pending = PendingIntent.getBroadcast(context, 0, status, mutable)
            val results = Channel<Intent>(Channel.UNLIMITED)
            callbacks[key] = results
            try {
                operation(pending.intentSender, results)
            } finally {
                callbacks.remove(key)
                results.cancel()
                try {
                    pending.cancel()
                } catch (failure: RuntimeException) {
                    Log.w("InstallStatusReceiver", "could not cancel the install status callback", failure)
                }
            }
        }
    }
}
