package app.tekit.daemon.core

import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * On-demand log snapshot. The daemon is a uid-1000 app_process with no writable shared directory on
 * the target, so the text is returned in the RPC response instead of being stored on device.
 */
internal object LogCollector {
    private const val LIMIT = 64 * 1024

    fun snapshot(): JSONObject = JSONObject().apply {
        put("logcat", run("/system/bin/logcat", "-d", "-b", "all", "-v", "threadtime"))
        put("dmesg", run("/system/bin/dmesg"))
    }

    private fun run(vararg command: String): String = try {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return "timeout"
        }
        process.inputStream.bufferedReader().use { reader ->
            val text = reader.readText()
            if (text.length > LIMIT) text.takeLast(LIMIT) else text
        }
    } catch (failure: Exception) {
        "unavailable: ${failure.message}"
    }
}
