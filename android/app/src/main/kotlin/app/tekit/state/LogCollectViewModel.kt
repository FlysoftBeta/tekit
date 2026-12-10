package app.tekit.state

import android.app.Application
import android.os.ParcelFileDescriptor
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.R
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LogIdParams
import app.tekit.protocol.LogItem
import app.tekit.protocol.LogKind
import app.tekit.protocol.LogOpenParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The last lines of one log file of an item. */
internal sealed interface LogViewerState {
    val item: LogItem
    val kind: LogKind

    data class Loading(override val item: LogItem, override val kind: LogKind) : LogViewerState

    data class Loaded(
        override val item: LogItem,
        override val kind: LogKind,
        val lines: List<String>,
        /** The file held more lines than [LogCollectViewModel.MAX_LINES]; only the last ones are shown. */
        val truncated: Boolean,
    ) : LogViewerState

    data class Failed(override val item: LogItem, override val kind: LogKind, val error: RpcError) : LogViewerState
}

internal data class LogCollectUiState(
    /** Null until the first list arrives. */
    val items: List<LogItem>? = null,
    val action: ActionState = ActionState.Idle,
    val viewer: LogViewerState? = null,
)

/** The collected log items of teksystemd: listing, saving one now, deleting and reading them. */
internal class LogCollectViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(LogCollectUiState())
    val state: StateFlow<LogCollectUiState> = mutableState.asStateFlow()

    fun refresh() {
        viewModelScope.launch {
            try {
                val list = SystemdConnection.call(Methods.SystemdLogList, Unit)
                mutableState.update { it.copy(items = list.items) }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(action = ActionState.Failed(failure.toError())) }
            }
        }
    }

    fun triggerNow() = act { SystemdConnection.call(Methods.SystemdLogTriggerNow, Unit) }

    fun clear() = act {
        SystemdConnection.call(Methods.SystemdLogClear, Unit)
        mutableState.update { it.copy(viewer = null) }
    }

    fun delete(item: LogItem) = act {
        SystemdConnection.call(Methods.SystemdLogDelete, LogIdParams(item.id))
        if (mutableState.value.viewer?.item?.id == item.id) mutableState.update { it.copy(viewer = null) }
    }

    fun open(item: LogItem, kind: LogKind) {
        mutableState.update { it.copy(viewer = LogViewerState.Loading(item, kind)) }
        viewModelScope.launch {
            val viewer = try {
                val (lines, truncated) = readTail(item, kind)
                LogViewerState.Loaded(item, kind, lines, truncated)
            } catch (failure: RpcException) {
                LogViewerState.Failed(item, kind, failure.toError())
            }
            // A newer open or close wins over a slow read.
            mutableState.update { current ->
                val shown = current.viewer
                if (shown != null && shown.item.id == item.id && shown.kind == kind) current.copy(viewer = viewer) else current
            }
        }
    }

    fun closeViewer() {
        mutableState.update { it.copy(viewer = null) }
    }

    private fun act(block: suspend () -> Unit) {
        mutableState.update { it.copy(action = ActionState.Running) }
        viewModelScope.launch {
            val action = try {
                block()
                ActionState.Idle
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            }
            mutableState.update { it.copy(action = action) }
            refresh()
        }
    }

    private suspend fun readTail(item: LogItem, kind: LogKind): Pair<List<String>, Boolean> =
        withContext(Dispatchers.IO) {
            // Open and wrap in the same dispatch: a cancellation between the two would leak the descriptor.
            val descriptor = SystemdConnection.logOpen(LogOpenParams(item.id, kind))
            try {
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { reader ->
                    val tail = ArrayDeque<String>()
                    var truncated = false
                    for (line in reader.lineSequence()) {
                        if (tail.size == MAX_LINES) {
                            tail.removeFirst()
                            truncated = true
                        }
                        tail.addLast(line)
                    }
                    tail.toList() to truncated
                }
            } catch (failure: IOException) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    app.getString(R.string.log_read_failed, failure.describe()),
                    failure,
                )
            }
        }

    companion object {
        const val MAX_LINES = 20_000
    }
}
