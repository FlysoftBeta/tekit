package app.tekit.activation

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
import android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
import android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS
import android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT

/** [UiNode] over a platform node; used by the App's accessibility service. */
class AccessibilityNode(
    private val node: AccessibilityNodeInfo,
) : UiNode {
    override val text: String?
        get() = node.text?.toString()

    override val contentDescription: String?
        get() = node.contentDescription?.toString()

    override val className: String?
        get() = node.className?.toString()

    override val viewId: String?
        get() = node.viewIdResourceName

    override val editable: Boolean
        get() = node.isEditable

    override val clickable: Boolean
        get() = node.isClickable

    override val selected: Boolean
        get() = node.isSelected

    override val childCount: Int
        get() = node.childCount

    override val bounds: NodeBounds?
        get() {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.isEmpty) return null
            return NodeBounds(rect.left, rect.top, rect.right, rect.bottom)
        }

    override fun child(index: Int): UiNode? =
        node.getChild(index)?.let(::AccessibilityNode)

    override fun parent(): UiNode? =
        node.parent?.let(::AccessibilityNode)

    override fun refresh(): Boolean = node.refresh()

    override fun click(): Boolean = node.performAction(ACTION_CLICK)

    override fun focus(): Boolean = node.performAction(ACTION_FOCUS)

    override fun setText(value: String): Boolean {
        val arguments = Bundle().apply {
            putCharSequence(ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(ACTION_SET_TEXT, arguments)
    }
}
