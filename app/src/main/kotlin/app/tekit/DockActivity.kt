package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * The dock entry. No dock UI is shown, so the activity finishes without composing the board.
 */
class DockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}

/**
 * Whether a new ASSIST that reaches an existing assistant activity starts a new board.
 *
 * [onResumed] and [onPaused] follow the window, and [resetOnNewIntent] is asked before the board is
 * replaced. While the window is resumed the board is already showing, so the request is ignored; on
 * the way back it is reset.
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
