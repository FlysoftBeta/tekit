package app.tekit

import android.content.Context
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/**
 * Removes package files a killed process left in the cache directories of both storages.
 *
 * Replacing `app.tekit` kills the process that started the install, so its own cleanup never runs.
 * Only entries older than this process are removed: an install this process starts meanwhile is
 * younger. Credential-encrypted storage is swept once it is unlocked.
 */
internal object StaleCaches {
    private const val TAG = "StaleCaches"

    /** The cache subdirectories that hold package files or install payloads. */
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
