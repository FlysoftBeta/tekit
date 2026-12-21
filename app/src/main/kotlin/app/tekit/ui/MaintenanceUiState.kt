package app.tekit.ui

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.tekit.R
import app.tekit.primary.NEEDS_DAEMON
import app.tekit.primary.PrimaryRuntime
import app.tekit.primary.update.updateInstallUnconfirmed
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.sharing.PrimarySharingView
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A picker and its reply for one update volume. The first selection or dismissal settles it. */
internal class UpdateVolumeRequest(val number: Int, val directory: File?, updateJob: Job) {
    private val reply = CompletableDeferred<File?>(updateJob)

    fun select(file: File) {
        reply.complete(file)
    }

    fun dismiss() {
        reply.complete(null)
    }

    suspend fun awaitFile(): File? = reply.await()

    fun cancel() {
        reply.cancel()
    }
}

/** Holds transient Maintenance feedback and hands files from the picker to the update reader. */
@Stable
internal class MaintenanceUiState(
    private val runtime: PrimaryRuntime,
    private val context: Context,
    private val scope: CoroutineScope,
    settingsBusy: MutableState<Boolean>,
    private val showMessage: (String) -> Unit,
) {
    private var busy by settingsBusy
    private val actionsBusy: Boolean get() = busy || runtime.companionSetup.operation.value != null

    var removalFailure by mutableStateOf<RemovalFailure?>(null)
        private set

    /** The volume the running update waits for; null when no picker is open. */
    var volumeRequest by mutableStateOf<UpdateVolumeRequest?>(null)
        private set

    /**
     * Installs the update package [file] (a whole `*.tar.zst` or its first volume). The selected
     * file stays where it is: `SelfUpdate` reads it in place and asks for the following volumes
     * through [volumeRequest] when the stream crosses a volume boundary.
     */
    fun updatePackage(file: File) {
        if (actionsBusy) return
        if (!runtime.daemonReady) {
            showMessage(NEEDS_DAEMON)
            return
        }
        busy = true
        scope.launch {
            val updateJob = coroutineContext.job
            var volumeDirectory = file.parentFile
            try {
                withContext(Dispatchers.IO) {
                    runtime.selfUpdate.update(file) { number ->
                        val picked = awaitVolume(number, volumeDirectory, updateJob)
                        volumeDirectory = picked.parentFile
                        picked
                    }
                }
                showMessage(updateSummary(context, runtime.snapshot))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RpcException) {
                val message = if (failure.code.updateInstallUnconfirmed) {
                    R.string.msg_update_unknown_reason
                } else {
                    R.string.msg_update_failed_reason
                }
                showMessage(context.getString(message, failure.describe()))
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_update_failed_reason, failure.describe()))
            } finally {
                busy = false
            }
        }
    }

    /**
     * Blocks the unpacking thread until the user picks volume [number] (2 is `.01`), or throws
     * when the picker is dismissed. The request is shown by the Compose shell.
     */
    private suspend fun awaitVolume(number: Int, directory: File?, updateJob: Job): File {
        // The reader calls back from runBlocking. Closing Settings cancels the answer directly.
        val request = UpdateVolumeRequest(number, directory, updateJob)
        try {
            withContext(Dispatchers.Main) {
                updateJob.ensureActive()
                volumeRequest = request
            }
            return request.awaitFile() ?: throw IllegalArgumentException(
                context.getString(R.string.msg_update_volume_cancelled, number),
            )
        } finally {
            request.cancel()
            withContext(NonCancellable + Dispatchers.Main) {
                volumeRequest = null
            }
        }
    }

    /** Removes the main-user Companion; the managed profile stays. */
    fun removeCompanion() {
        if (actionsBusy) return
        if (!runtime.daemonReady) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.companionSetup.remove() }
                if (result.failures.isEmpty()) {
                    showMessage(RemovalAction.REMOVE_COMPANION.successMessage)
                } else {
                    removalFailure = RemovalFailure.CompanionRemove(result)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(RemovalAction.REMOVE_COMPANION.failureMessage(failure))
            } finally {
                busy = false
            }
        }
    }

    /** Runs the explicit Setup action and opens the handoff while its foreground request is valid. */
    fun installAndConnectCompanion(lifecycle: Lifecycle, connect: (PrimarySharingView) -> Unit) {
        if (actionsBusy || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!runtime.daemonReady) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // A pause expires the handoff request. The accepted installation still reports its result.
            var foregroundRequest = true
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) foregroundRequest = false
            }
            lifecycle.addObserver(observer)
            try {
                runCompanionSetupAndConnect(
                    retry = {
                        try {
                            withContext(Dispatchers.IO) { runtime.companionSetup.retry() }
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: Exception) {
                            context.getString(R.string.companion_setup_failed, failure.describe())
                        }
                    },
                    showSetupResult = { error ->
                        showMessage(error ?: context.getString(R.string.companion_setup_complete))
                    },
                    canConnect = {
                        foregroundRequest && runtime.snapshot.state.companionInstalled &&
                            runtime.companionSession.value == null && runtime.companionSetup.operation.value == null
                    },
                    readSharing = { withContext(Dispatchers.IO) { runtime.statusSharing.view() } },
                    connect = connect,
                )
            } finally {
                lifecycle.removeObserver(observer)
                busy = false
            }
        }
    }

    /** Deletes the current managed profile, which also removes this App. */
    fun deleteManagedProfile() {
        if (actionsBusy) return
        if (!runtime.daemonReady) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.deleteManagedProfile() }
                if (result.failures.isEmpty()) {
                    showMessage(RemovalAction.DELETE_MANAGED_PROFILE.successMessage)
                } else {
                    removalFailure = RemovalFailure.ManagedProfileDelete(result)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(RemovalAction.DELETE_MANAGED_PROFILE.failureMessage(failure))
            } finally {
                busy = false
            }
        }
    }

    fun dismissRemovalFailure() {
        removalFailure = null
    }
}

/** A successful setup can request one handoff after checking the current grant and session. */
internal suspend fun runCompanionSetupAndConnect(
    retry: suspend () -> String?,
    showSetupResult: (String?) -> Unit,
    canConnect: () -> Boolean,
    readSharing: suspend () -> PrimarySharingView,
    connect: (PrimarySharingView) -> Unit,
) {
    val error = retry()
    coroutineContext.ensureActive()
    showSetupResult(error)
    if (error != null || !canConnect()) return

    val sharing = readSharing()
    coroutineContext.ensureActive()
    if (sharing == PrimarySharingView.Inactive && canConnect()) connect(sharing)
}
