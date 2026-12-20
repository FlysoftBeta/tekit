package app.tekit.ui

import androidx.annotation.MainThread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job

/** Retains one Android installer prompt until a resumed window launches it. */
internal class InstallConfirmation<T : Any> {
    class Request<T : Any>(val prompt: T, val operation: Job) {
        val launched = CompletableDeferred<Unit>()
    }

    private val mutablePending = MutableStateFlow<Request<T>?>(null)
    val pending = mutablePending.asStateFlow()

    @MainThread
    suspend fun awaitLaunch(prompt: T) {
        val request = Request(prompt, currentCoroutineContext().job)
        check(mutablePending.compareAndSet(null, request))
        try {
            request.launched.await()
        } finally {
            mutablePending.compareAndSet(request, null)
        }
    }

    @MainThread
    fun launch(request: Request<T>, start: (T) -> Unit) {
        if (!request.operation.isActive || !mutablePending.compareAndSet(request, null)) return
        try {
            start(request.prompt)
        } catch (failure: RuntimeException) {
            request.launched.completeExceptionally(failure)
            return
        }
        request.launched.complete(Unit)
    }
}
