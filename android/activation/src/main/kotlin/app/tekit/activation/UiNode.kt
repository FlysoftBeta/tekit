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
    val viewId: String?
    val bounds: String?
    val editable: Boolean
    val clickable: Boolean
    val scrollable: Boolean
    val selected: Boolean
    val childCount: Int

    fun child(index: Int): UiNode?

    fun parent(): UiNode?

    fun refresh(): Boolean

    fun click(): Boolean

    fun focus(): Boolean

    fun setText(value: String): Boolean

    /** Centre of the node in screen coordinates, used for touch injection when the node is not clickable. */
    fun tapPoint(): Pair<Int, Int>?
}

/** Where the active window, the global Home action and touch injection come from. */
interface RootSource {
    fun activeRoot(): UiNode?

    fun pressHome(): Boolean

    /**
     * Injects a single tap at screen coordinates. Both implementations can do this: App through
     * `AccessibilityService.dispatchGesture`, tekadbd through `UiAutomation.injectInputEvent`.
     */
    fun tap(x: Int, y: Int): Boolean = false
}
