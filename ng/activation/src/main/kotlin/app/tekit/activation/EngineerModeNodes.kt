package app.tekit.activation

/**
 * Node lookups and actions shared by [EngineerModeAutomator] and [EngineerModeSession].
 *
 * The vendor tree is found by resource id, so both adapters must report view ids. Two lookups need
 * fixed text: the tab container has no id (class ends with `ActionBar$Tab`, the label is a child),
 * and `id/linearLayout` is shared by every row (`Adb shell` is its `id/text_layout` child). A click
 * or tap returning true is not evidence that the page changed; callers re-read the tree.
 */
internal object EngineerModeNodes {
    const val DEBUG_LOG_TAB = "DEBUG&LOG"
    const val ADB_SHELL_ROW = "Adb shell"

    /** Label of `id/start_btn1` while a command runs. */
    const val RUNNING_LABEL = "END"

    /** Label of `id/start_btn1` while no command runs. */
    const val IDLE_LABEL = "START"

    /** Button that resets a page whose `id/start_btn1` is stuck on `END`. */
    const val CLEAR_DATA_LABEL = "CLEAR DATA"

    /** Bounded breadth-first walk; shared parent links and deep lists must not hang the caller. */
    fun all(window: UiNode): List<UiNode> = sequence {
        val queue = ArrayDeque<Pair<UiNode, Int>>()
        queue.addLast(window to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            yield(node)
            if (depth >= MAX_DEPTH) continue
            for (index in 0 until node.childCount) {
                node.child(index)?.let { queue.addLast(it to depth + 1) }
            }
        }
    }.toList()

    fun children(node: UiNode): List<UiNode> =
        (0 until node.childCount).mapNotNull { node.child(it) }

    /**
     * "Adb shell" row: `id/linearLayout` is shared by every row, so the row's title text selects
     * the container, found as the nearest `id/linearLayout` ancestor.
     */
    fun findRow(all: List<UiNode>): UiNode? {
        val title = all.firstOrNull {
            it.viewId.orEmpty().endsWith(":id/text_layout") && it.text == ADB_SHELL_ROW
        } ?: return null
        return ancestor(title, ":id/linearLayout")
    }

    /** All tabs have no id, so the class and the label child select the `DEBUG&LOG` one. */
    fun findTab(all: List<UiNode>): UiNode? = all.firstOrNull { node ->
        node.className.orEmpty().endsWith("ActionBar\$Tab") &&
            children(node).any { it.text == DEBUG_LOG_TAB }
    }

    fun findField(all: List<UiNode>): UiNode? = byId(all, ":id/adb_shell_cmd1")

    fun findButton(all: List<UiNode>): UiNode? = byId(all, ":id/start_btn1")

    /**
     * `CLEAR DATA` has no resource id on the observed build. The clickable node is preferred because
     * the label may sit on a child of the button.
     */
    fun findClearData(all: List<UiNode>): UiNode? {
        val candidates = all.filter { node ->
            node.text.matchesLabel(CLEAR_DATA_LABEL) ||
                node.contentDescription.matchesLabel(CLEAR_DATA_LABEL)
        }
        return candidates.firstOrNull { it.clickable } ?: candidates.firstOrNull()
    }

    private fun String?.matchesLabel(label: String): Boolean =
        this?.trim()?.equals(label, ignoreCase = true) == true

    fun running(button: UiNode?): Boolean = button?.text == RUNNING_LABEL

    fun idle(button: UiNode?): Boolean = button?.text == IDLE_LABEL

    fun byId(all: List<UiNode>, suffix: String): UiNode? =
        all.firstOrNull { it.viewId.orEmpty().endsWith(suffix) }

    /** Nearest ancestor (including [node]) whose view id ends with [suffix]. */
    fun ancestor(node: UiNode, suffix: String): UiNode? {
        var current: UiNode? = node
        var depth = 0
        while (current != null && depth++ < MAX_DEPTH) {
            if (current.viewId.orEmpty().endsWith(suffix)) return current
            current = current.parent()
        }
        return null
    }

    /** Clicks the node, otherwise injects a tap at its centre (a row is not always clickable). */
    fun activate(source: WindowSource, node: UiNode?): Boolean {
        if (node == null) return false
        if (node.click()) return true
        val bounds = node.bounds ?: return false
        if (bounds.isEmpty) return false
        return source.tap(bounds.centerX, bounds.centerY)
    }

    /** Some vendor input fields ignore a long `ACTION_SET_TEXT` but accept the text in growing steps. */
    fun setTextVerified(node: UiNode, value: String): Boolean {
        repeat(FULL_ATTEMPTS) {
            if (setTextExact(node, value)) return true
        }
        for (length in 1..value.length) {
            if (!setTextExact(node, value.substring(0, length))) return false
        }
        return true
    }

    private fun setTextExact(node: UiNode, value: String): Boolean {
        node.focus()
        if (!node.setText(value)) return false
        node.refresh()
        return node.text.orEmpty().trim() == value.trim()
    }

    private const val FULL_ATTEMPTS = 3
    private const val MAX_NODES = 512
    private const val MAX_DEPTH = 32
}
