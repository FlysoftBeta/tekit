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
import app.tekit.primary.apps.OutsideFileInstallResult
import app.tekit.primary.apps.OutsideInstallObservation
import app.tekit.primary.apps.PackageVersion
import app.tekit.primary.apps.PreparedInstall
import app.tekit.primary.apps.ProfileApps
import app.tekit.primary.apps.ProfileInstallException
import app.tekit.primary.apps.ProfileInstallUnconfirmedException
import app.tekit.primary.apps.SplitPlan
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

/** What the install screen shows about a package, including after the source file closes. */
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

    data class PreparationFailed(val message: String) : InstallUiState {
        override val facts: InstallFacts? = null
    }

    sealed interface PackageAvailable : InstallUiState {
        override val facts: InstallFacts
    }

    sealed interface Working : InstallUiState {
        override val facts: InstallFacts
    }

    data class Ready(override val facts: InstallFacts) : PackageAvailable

    data class Installing(override val facts: InstallFacts) : Working

    data class Registering(override val facts: InstallFacts) : Working

    data class Registered(override val facts: InstallFacts) : PackageAvailable

    data class ConfirmRegistration(override val facts: InstallFacts) : PackageAvailable

    data class RegistrationFailed(override val facts: InstallFacts, val message: String) : PackageAvailable

    data class Done(
        override val facts: InstallFacts,
        val launch: Intent?,
        val restartDevice: Boolean,
        val warning: String?,
    ) : InstallUiState

    data class InstallFailed(
        override val facts: InstallFacts,
        val message: String,
        val cancelled: Boolean = false,
    ) : PackageAvailable

    data class ProfileInstallUnconfirmed(override val facts: InstallFacts) : InstallUiState

    data class OutsideInstallPending(override val facts: InstallFacts, val message: String) : InstallUiState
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
                InstallUiState.PreparationFailed(installFailureText(failure))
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

    /** Returns to the package details while the file is available. */
    fun review() {
        val current = mutableState.value as? InstallUiState.PackageAvailable ?: return
        mutableState.value = InstallUiState.Ready(current.facts)
    }

    fun installInProfile() {
        check(!outside)
        val facts = installableFacts() ?: return
        val splits = mutableSelected.value
        val context = getApplication<Application>()
        runWithPrepared(InstallUiState.Installing(facts)) { files ->
            try {
                val warning = ProfileApps.install(context, files, splits) { intent ->
                    val confirmation = InstallConfirmation(intent)
                    pendingConfirmation.send(confirmation)
                    confirmation.launched.await()
                }
                InstallUiState.Done(
                    facts = facts,
                    launch = try {
                        packageManager.getLaunchIntentForPackage(facts.packageName)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: RuntimeException) {
                        // The package and version were verified. Only the optional Open action is unavailable.
                        null
                    },
                    restartDevice = false,
                    warning = warning,
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: ProfileInstallUnconfirmedException) {
                InstallUiState.ProfileInstallUnconfirmed(facts)
            } catch (failure: ProfileInstallException) {
                InstallUiState.InstallFailed(
                    facts = facts,
                    message = listOfNotNull(context.getString(failure.messageId), failure.detail)
                        .joinToString("\n"),
                    cancelled = failure.messageId == R.string.install_cancelled,
                )
            } catch (failure: Exception) {
                InstallUiState.InstallFailed(facts, installFailureText(failure))
            }
        }
    }

    fun installOutside() {
        check(outside)
        val facts = installableFacts() ?: return
        val splits = mutableSelected.value
        runWithPrepared(InstallUiState.Installing(facts)) { files ->
            try {
                when (val result = runtime.mainUserApps.installOutside(files, splits, facts.current)) {
                    is OutsideFileInstallResult.Installed -> InstallUiState.Done(
                        facts = facts,
                        launch = null,
                        restartDevice = result.restartDevice,
                        warning = result.recordWarning,
                    )
                    is OutsideFileInstallResult.Pending -> InstallUiState.OutsideInstallPending(
                        facts,
                        result.failure.describe(),
                    )
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                InstallUiState.InstallFailed(facts, installFailureText(failure))
            }
        }
    }

    fun registerOutside() {
        check(outside)
        val facts = when (val current = mutableState.value) {
            is InstallUiState.Ready -> current.facts
            is InstallUiState.RegistrationFailed -> current.facts
            else -> return
        }
        runOutsideRegistration(facts, acceptUnknownVersion = false)
    }

    fun confirmOutsideRegistration() {
        val current = mutableState.value as? InstallUiState.ConfirmRegistration ?: return
        runOutsideRegistration(current.facts, acceptUnknownVersion = true)
    }

    private fun runOutsideRegistration(facts: InstallFacts, acceptUnknownVersion: Boolean) {
        runWithPrepared(InstallUiState.Registering(facts)) { files ->
            try {
                runtime.catalogue.registerOutside(files, acceptUnknownVersion)
                InstallUiState.Registered(facts)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: ConfirmUnknownOutsideVersion) {
                InstallUiState.ConfirmRegistration(facts)
            } catch (failure: Exception) {
                InstallUiState.RegistrationFailed(facts, installFailureText(failure))
            }
        }
    }

    private fun installableFacts(): InstallFacts? = when (val current = mutableState.value) {
        is InstallUiState.Ready -> current.facts
        is InstallUiState.InstallFailed -> current.facts
        else -> null
    }

    /** The operation owns the file until its I/O has stopped. */
    private fun runWithPrepared(working: InstallUiState.Working, operate: suspend (PreparedInstall) -> InstallUiState) {
        mutableState.value = working
        viewModelScope.launch {
            val files = checkNotNull(prepared)
            prepared = null
            var retained = false
            val next = try {
                withContext(Dispatchers.IO) { operate(files) }.also { result ->
                    if (result is InstallUiState.PackageAvailable) {
                        prepared = files
                        retained = true
                    }
                }
            } finally {
                if (!retained) files.close()
            }
            mutableState.value = next
        }
    }

    override fun onCleared() {
        prepared?.close()
        prepared = null
    }

    private suspend fun factsOf(files: PreparedInstall): InstallFacts {
        val base = files.base
        val icon = files.loadIcon(packageManager).toImageBitmap()
        val observed = if (outside) runtime.mainUserApps.observeOutsideInstall(base.packageName) else null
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
