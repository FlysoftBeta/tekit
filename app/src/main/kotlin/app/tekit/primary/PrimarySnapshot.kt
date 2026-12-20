package app.tekit.primary

import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.PermissionSnapshot
import app.tekit.state.AppState

/** The published product record, daemon session state and operation messages. */
internal data class PrimarySnapshot(
    val state: AppState,
    val daemonGeneration: Long?,
    val daemonAttached: Boolean,
    val daemonStatus: DaemonStatus?,
    val permissions: PermissionSnapshot?,
    val statusText: String,
    val lastError: String?,
    val lastUpdateMessage: String? = null,
    val lastAppListMessage: String? = null,
) {
    val daemonReady: Boolean get() = daemonGeneration != null
}
