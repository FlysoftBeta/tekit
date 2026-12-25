package app.tekit

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tekit.dock.TileColor
import app.tekit.protocol.describe
import app.tekit.ui.HydrationWaitScreen
import app.tekit.ui.InstallScreen
import app.tekit.ui.toImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opens an APK, APKS, APKM or XAPK that another app or the App's own file picker hands over.
 *
 * Any app can start it, so it only inspects the file; the managed install starts when the user
 * confirms.
 */
class InstallActivity : ComponentActivity() {
    private val model: InstallViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        val runtime = (application as TekitApplication).runtime
        setContent {
            val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
            if (!snapshot.stateLoaded || snapshot.state.notHydrated) {
                HydrationWaitScreen(snapshot, onRefresh = runtime::refreshHydration)
                return@setContent
            }
            LaunchedEffect(Unit) { model.prepare(uri) }
            val state by model.state.collectAsStateWithLifecycle()
            val selected by model.selected.collectAsStateWithLifecycle()
            InstallScreen(
                state = state,
                selected = selected,
                connected = snapshot.daemonConnected,
                onToggleSplit = model::toggleSplit,
                onResetSplits = model::resetSplits,
                onReview = model::review,
                onInstall = model::install,
                onOpenTekit = {
                    startActivity(
                        Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
                onLaunch = { launch ->
                    startActivity(launch)
                    finish()
                },
                onClose = ::finish,
            )
        }
    }
}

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

/** Owns the prepared files, so an Activity recreation neither repeats nor interrupts the work. */
internal class InstallViewModel(application: Application) : AndroidViewModel(application) {
    private val runtime = (application as TekitApplication).runtime
    private val packageManager = application.packageManager
    private val mutableState = MutableStateFlow<InstallUiState>(InstallUiState.Preparing)
    val state: StateFlow<InstallUiState> = mutableState.asStateFlow()
    private val mutableSelected = MutableStateFlow(emptySet<String>())

    /** The names of the splits to install; a repeated install uses them again. */
    val selected: StateFlow<Set<String>> = mutableSelected.asStateFlow()
    private var started = false
    private var prepared: PreparedInstall? = null

    /** Copies and inspects [uri]; only the first call of this model does anything. */
    fun prepare(uri: Uri) {
        if (started) return
        started = true
        viewModelScope.launch {
            mutableState.value = try {
                val (files, facts) = withContext(Dispatchers.IO) {
                    val files = InstallPackages.prepare(getApplication(), uri)
                    files to factsOf(files)
                }
                prepared = files
                mutableSelected.value = files.plan.defaults
                InstallUiState.Ready(facts)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                InstallUiState.Failed(null, installFailureText(failure))
            }
        }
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
        viewModelScope.launch {
            mutableState.value = try {
                withContext(Dispatchers.IO) { runtime.installPackage(files, splits) }
                files.delete()
                prepared = null
                InstallUiState.Done(
                    facts = facts,
                    launch = packageManager.getLaunchIntentForPackage(facts.packageName),
                    restartDevice = facts.current != null &&
                        facts.packageName in runtime.state.config.alwaysRunApps,
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                InstallUiState.Failed(facts, installFailureText(failure))
            }
        }
    }

    override fun onCleared() {
        prepared?.delete()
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
