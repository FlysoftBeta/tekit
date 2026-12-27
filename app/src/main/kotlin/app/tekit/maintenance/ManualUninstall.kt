package app.tekit.maintenance

import app.tekit.protocol.Endpoints
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ManualUninstallState(
    val packages: List<String> = emptyList(),
    val attempt: Long? = null,
    val finished: Boolean = false,
) {
    val active: Boolean get() = packages.isNotEmpty()
}

/** Remembers the requested system uninstall sequence when the console leaves. */
internal class ManualUninstall {
    private val mutableState = MutableStateFlow(ManualUninstallState())
    val state = mutableState.asStateFlow()
    private var nextAttempt = 0L

    fun start(packages: List<String>) {
        if (state.value.active) return
        val targets = packages.filter { it != Endpoints.APP_PACKAGE }.distinct()
        mutableState.value = ManualUninstallState(targets, finished = targets.isEmpty())
    }

    fun openPrompt(packageName: String, expectedAttempt: Long?): Long? {
        val current = state.value
        if (current.packages.firstOrNull() != packageName || current.attempt != expectedAttempt) return null
        val attempt = ++nextAttempt
        mutableState.value = current.copy(attempt = attempt)
        return attempt
    }

    fun promptReturned(attempt: Long) {
        val current = state.value
        if (current.attempt != attempt) return
        val remaining = current.packages.drop(1)
        mutableState.value = ManualUninstallState(remaining, finished = remaining.isEmpty())
    }

    fun promptFailed(attempt: Long) {
        val current = state.value
        if (current.attempt == attempt) mutableState.value = current.copy(attempt = null)
    }

    fun dismiss() {
        mutableState.value = ManualUninstallState()
    }
}
