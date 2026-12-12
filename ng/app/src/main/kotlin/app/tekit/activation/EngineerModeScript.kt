package app.tekit.activation

/**
 * The fixed SPRD engineering-mode sequence: DEBUG&LOG -> Adb shell -> command -> START -> Home.
 * It advances only when the next page's structure is visible; a click returning true is not proof.
 */
class EngineerModeScript(
    private val source: WindowSource,
    private val command: String,
) {
    enum class Step { OPENING, DEBUG_LOG, ADB_SHELL, COMMAND, DONE, FAILED }

    var step: Step = Step.OPENING
        private set

    fun tick() {
        val window = source.window() ?: return
        val all = nodes(window).toList()
        when (step) {
            Step.OPENING -> when {
                findField(all) != null -> step = Step.ADB_SHELL
                findRow(all) != null -> step = Step.DEBUG_LOG
                else -> click(findTab(all))
            }
            Step.DEBUG_LOG -> when {
                findField(all) != null -> step = Step.ADB_SHELL
                click(findRow(all)) -> step = Step.ADB_SHELL
                else -> click(findTab(all))
            }
            Step.ADB_SHELL -> {
                val field = findField(all)
                val button = findButton(all)
                when {
                    field == null -> click(findRow(all))
                    running(button) -> click(button)
                    setTextVerified(field, command) -> step = Step.COMMAND
                }
            }
            Step.COMMAND -> {
                val button = findButton(all)
                when {
                    button == null -> if (findRow(all) != null) step = Step.DEBUG_LOG
                    running(button) -> {
                        click(button)
                        step = Step.ADB_SHELL
                    }
                    click(button) -> {
                        source.pressHome()
                        step = Step.DONE
                    }
                }
            }
            Step.DONE, Step.FAILED -> Unit
        }
    }

    fun fail() {
        step = Step.FAILED
    }

    private fun nodes(window: UiNode): Sequence<UiNode> = sequence {
        val queue = ArrayDeque<Pair<UiNode, Int>>().apply { addLast(window to 0) }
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
    }

    private fun children(node: UiNode): List<UiNode> =
        (0 until node.childCount).mapNotNull { node.child(it) }

    private fun byId(all: List<UiNode>, suffix: String): UiNode? =
        all.firstOrNull { it.viewId.orEmpty().endsWith(suffix) }

    private fun findRow(all: List<UiNode>): UiNode? {
        val title = all.firstOrNull {
            it.viewId.orEmpty().endsWith(":id/text_layout") && it.text == "Adb shell"
        } ?: return null
        return ancestor(title, ":id/linearLayout")
    }

    private fun ancestor(node: UiNode, suffix: String): UiNode? {
        var current: UiNode? = node
        var depth = 0
        while (current != null && depth++ < MAX_DEPTH) {
            if (current.viewId.orEmpty().endsWith(suffix)) return current
            current = current.parent()
        }
        return null
    }

    private fun findTab(all: List<UiNode>): UiNode? = all.firstOrNull { node ->
        node.className.orEmpty().endsWith("ActionBar\$Tab") &&
            children(node).any { it.text == "DEBUG&LOG" }
    }

    private fun findField(all: List<UiNode>): UiNode? = byId(all, ":id/adb_shell_cmd1")

    private fun findButton(all: List<UiNode>): UiNode? = byId(all, ":id/start_btn1")

    private fun running(button: UiNode?): Boolean = button?.text == "END"

    private fun click(node: UiNode?): Boolean = node?.click() == true

    private fun setTextVerified(node: UiNode, value: String): Boolean {
        repeat(3) { if (setTextExact(node, value)) return true }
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

    private companion object {
        const val MAX_NODES = 512
        const val MAX_DEPTH = 32
    }
}
