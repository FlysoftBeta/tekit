package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the recent-task area of the dock shows. */
internal sealed interface DockTasks {
    data object Loading : DockTasks
    data class Ready(val cards: List<DockCard>) : DockTasks
    /** The recents list comes from teksystemd; without it only the app grid works. */
    data class Unavailable(val message: String) : DockTasks
}

internal data class DockUiState(
    val tasks: DockTasks = DockTasks.Loading,
    val apps: List<LauncherApp>? = null,
    /** Card icons keyed by [DockCard.component] or, without one, by package name. */
    val icons: Map<String, ImageBitmap?> = emptyMap(),
)

internal class DockViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(DockUiState())
    val state: StateFlow<DockUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) { loadLauncherApps(app) }
            mutableState.update { it.copy(apps = apps) }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            val tasks = try {
                SystemdConnection.call(Methods.SystemdRecentTasks, Unit).tasks
            } catch (failure: RpcException) {
                mutableState.update { it.copy(tasks = DockTasks.Unavailable(unavailableMessage(failure))) }
                return@launch
            }
            val cards = withContext(Dispatchers.IO) {
                DockPresenter.present(tasks, app.packageName, ::applicationLabel)
            }
            mutableState.update { it.copy(tasks = DockTasks.Ready(cards)) }
            loadIcons(cards)
        }
    }

    /** Brings the card's task to the front; a task that vanished meanwhile is launched afresh. */
    fun open(card: DockCard, onDone: () -> Unit) {
        viewModelScope.launch {
            try {
                SystemdConnection.call(Methods.SystemdTaskStart, TaskParams(card.taskIds.first()))
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) {
                    Log.w(TAG, "could not bring task ${card.taskIds.first()} to the front", failure)
                    refresh()
                    return@launch
                }
                app.packageManager.getLaunchIntentForPackage(card.packageName)?.let {
                    app.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            onDone()
        }
    }

    fun remove(card: DockCard) = removeAll(listOf(card))

    fun clearAll() {
        val ready = mutableState.value.tasks as? DockTasks.Ready ?: return
        removeAll(ready.cards)
    }

    /** Drops the cards at once and removes their tasks; the list is re-read if a removal fails. */
    private fun removeAll(cards: List<DockCard>) {
        val keys = cards.map { it.key }.toSet()
        mutableState.update { state ->
            val ready = state.tasks as? DockTasks.Ready ?: return@update state
            state.copy(tasks = DockTasks.Ready(ready.cards.filterNot { it.key in keys }))
        }
        viewModelScope.launch {
            var failed = false
            for (taskId in cards.flatMap { it.taskIds }) {
                try {
                    SystemdConnection.call(Methods.SystemdTaskRemove, TaskParams(taskId))
                } catch (failure: RpcException) {
                    Log.w(TAG, "could not remove task $taskId", failure)
                    failed = true
                }
            }
            if (failed) refresh()
        }
    }

    private suspend fun loadIcons(cards: List<DockCard>) {
        val missing = cards.map { iconKey(it) }.distinct().filter { it !in mutableState.value.icons }
        if (missing.isEmpty()) return
        val loaded = withContext(Dispatchers.IO) {
            cards.filter { iconKey(it) in missing }.distinctBy { iconKey(it) }.associate { iconKey(it) to icon(it) }
        }
        mutableState.update { it.copy(icons = it.icons + loaded) }
    }

    private fun icon(card: DockCard): ImageBitmap? {
        val packageManager = app.packageManager
        return try {
            val component = card.component?.let(ComponentName::unflattenFromString)
            val drawable = if (component != null) {
                packageManager.getActivityIcon(component)
            } else {
                packageManager.getApplicationIcon(card.packageName)
            }
            drawable.toImageBitmap()
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        } catch (failure: RuntimeException) {
            null
        }
    }

    private fun applicationLabel(packageName: String): String = try {
        val info = app.packageManager.getApplicationInfo(packageName, 0)
        app.packageManager.getApplicationLabel(info).toString()
    } catch (failure: PackageManager.NameNotFoundException) {
        packageName
    }

    private fun unavailableMessage(failure: RpcException): String = when (failure.code) {
        ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED -> app.getString(R.string.dock_unavailable)
        else -> app.getString(R.string.dock_failed, failure.message.orEmpty())
    }

    private companion object {
        const val TAG = "Dock"
    }
}

internal fun iconKey(card: DockCard): String = card.component ?: card.packageName
