package app.tekit.companion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import app.tekit.AppIdentity
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Shared pieces of Companion activation: the second-stage script lives in Companion's external
 * files directory, the command goes onto the clipboard (related profiles share its contents with
 * the main user), and [copiedCommand] is the command the Companion page shows.
 */
internal object CompanionActivation {
    const val CLIP_LABEL = "tekit Companion"

    val copiedCommand = MutableStateFlow<String?>(null)

    /** Writes `activate.sh` for the main-user engineering mode and returns its command. */
    fun writeStageTwo(context: Context, directory: File): String {
        val file = File(directory, CompanionCommand.ACTIVATION_SCRIPT_NAME)
        file.writeText(CompanionCommand.stageTwo(context.applicationInfo.sourceDir, AppIdentity.currentUserId()))
        file.setReadable(true, false)
        return CompanionCommand.command(file.absolutePath)
    }

    fun copyCommand(context: Context, command: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, command))
        copiedCommand.value = command
    }
}
