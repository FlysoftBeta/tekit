package app.tekit.primary

import android.content.Context
import android.util.Log
import app.tekit.UnlockState
import java.io.File
import kotlin.concurrent.thread

/**
 * Compatibility cleanup for the cache directories of both storages.
 *
 * Builds that staged packages in these directories left them behind when replacing `app.tekit`
 * killed the installing process. This build streams every package and writes none of them, so the
 * sweep only removes such leftovers. Only entries older than this process are removed, and
 * credential-encrypted storage is swept once it is unlocked.
 */
internal object StaleCaches {
    private const val TAG = "StaleCaches"

    /** The cache subdirectories that staged package files or install payloads. */
    internal val DIRECTORIES = listOf("install", "self-update", "mdm-download", "applist")

    fun start(application: Context, deviceProtected: Context) {
        val processStart = System.currentTimeMillis()
        thread(name = "stale-caches", isDaemon = true) { sweep(deviceProtected.cacheDir, processStart) }
        UnlockState.runWhenUnlocked(application) { unlocked ->
            thread(name = "stale-caches-ce", isDaemon = true) { sweep(unlocked.cacheDir, processStart) }
        }
    }

    /** Deletes every entry of [DIRECTORIES] under [cacheRoot] last modified before [before]. */
    internal fun sweep(cacheRoot: File, before: Long) {
        DIRECTORIES.forEach { name ->
            File(cacheRoot, name).listFiles()
                ?.filter { it.lastModified() < before }
                ?.forEach { entry ->
                    if (!entry.deleteRecursively()) Log.w(TAG, "could not delete $entry")
                }
        }
    }
}
