package app.tekit.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.R
import app.tekit.TekitApplication
import app.tekit.dock.TileColor
import app.tekit.primary.apps.ConfirmUnknownOutsideVersion
import app.tekit.primary.apps.InstallPackageException
import app.tekit.primary.apps.InstallPackages
import app.tekit.primary.apps.OutsideInstallObservation
import app.tekit.primary.apps.OutsideInstallRecordException
import app.tekit.primary.apps.PackageVersion
import app.tekit.primary.apps.PreparedInstall
import app.tekit.primary.apps.ProfileApps
import app.tekit.primary.apps.ProfileInstallException
import app.tekit.primary.apps.SplitPlan
import app.tekit.primary.apps.observeOutsideInstall
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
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
                            try {
                                runtime.installOutsidePackage(files, splits)
                                null
                            } catch (failure: OutsideInstallRecordException) {
                                failure.message
                            }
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
