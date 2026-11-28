package app.tekit.activation

/**
 * A UI node the engineering-mode navigator can inspect and act on. The App adapts
 * `AccessibilityNodeInfo` from its AccessibilityService, tekadbd adapts the nodes it reads through
 * UiAutomation; the navigation logic below is shared and unit-tested against fakes.
 */
interface UiNode {
    val text: String?
    val contentDescription: String?
    val className: String?
    val editable: Boolean
    val clickable: Boolean
    val childCount: Int

    fun child(index: Int): UiNode?

    fun parent(): UiNode?

    fun refresh(): Boolean

    fun click(): Boolean

    fun focus(): Boolean

    fun setText(value: String): Boolean
}

/** Where the active window and the global Home action come from. */
interface RootSource {
    fun activeRoot(): UiNode?

    fun pressHome(): Boolean
}
