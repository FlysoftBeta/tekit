package app.tekit

import android.util.Log
import app.tekit.client.DaemonCommand
import java.io.File
import java.io.IOException

private const val TAG = "ActivationScript"

/**
 * Writes [script] to [DaemonCommand.SCRIPT_PATH] for the engineering-mode page. The page runs the
 * file with `sh` as another uid, so the CLASSPATH assignment and exec line travel in these bytes.
 * Blocks on storage; throws [IOException] or [SecurityException] when the file cannot be written.
 */
internal fun writeActivationScript(script: String) {
    val directory = File(DaemonCommand.SCRIPT_DIR)
    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
        throw IOException("无法创建 ${DaemonCommand.SCRIPT_DIR}")
    }
    if (!directory.setReadable(true, false) || !directory.setExecutable(true, false)) {
        Log.w(TAG, "could not make ${DaemonCommand.SCRIPT_DIR} readable by the page")
    }
    val file = File(DaemonCommand.SCRIPT_PATH)
    file.writeText(script)
    if (!file.setReadable(true, false)) {
        Log.w(TAG, "could not make ${DaemonCommand.SCRIPT_PATH} readable by the page")
    }
}
