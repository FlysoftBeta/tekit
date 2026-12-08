package app.tekit.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow

/**
 * The App state as its owner in the App process holds it. The VPN service reads it here and never
 * reads `files/app-state.json` itself, so it always sees the state the App last persisted and never
 * races the owner on the file.
 */
object AppStateSource {
    private val published = CompletableDeferred<StateFlow<AppState?>>()

    /** Called once by the owner after it loaded the file. */
    fun publish(state: StateFlow<AppState?>) {
        published.complete(state)
    }

    /** The current state once loaded; null before the owner loaded it or when there is none. */
    fun current(): AppState? = if (published.isCompleted) published.getCompleted().value else null

    /** Waits for the owner to load the file, then returns the current state. */
    suspend fun await(): AppState? = published.await().value
}
