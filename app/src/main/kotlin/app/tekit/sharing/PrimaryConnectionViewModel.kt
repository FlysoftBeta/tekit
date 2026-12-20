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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface PrimaryConnectionState {
    data object Idle : PrimaryConnectionState
    data object Preparing : PrimaryConnectionState
    class Ready(val pairing: StatusPairingLaunch) : PrimaryConnectionState
    data class Waiting(val receipt: StatusPairingReceipt, val deadlineMs: Long) : PrimaryConnectionState
    data object Verifying : PrimaryConnectionState
    class Completed(val outcome: PrimaryConnectionOutcome) : PrimaryConnectionState
    data object Closed : PrimaryConnectionState
}

internal enum class PrimaryConnectionOutcome { Shared, LaunchFailed, Unverified, Cancelled, Expired }

/** Retains the user request across Activity recreation and owns cleanup of its pending grant. */
internal class PrimaryConnectionViewModel(
    private val prepare: () -> StatusPairingLaunch?,
    private val isSharing: () -> Boolean,
    private val finishAuthorization: (String, Boolean) -> Boolean,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val nowMs: () -> Long = System::currentTimeMillis,
) : ViewModel(scope) {
    private val mutableState = MutableStateFlow<PrimaryConnectionState>(PrimaryConnectionState.Idle)
    val state = mutableState.asStateFlow()
    var lastRequestCode = 0
        private set
    val receipt get() = (state.value as? PrimaryConnectionState.Waiting)?.receipt
    private var initialized = false
    private var operation: Job? = null
    private var result: CompletableDeferred<AttemptResult>? = null

    fun restore(requestCode: Int, token: String?, closeWithoutReceipt: Boolean, deadlineMs: Long = Long.MIN_VALUE) {
        if (initialized) return
        initialized = true
        lastRequestCode = requestCode
        if (token != null) {
            runAttempt(
                PrimaryConnectionState.Waiting(StatusPairingReceipt(requestCode, token), deadlineMs),
                allowExistingConnection = false,
            )
        } else if (closeWithoutReceipt) {
            close()
        }
    }

    fun begin(allowExistingConnection: Boolean) {
        if (state.value == PrimaryConnectionState.Idle) runAttempt(null, allowExistingConnection)
    }

    private fun runAttempt(restored: PrimaryConnectionState.Waiting?, allowExistingConnection: Boolean) {
        val reply = CompletableDeferred<AttemptResult>()
        result = reply
        mutableState.value = restored ?: PrimaryConnectionState.Preparing
        operation = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var token = restored?.receipt?.token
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
                    val deadlineMs = pairing?.deadlineMs ?: checkNotNull(restored).deadlineMs
                    val attemptResult = awaitResult(reply, deadlineMs)
                    val shared = withContext(Dispatchers.IO) {
                        val finished = checkNotNull(token)
                        token = null
                        finishAuthorization(finished, attemptResult == AttemptResult.Accepted)
                    }
                    when (attemptResult) {
                        AttemptResult.Accepted -> if (shared) {
                            PrimaryConnectionOutcome.Shared
                        } else {
                            PrimaryConnectionOutcome.Unverified
                        }
                        AttemptResult.LaunchFailed -> PrimaryConnectionOutcome.LaunchFailed
                        AttemptResult.Cancelled -> PrimaryConnectionOutcome.Cancelled
                        AttemptResult.Expired -> PrimaryConnectionOutcome.Expired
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

    private suspend fun awaitResult(reply: CompletableDeferred<AttemptResult>, deadlineMs: Long): AttemptResult =
        coroutineScope {
            val expiry = launch(start = CoroutineStart.UNDISPATCHED) {
                delay(pairingTimeRemainingMs(deadlineMs, nowMs()))
                complete(AttemptResult.Expired)
            }
            try {
                reply.await()
            } finally {
                expiry.cancel()
            }
        }

    fun launch(request: PrimaryConnectionState.Ready, dispatch: (Intent, Int) -> Unit) {
        if (state.value !== request || expireIfDue()) return
        lastRequestCode = lastRequestCode % 0xffff + 1
        val receipt = StatusPairingReceipt(lastRequestCode, request.pairing.token)
        mutableState.value = PrimaryConnectionState.Waiting(receipt, request.pairing.deadlineMs)
        try {
            dispatch(request.pairing.intent, receipt.requestCode)
        } catch (_: RuntimeException) {
            if (this.receipt === receipt) complete(AttemptResult.LaunchFailed)
        }
    }

    fun receiveResult(requestCode: Int, accepted: Boolean) {
        if (receipt?.tokenFor(requestCode) == null || expireIfDue()) return
        complete(if (accepted) AttemptResult.Accepted else AttemptResult.Cancelled)
    }

    fun expireIfDue(): Boolean {
        val deadlineMs = when (val current = state.value) {
            is PrimaryConnectionState.Ready -> current.pairing.deadlineMs
            is PrimaryConnectionState.Waiting -> current.deadlineMs
            else -> return false
        }
        if (pairingTimeRemainingMs(deadlineMs, nowMs()) > 0) return false
        complete(AttemptResult.Expired)
        return true
    }

    private fun complete(attemptResult: AttemptResult) {
        val current = state.value
        if (current !is PrimaryConnectionState.Ready && current !is PrimaryConnectionState.Waiting) return
        mutableState.value = PrimaryConnectionState.Verifying
        checkNotNull(result).complete(attemptResult)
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

    private enum class AttemptResult { Accepted, LaunchFailed, Cancelled, Expired }
}
