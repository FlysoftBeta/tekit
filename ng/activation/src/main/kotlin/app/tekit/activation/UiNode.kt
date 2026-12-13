package app.tekit.activation

/**
 * A node of the active window. The App adapts it from an `AccessibilityService`, the shell
 * bootstrap from `UiAutomation`; the automator below is shared by both.
 */
interface UiNode {
    val text: String?
    val contentDescription: String?
    val className: String?
    val viewId: String?
    val editable: Boolean
    val clickable: Boolean
    val selected: Boolean
    val childCount: Int

    /** Screen bounds; used to inject a tap when the node does not accept `ACTION_CLICK`. */
    val bounds: NodeBounds?

    fun child(index: Int): UiNode?

    fun parent(): UiNode?

    fun refresh(): Boolean

    fun click(): Boolean

    fun focus(): Boolean

    fun setText(value: String): Boolean
}

data class NodeBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = right <= left || bottom <= top
}

/** Active window, Home and touch injection; the App uses accessibility, the bootstrap UiAutomation. */
interface WindowSource {
    fun window(): UiNode?

    fun pressHome(): Boolean

    fun tap(x: Int, y: Int): Boolean
}
