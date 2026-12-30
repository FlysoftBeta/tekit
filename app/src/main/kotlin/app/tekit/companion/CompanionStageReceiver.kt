package app.tekit.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.util.Log
import app.tekit.AppIdentity
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import app.tekit.protocol.hasSystemAppId
import java.io.File

/**
 * Receives the notification that stage one ran in the managed profile's engineering mode, then
 * publishes stage two: Companion rewrites its activation script, copies the new command to the
 * clipboard and marks the stage ready with the stage token. Only an Android system app ID in any
 * user may send the request; that is the engineering-mode process which executes stage one.
 */
class CompanionStageReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Endpoints.COMPANION_STAGE2_ACTION) return
        if (!hasSystemAppId(Binder.getCallingUid())) return
        if (!AppIdentity.isCompanion(context)) return
        val token = intent.getStringExtra(Endpoints.EXTRA_COMPANION_STAGE2_TOKEN).orEmpty()
        if (token.isEmpty() || token.any { it.isWhitespace() }) return
        val directory = context.getExternalFilesDir(null) ?: return
        try {
            val command = CompanionActivation.writeStageTwo(context, directory)
            CompanionActivation.copyCommand(context, command)
            val ready = File(directory, CompanionCommand.READY_FILE_NAME)
            ready.writeText(token)
            ready.setReadable(true, false)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not publish the second activation stage: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "tekit-companion"
    }
}
