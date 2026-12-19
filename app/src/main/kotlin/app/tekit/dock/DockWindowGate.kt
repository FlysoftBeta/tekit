package app.tekit.dock

/**
 * Whether a new ASSIST that reaches an existing assistant activity starts a new board.
 *
 * The activity owns the gate: [onResumed] and [onPaused] follow the window, and [resetOnNewIntent]
 * is asked before the board is replaced. While the window is resumed the dock is already showing
 * the current board, so the request is ignored; on the way back it is reset.
 */
internal class DockWindowGate {
    private var resumed = false

    fun onResumed() {
        resumed = true
    }

    fun onPaused() {
        resumed = false
    }

    fun resetOnNewIntent(): Boolean = !resumed
}
