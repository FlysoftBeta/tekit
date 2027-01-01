package app.tekit.ui

import android.content.Context
import android.text.format.Formatter
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.R
import app.tekit.TekitApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Cache clearance for explicitly selected device-test builds. */
@Composable
internal fun TestCacheClearRow(busy: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    LinkItem(
        title = stringResource(R.string.test_clear_cache),
        summary = status ?: stringResource(R.string.test_clear_cache_summary),
        icon = TekitIcons.Delete,
        enabled = !busy && !running,
        onClick = {
            running = true
            scope.launch {
                try {
                    val app = context.applicationContext as TekitApplication
                    val bytes = app.runtime.withPackageMutation { withContext(Dispatchers.IO) { clearTestCache(app) } }
                    Log.i("TekitTestCache", "Removed $bytes bytes of application cache")
                    status = context.getString(R.string.test_clear_cache_done, Formatter.formatFileSize(context, bytes))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("TekitTestCache", "Cache cleanup failed", failure)
                    status = context.getString(R.string.test_clear_cache_failed)
                } finally {
                    running = false
                }
            }
        },
    )
}

private fun clearTestCache(context: Context): Long {
    val directBoot = context.createDeviceProtectedStorageContext()
    val roots = (listOf(context.cacheDir, context.codeCacheDir, directBoot.cacheDir, directBoot.codeCacheDir) +
        context.externalCacheDirs.filterNotNull()).map { it.canonicalFile.toPath() }.distinct()
    var bytes = 0L
    for (root in roots) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) continue
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.deleteIfExists(file)) bytes += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
                if (failure != null) throw failure
                if (directory != root) Files.deleteIfExists(directory)
                return FileVisitResult.CONTINUE
            }
        })
    }
    return bytes
}
