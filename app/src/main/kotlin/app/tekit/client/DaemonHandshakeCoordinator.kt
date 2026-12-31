package app.tekit.client

import android.util.Log
import app.tekit.bridge.IDaemonService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Serializes attachment, refresh, retry and stop requests for the App's normal handshake. */
internal class DaemonHandshakeCoordinator(
    private val scope: CoroutineScope,
    private val currentDaemon: () -> IDaemonService?,
    private val canHandshake: () -> Boolean,
    private val onAttachment: (IDaemonService?) -> Unit,
    private val onDisconnected: (IDaemonService?) -> Unit,
    private val handshake: suspend (IDaemonService) -> Boolean,
    private val retryDelayMs: Long = 5_000L,
) {
    private sealed interface Request {
        class Attachment(val daemon: IDaemonService?) : Request
        class Refresh(val daemon: IDaemonService?, val force: Boolean) : Request
        class Cancel(val done: CompletableDeferred<Unit>) : Request
        class Stopped(val daemon: IDaemonService, val done: CompletableDeferred<Unit>) : Request
    }

    private class Attempt(val daemon: IDaemonService) {
        @Volatile
        var running = true
        lateinit var job: Job
    }

    private val requests = Channel<Request>(Channel.UNLIMITED)
    private var attempt: Attempt? = null

    init {
        scope.launch {
            for (request in requests) {
                try {
                    dispatch(request)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: RuntimeException) {
                    Log.w("DaemonHandshake", "could not handle a daemon connection event", failure)
                }
            }
        }
    }

    fun attachmentChanged(daemon: IDaemonService?) {
        requests.trySend(Request.Attachment(daemon))
    }

    fun refresh(daemon: IDaemonService?, force: Boolean = true) {
        requests.trySend(Request.Refresh(daemon, force))
    }

    suspend fun cancel() {
        val done = CompletableDeferred<Unit>()
        requests.send(Request.Cancel(done))
        done.await()
    }

    suspend fun stopped(daemon: IDaemonService) {
        val done = CompletableDeferred<Unit>()
        requests.send(Request.Stopped(daemon, done))
        done.await()
    }

    private fun dispatch(request: Request) {
        when (request) {
            is Request.Attachment -> attached(request.daemon)
            is Request.Refresh -> refreshAttached(request.daemon, request.force)
            is Request.Cancel -> try {
                cancelAttempt()
            } finally {
                request.done.complete(Unit)
            }
            is Request.Stopped -> try {
                if (isCurrent(request.daemon)) {
                    cancelAttempt()
                    onDisconnected(request.daemon)
                }
            } finally {
                request.done.complete(Unit)
            }
        }
    }

    private fun attached(daemon: IDaemonService?) {
        if (!isCurrent(daemon)) return
        cancelAttempt()
        onAttachment(daemon)
        if (daemon != null && canHandshake() && isCurrent(daemon)) startAttempt(daemon)
    }

    private fun refreshAttached(daemon: IDaemonService?, force: Boolean) {
        if (!canHandshake() || !isCurrent(daemon)) return
        val existing = attempt
        if (!force && existing?.running == true && existing.daemon.asBinder() === daemon?.asBinder()) return
        cancelAttempt()
        if (daemon == null) onDisconnected(null) else startAttempt(daemon)
    }

    private fun startAttempt(daemon: IDaemonService) {
        val run = Attempt(daemon)
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (canHandshake() && isCurrent(daemon)) {
                    run.running = true
                    val retry = handshake(daemon)
                    run.running = false
                    if (!retry) return@launch
                    delay(retryDelayMs)
                }
            } finally {
                run.running = false
            }
        }
        attempt = run
        run.job.start()
    }

    private fun cancelAttempt() {
        attempt?.job?.cancel()
        attempt = null
    }

    private fun isCurrent(daemon: IDaemonService?): Boolean =
        currentDaemon()?.asBinder() === daemon?.asBinder()
}
