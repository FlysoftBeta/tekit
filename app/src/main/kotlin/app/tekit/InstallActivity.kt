package app.tekit

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tekit.dock.TileColor
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.ui.InstallScreen
import app.tekit.ui.toImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Opens a package for installation in the current profile. */
open class InstallActivity : ManagementGatedActivity() {
    private val model: InstallViewModel by viewModels()
    internal open val outside: Boolean get() = false

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        model.prepare(uri, outside)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.confirmations.collect { confirmation ->
                    if (!checkManagementAccess()) {
                        confirmation.launched.completeExceptionally(
                            SecurityException(getString(R.string.management_reinstall_primary)),
                        )
                        return@collect
                    }
                    try {
                        startActivity(confirmation.intent)
                        confirmation.launched.complete(Unit)
                    } catch (failure: ActivityNotFoundException) {
                        confirmation.launched.completeExceptionally(failure)
                    } catch (failure: SecurityException) {
                        confirmation.launched.completeExceptionally(failure)
                    }
                }
            }
        }
        val runtime = tekit.primaryRuntime
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val selected by model.selected.collectAsStateWithLifecycle()
            val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
            InstallScreen(
                state = state,
                selected = selected,
                connected = !outside || snapshot.daemonConnected,
                outside = outside,
                onToggleSplit = model::toggleSplit,
                onResetSplits = model::resetSplits,
                onReview = model::review,
                onInstall = model::install,
                onRegister = model::register,
                onConfirmRegistration = model::confirmRegistration,
                onInstallSettings = {
                    try {
                        val source = Uri.fromParts("package", packageName, null)
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, source))
                    } catch (_: ActivityNotFoundException) {
                        showInstallSettingsUnavailable()
                    } catch (_: SecurityException) {
                        showInstallSettingsUnavailable()
                    }
                },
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

    private fun showInstallSettingsUnavailable() {
        Toast.makeText(this, R.string.install_settings_unavailable, Toast.LENGTH_SHORT).show()
    }
}

/** Opens packages selected by the outside apps page. */
class OutsideInstallActivity : InstallActivity() {
    override val outside: Boolean get() = true
}

/** What the install screen shows about a package; it outlives the prepared files. */
internal class InstallFacts(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap,
    /** The icon's color, which the screen's color scheme is built from. */
    val seed: Int,
    val version: PackageVersion,
    /** The installed version when observed. */
    val current: PackageVersion?,
    val outsideVersionUnknown: Boolean,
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

    data class Installing(override val facts: InstallFacts, val registering: Boolean) : InstallUiState

    data class Registered(override val facts: InstallFacts) : InstallUiState

    data class ConfirmRegistration(override val facts: InstallFacts) : InstallUiState

    data class Done(
        override val facts: InstallFacts,
        val launch: Intent?,
        val restartDevice: Boolean,
        val warning: String?,
    ) : InstallUiState

    data class Failed(
        override val facts: InstallFacts?,
        val message: String,
        val registering: Boolean = false,
        val cancelled: Boolean = false,
        val settingsAvailable: Boolean = false,
        val installPending: Boolean = false,
    ) : InstallUiState
}

internal class InstallConfirmation(val intent: Intent) {
    val launched = CompletableDeferred<Unit>()
}

/** Owns the prepared files, so an Activity recreation neither repeats nor interrupts the work. */
internal class InstallViewModel(application: Application) : AndroidViewModel(application) {
    private val runtime = (application as TekitApplication).primaryRuntime
    private val packageManager = application.packageManager
    private val mutableState = MutableStateFlow<InstallUiState>(InstallUiState.Preparing)
    val state: StateFlow<InstallUiState> = mutableState.asStateFlow()
    private val mutableSelected = MutableStateFlow(emptySet<String>())

    /** The names of the splits to install; a repeated install uses them again. */
    val selected: StateFlow<Set<String>> = mutableSelected.asStateFlow()
    private val pendingConfirmation = Channel<InstallConfirmation>(Channel.BUFFERED)
    val confirmations = pendingConfirmation.receiveAsFlow()
    private var started = false
    private var outside = false
    private var prepared: PreparedInstall? = null

