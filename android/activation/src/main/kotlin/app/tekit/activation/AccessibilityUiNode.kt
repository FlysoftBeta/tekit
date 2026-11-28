package app.tekit.activation

/** Thin adapter so both the App and tekadbd can wrap platform AccessibilityNodeInfo objects. */
class AccessibilityUiNode(private val node: android.view.accessibility.AccessibilityNodeInfo) : UiNode {
    override val text: String?
        get() = node.text?.toString()

    override val contentDescription: String?
        get() = node.contentDescription?.toString()

    override val className: String?
        get() = node.className?.toString()

    override val viewId: String?
        get() = node.viewIdResourceName

    override val bounds: String?
        get() = android.graphics.Rect().also { node.getBoundsInScreen(it) }.toShortString()

    override val editable: Boolean
        get() = node.isEditable

    override val clickable: Boolean
        get() = node.isClickable

    override val scrollable: Boolean
        get() = node.isScrollable

    override val selected: Boolean
        get() = node.isSelected

    override val childCount: Int
        get() = node.childCount

    override fun child(index: Int): UiNode? =
        node.getChild(index)?.let { AccessibilityUiNode(it) }

    override fun parent(): UiNode? =
        node.parent?.let { AccessibilityUiNode(it) }

    override fun refresh(): Boolean = node.refresh()

    override fun click(): Boolean = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)

    override fun focus(): Boolean = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)

    override fun setText(value: String): Boolean {
        val arguments = android.os.Bundle().apply {
            putCharSequence(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                value,
            )
        }
        return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    override fun tapPoint(): Pair<Int, Int>? {
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return null
        return rect.centerX() to rect.centerY()
    }
}
