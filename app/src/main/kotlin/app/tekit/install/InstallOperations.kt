package app.tekit.install

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import app.tekit.ProductRuntime
import app.tekit.dock.TileColor
import app.tekit.protocol.describe
import app.tekit.ui.toImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the install screen shows about a package; it outlives the prepared files. */
internal class InstallFacts(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap,
    /** The icon's color, which the screen's color scheme is built from. */
    val seed: Int,
    val version: PackageVersion,
    /** The installed version, or null when the package is not installed. */
    val current: PackageVersion?,
    val baseSize: Long,
    val plan: SplitPlan,
    val splitSizes: Map<String, Long>,
    val expansionSize: Long,
) {
    /** The bytes of an install with the [selected] splits. */
    fun apkSize(selected: Set<String>): Long =
        baseSize + selected.sumOf { splitSizes.getValue(it) }
}

internal data class PackageVersion(val name: String, val code: Int)

/** One opened file, from the inspection to the install result. */
internal sealed interface InstallUiState {
    /** Null until the file is inspected. */
    val facts: InstallFacts?

    data object Preparing : InstallUiState {
        override val facts: InstallFacts? = null
    }

    /** Waits for the user. */
    data class Ready(override val facts: InstallFacts) : InstallUiState

    data class Installing(override val facts: InstallFacts) : InstallUiState

    /**
     * [launch] opens the app; null when it has no launcher activity. [restartDevice] is set when an
     * always-run app was replaced: its process is persistent and keeps the replaced APK until the
     * device restarts.
     */
    data class Done(
        override val facts: InstallFacts,
        val launch: Intent?,
        val restartDevice: Boolean,
    ) : InstallUiState

    /** With [facts] the install failed and can be repeated; without them the file is unusable. */
    data class Failed(override val facts: InstallFacts?, val message: String) : InstallUiState
}

/** Retains a confirmed install for the Main process and shares it across views of the same source. */
internal class InstallOperations(
    private val context: Context,
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
) {
    private val sessions = mutableMapOf<Uri, InstallSession>()
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()

    fun attach(uri: Uri): InstallSession {
        val session = sessions.getOrPut(uri) {
            InstallSession(context, runtime, scope, ::installPrepared) { sessions.remove(uri) }
        }
        session.attach(uri)
        return session
    }

    private suspend fun installPrepared(files: PreparedInstall, selected: Set<String>) {
        runtime.requireDaemon()
        mutableMessage.value = "正在安装 ${files.base.label}…"
        try {
            val row = ManagedApps.install(runtime, files, selected)
            mutableMessage.value = "已安装 ${row.name}（${row.packageName}）"
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val detail = installFailureText(failure)
            mutableMessage.value = if (failure is InstallPackageException && failure.message != null) {
                detail
            } else {
                "安装失败：$detail"
            }
            throw failure
        }
    }

    suspend fun uninstall(packageName: String) {
        runtime.requireDaemon()
        mutableMessage.value = "正在卸载 $packageName…"
        try {
            ManagedApps.uninstall(runtime, packageName)
            mutableMessage.value = "已卸载 $packageName"
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            mutableMessage.value = "卸载失败：${failure.describe()}"
            throw failure
        }
    }
}

/** Owns inspection, the selected splits and file cleanup on the runtime's main dispatcher. */
internal class InstallSession(
    private val context: Context,
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
    private val installPrepared: suspend (PreparedInstall, Set<String>) -> Unit,
    private val forget: () -> Unit,
) {
    private val packageManager = context.packageManager
    private val mutableState = MutableStateFlow<InstallUiState>(InstallUiState.Preparing)
    val state: StateFlow<InstallUiState> = mutableState.asStateFlow()
    private val mutableSelected = MutableStateFlow(emptySet<String>())

    /** The names of the splits to install; a repeated install uses them again. */
    val selected: StateFlow<Set<String>> = mutableSelected.asStateFlow()
    private var attachedViews = 0
    private var preparation: Job? = null
    private var prepared: PreparedInstall? = null

    fun attach(uri: Uri) {
        attachedViews++
        if (preparation != null) return
        preparation = scope.launch {
            var staged: PreparedInstall? = null
            try {
                val facts = withContext(Dispatchers.IO) {
                    val files = InstallPackages.prepare(context, uri)
                    staged = files
                    factsOf(files)
                }
                prepared = checkNotNull(staged)
                staged = null
                mutableSelected.value = facts.plan.defaults
                mutableState.value = InstallUiState.Ready(facts)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                mutableState.value = InstallUiState.Failed(null, installFailureText(failure))
            } finally {
                staged?.let(::deleteFiles)
            }
        }
    }

    fun detach() {
        attachedViews--
        forgetIfUnused()
    }

    private fun forgetIfUnused() {
        if (attachedViews != 0 || mutableState.value is InstallUiState.Installing) return
        forget()
        preparation?.cancel()
        prepared?.let(::deleteFiles)
        prepared = null
    }

    private fun deleteFiles(files: PreparedInstall) {
        scope.launch(Dispatchers.IO) { files.delete() }
    }

    /** Selects or drops a split; only a package that waits for the user can change. */
    fun toggleSplit(name: String) {
        val facts = (mutableState.value as? InstallUiState.Ready)?.facts ?: return
        mutableSelected.value = facts.plan.toggle(mutableSelected.value, name)
    }

    fun resetSplits() {
        val facts = (mutableState.value as? InstallUiState.Ready)?.facts ?: return
        mutableSelected.value = facts.plan.defaults
    }

    /** Returns from a failed install to the confirmation. */
    fun review() {
        val facts = (mutableState.value as? InstallUiState.Failed)?.facts ?: return
        mutableState.value = InstallUiState.Ready(facts)
    }

    /** Starts the confirmed install, or repeats a failed one. */
    fun install() {
        val current = mutableState.value
        if (current !is InstallUiState.Ready && current !is InstallUiState.Failed) return
        val facts = current.facts ?: return
        val files = prepared ?: return
        val splits = mutableSelected.value
        mutableState.value = InstallUiState.Installing(facts)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { installPrepared(files, splits) }
                deleteFiles(files)
                prepared = null
                mutableState.value = InstallUiState.Done(
                    facts = facts,
                    launch = runCatching { packageManager.getLaunchIntentForPackage(facts.packageName) }.getOrNull(),
                    restartDevice = facts.current != null &&
                        facts.packageName in runtime.state.config.alwaysRunApps,
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                mutableState.value = InstallUiState.Failed(facts, installFailureText(failure))
            } finally {
                forgetIfUnused()
            }
        }
    }

    private fun factsOf(files: PreparedInstall): InstallFacts {
        val base = files.base
        val icon = files.loadIcon(packageManager).toImageBitmap()
        return InstallFacts(
            packageName = base.packageName,
            label = base.label,
            icon = icon,
            seed = TileColor.seed(icon),
            version = PackageVersion(base.versionName, base.versionCode),
            current = installedVersion(base.packageName),
            baseSize = base.size,
            plan = files.plan,
            splitSizes = files.splitSizes,
            expansionSize = files.expansionSize,
        )
    }

    private fun installedVersion(packageName: String): PackageVersion? =
        try {
            val info = packageManager.getPackageInfo(packageName, 0)
            val code = info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            PackageVersion(info.versionName ?: code.toString(), code)
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        }
}

/** An [InstallPackageException] is written for the user; other failures need their type. */
private fun installFailureText(failure: Exception): String =
    (failure as? InstallPackageException)?.message ?: failure.describe()
