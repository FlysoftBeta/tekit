package app.tekit.logs

import android.content.Context
import android.os.Environment
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Where a log export lands: `Download/tekit/<yyyyMMdd-HHmmss>/`.
 *
 * The App writes into the platform's public Downloads directory, which needs
 * `WRITE_EXTERNAL_STORAGE`; the bootstrap grants it at install, and the log screen requests it before
 * exporting when it is missing. A directory that cannot be created is an error the caller reports,
 * not a silent fallback: the user has to know where the files are.
 */
class LogExportTarget(private val context: Context) {
    /** `Download/tekit`, created on demand. */
    fun root(): File {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IOException("the platform has no Downloads directory")
        val root = File(downloads, DIRECTORY)
        if (!root.isDirectory && !root.mkdirs()) {
            throw IOException("could not create ${root.path}")
        }
        return root
    }

    /** A fresh timestamped directory below [root]; a second export in the same second gets a suffix. */
    fun next(): File {
        val root = root()
        val base = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var candidate = File(root, base)
        var attempt = 1
        while (candidate.exists() && attempt < 100) {
            candidate = File(root, "$base-$attempt")
            attempt++
        }
        return candidate
    }

    companion object {
        const val DIRECTORY = "tekit"
    }
}
