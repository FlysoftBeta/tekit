package app.tekit.sharing

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface PrimaryConnectionState {
    data object Idle : PrimaryConnectionState
    data object Preparing : PrimaryConnectionState
    class Ready(val pairing: StatusPairingLaunch) : PrimaryConnectionState
    data class Waiting(val receipt: StatusPairingReceipt) : PrimaryConnectionState
    data object Verifying : PrimaryConnectionState
    class Completed(val outcome: PrimaryConnectionOutcome) : PrimaryConnectionState
    data object Closed : PrimaryConnectionState
}

internal enum class PrimaryConnectionOutcome { Shared, LaunchFailed, Unverified, Cancelled }

/** Retains the user request across Activity recreation and owns cleanup of its pending grant. */
internal class PrimaryConnectionViewModel(
    private val prepare: () -> StatusPairingLaunch?,
    private val isSharing: () -> Boolean,
    private val finishAuthorization: (String, Boolean) -> Boolean,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ViewModel(scope) {
    private val mutableState = MutableStateFlow<PrimaryConnectionState>(PrimaryConnectionState.Idle)
    val state = mutableState.asStateFlow()
    var lastRequestCode = 0
        private set
    val receipt get() = (state.value as? PrimaryConnectionState.Waiting)?.receipt
    private var initialized = false
    private var operation: Job? = null
    private var result: CompletableDeferred<AndroidResult>? = null

    fun restore(requestCode: Int, token: String?, closeWithoutReceipt: Boolean) {
        if (initialized) return
        initialized = true
        lastRequestCode = requestCode
        if (token != null) {
            runAttempt(StatusPairingReceipt(requestCode, token), allowExistingConnection = false)
        } else if (closeWithoutReceipt) {
            close()
        }
    }

    fun begin(allowExistingConnection: Boolean) {
        if (state.value == PrimaryConnectionState.Idle) runAttempt(null, allowExistingConnection)
    }

    private fun runAttempt(restored: StatusPairingReceipt?, allowExistingConnection: Boolean) {
        val reply = CompletableDeferred<AndroidResult>()
        result = reply
        mutableState.value = restored?.let { PrimaryConnectionState.Waiting(it) } ?: PrimaryConnectionState.Preparing
        operation = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var token = restored?.token
            val outcome = try {
                val pairing = if (restored == null) withContext(Dispatchers.IO) {
                    prepare().also { token = it?.token }
                } else {
                    null
                }
                if (pairing == null && restored == null) {
                    if (allowExistingConnection && withContext(Dispatchers.IO) { isSharing() }) {
                        PrimaryConnectionOutcome.Shared
                    } else {
                        PrimaryConnectionOutcome.LaunchFailed
                    }
                } else {
                    if (pairing != null) mutableState.value = PrimaryConnectionState.Ready(pairing)
                    val androidResult = reply.await()
                    val shared = withContext(Dispatchers.IO) {
                        finishAuthorization(checkNotNull(token), androidResult == AndroidResult.Accepted)
                            .also { token = null }
                    }
                    when (androidResult) {
                        AndroidResult.Accepted -> if (shared) {
                            PrimaryConnectionOutcome.Shared
                        } else {
                            PrimaryConnectionOutcome.Unverified
                        }
                        AndroidResult.LaunchFailed -> PrimaryConnectionOutcome.LaunchFailed
                        AndroidResult.Cancelled -> PrimaryConnectionOutcome.Cancelled
                    }
                }
            } finally {
                token?.let { unfinished ->
                    withContext(NonCancellable + Dispatchers.IO) { finishAuthorization(unfinished, false) }
                }
            }
            mutableState.value = PrimaryConnectionState.Completed(outcome)
        }
    }

    fun launch(request: PrimaryConnectionState.Ready, dispatch: (Intent, Int) -> Unit) {
        if (state.value !== request) return
        lastRequestCode = lastRequestCode % 0xffff + 1
        val receipt = StatusPairingReceipt(lastRequestCode, request.pairing.token)
        mutableState.value = PrimaryConnectionState.Waiting(receipt)
        try {
            dispatch(request.pairing.intent, receipt.requestCode)
        } catch (_: RuntimeException) {
            complete(receipt.requestCode, AndroidResult.LaunchFailed)
        }
    }

    fun receiveResult(requestCode: Int, accepted: Boolean) {
        complete(requestCode, if (accepted) AndroidResult.Accepted else AndroidResult.Cancelled)
    }

    private fun complete(requestCode: Int, androidResult: AndroidResult) {
        if (receipt?.tokenFor(requestCode) == null) return
        mutableState.value = PrimaryConnectionState.Verifying
        checkNotNull(result).complete(androidResult)
    }

    fun consume(completed: PrimaryConnectionState.Completed, close: Boolean): Boolean {
        if (state.value !== completed) return false
        mutableState.value = if (close) PrimaryConnectionState.Closed else PrimaryConnectionState.Idle
        return true
    }

    fun close() {
        mutableState.value = PrimaryConnectionState.Closed
        operation?.cancel()
    }

    override fun onCleared() = close()

    private enum class AndroidResult { Accepted, LaunchFailed, Cancelled }
}
