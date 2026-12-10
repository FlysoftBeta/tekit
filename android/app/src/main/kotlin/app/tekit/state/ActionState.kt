package app.tekit.state

import app.tekit.protocol.RpcError

/** Progress of one user-triggered operation, owned by the ViewModel that runs it. */
internal sealed interface ActionState {
    data object Idle : ActionState

    data object Running : ActionState

    data class Succeeded(val text: String) : ActionState

    data class Failed(val error: RpcError) : ActionState
}