    /** Opens and inspects [uri] in place; only the first call of this model does anything. */
    fun prepare(uri: Uri, outside: Boolean) {
        if (started) return
        started = true
        this.outside = outside
        viewModelScope.launch {
            var opened: PreparedInstall? = null
            mutableState.value = try {
                val (files, facts) = withContext(Dispatchers.IO) {
                    val files = InstallPackages.prepare(getApplication(), uri, useInstalledSplits = !outside)
                    opened = files
                    if (outside) files.requireOutsideCompatible()
                    files to factsOf(files)
                }
                prepared = files
                opened = null
                mutableSelected.value = files.plan.defaults
                InstallUiState.Ready(facts)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                InstallUiState.Failed(null, installFailureText(failure))
            } finally {
                opened?.close()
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
        val current = mutableState.value
        if (
            current is InstallUiState.Failed || current is InstallUiState.Registered ||
            current is InstallUiState.ConfirmRegistration
        ) {
            current.facts?.let { mutableState.value = InstallUiState.Ready(it) }
        }
    }

    fun install() = perform(registering = false)

    fun register() {
        check(outside)
        perform(registering = true)
    }

    fun confirmRegistration() {
        if (mutableState.value !is InstallUiState.ConfirmRegistration) return
        perform(registering = true, acceptUnknownVersion = true)
    }

    private fun perform(registering: Boolean, acceptUnknownVersion: Boolean = false) {
        val current = mutableState.value
        if (current !is InstallUiState.Ready && current !is InstallUiState.Failed && !acceptUnknownVersion) return
        val facts = current.facts ?: return
        val files = prepared ?: return
        val splits = mutableSelected.value
        val context = getApplication<Application>()
        mutableState.value = InstallUiState.Installing(facts, registering)
        viewModelScope.launch {
            mutableState.value = try {
                if (registering) {
                    withContext(Dispatchers.IO) { runtime.registerOutsidePackage(files, acceptUnknownVersion) }
                    InstallUiState.Registered(facts)
                } else {
                    val warning = withContext(Dispatchers.IO) {
                        if (outside) {
                            runtime.installOutsidePackage(files, splits)
                            null
                        } else {
                            ProfileApps.install(context, files, splits) { intent ->
                                val confirmation = InstallConfirmation(intent)
                                pendingConfirmation.send(confirmation)
                                confirmation.launched.await()
                            }
                        }
                    }
                    files.close()
                    prepared = null
                    InstallUiState.Done(
                        facts = facts,
                        launch = if (outside) null else packageManager.getLaunchIntentForPackage(facts.packageName),
                        restartDevice = outside && facts.current != null &&
                            facts.packageName in runtime.state.config.alwaysRunApps,
                        warning = warning,
                    )
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: ConfirmUnknownOutsideVersion) {
                InstallUiState.ConfirmRegistration(facts)
            } catch (failure: ProfileInstallException) {
                InstallUiState.Failed(
                    facts = facts,
                    message = listOfNotNull(context.getString(failure.messageId), failure.detail)
                        .joinToString("\n"),
                    cancelled = failure.messageId == R.string.install_cancelled,
                    settingsAvailable = failure.messageId == R.string.install_blocked &&
                        !packageManager.canRequestPackageInstalls(),
                )
            } catch (failure: Exception) {
                InstallUiState.Failed(
                    facts,
                    installFailureText(failure),
                    registering = registering,
                    installPending = outside && !registering && failure is RpcException && failure.code.mayHaveExecuted,
                )
            }
        }
    }

    override fun onCleared() {
        prepared?.close()
    }

    private suspend fun factsOf(files: PreparedInstall): InstallFacts {
        val base = files.base
        val icon = files.loadIcon(packageManager).toImageBitmap()
        val observed = if (outside) {
            try {
                runtime.daemonClient.call(Methods.MdmApps, Unit).observeOutsideInstall(base.packageName)
            } catch (_: RpcException) {
                OutsideInstallObservation.Unknown
            }
        } else {
            null
        }
        return InstallFacts(
            packageName = base.packageName,
            label = base.label,
            icon = icon,
            seed = TileColor.seed(icon),
            version = PackageVersion(base.versionName, base.versionCode),
            current = if (outside) (observed as? OutsideInstallObservation.Installed)?.version
            else installedProfileVersion(base.packageName),
            outsideVersionUnknown = observed == OutsideInstallObservation.Unknown,
            baseSize = base.size,
            plan = files.plan,
            splitSizes = files.splitSizes,
            expansionSize = files.expansionSize,
        )
    }

    private fun installedProfileVersion(packageName: String): PackageVersion? {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            val code = info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            PackageVersion(info.versionName ?: code.toString(), code)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

}

/** An [InstallPackageException] is written for the user; other failures need their type. */
private fun installFailureText(failure: Exception): String =
    (failure as? InstallPackageException)?.message ?: failure.describe()
