package app.tekit.activation

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

interface UiNode {
    val text: String?
    val contentDescription: String?
    val className: String?
    val viewId: String?
    val editable: Boolean
    val clickable: Boolean
    val selected: Boolean
    val childCount: Int

    fun child(index: Int): UiNode?
    fun parent(): UiNode?
    fun refresh(): Boolean
    fun click(): Boolean
    fun focus(): Boolean
    fun setText(value: String): Boolean
}

interface WindowSource {
    fun window(): UiNode?
    fun pressHome(): Boolean
}

class AccessibilityNode(private val node: AccessibilityNodeInfo) : UiNode {
    override val text: String? get() = node.text?.toString()
    override val contentDescription: String? get() = node.contentDescription?.toString()
    override val className: String? get() = node.className?.toString()
    override val viewId: String? get() = node.viewIdResourceName
    override val editable: Boolean get() = node.isEditable
    override val clickable: Boolean get() = node.isClickable
    override val selected: Boolean get() = node.isSelected
    override val childCount: Int get() = node.childCount

    override fun child(index: Int): UiNode? = node.getChild(index)?.let(::AccessibilityNode)

    override fun parent(): UiNode? = node.parent?.let(::AccessibilityNode)

    override fun refresh(): Boolean = node.refresh()

    override fun click(): Boolean = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)

    override fun focus(): Boolean = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

    override fun setText(value: String): Boolean = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_TEXT,
        Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        },
    )
}
