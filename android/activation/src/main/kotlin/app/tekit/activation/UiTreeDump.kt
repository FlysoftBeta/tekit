package app.tekit.activation

/** XML-ish dump of the current window, written by tekadbd when the activation gets stuck. */
object UiTreeDump {
    private const val MAX_NODES = 200
    private const val MAX_DEPTH = 40

    fun dump(root: UiNode): String {
        val builder = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<hierarchy>\n")
        var visited = 0
        val queue = ArrayDeque<Pair<UiNode, Int>>()
        queue.addLast(root to 0)
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            builder.append("  ".repeat(depth + 1))
            builder.append("<node")
            attribute(builder, "class", node.className)
            attribute(builder, "text", node.text)
            attribute(builder, "desc", node.contentDescription)
            attribute(builder, "id", node.viewId)
            attribute(builder, "bounds", node.bounds)
            attribute(builder, "clickable", node.clickable.toString())
            attribute(builder, "scrollable", node.scrollable.toString())
            attribute(builder, "selected", node.selected.toString())
            attribute(builder, "editable", node.editable.toString())
            if (node.childCount == 0 || depth >= MAX_DEPTH) {
                builder.append(" />\n")
                continue
            }
            builder.append(">\n")
            for (index in 0 until node.childCount) {
                val child = node.child(index) ?: continue
                queue.addLast(child to depth + 1)
            }
            builder.append("  ".repeat(depth + 1)).append("</node>\n")
        }
        builder.append("</hierarchy>\n")
        return builder.toString()
    }

    /** Distinct non-blank texts/descriptions, used in the failure detail shown by the installer. */
    fun labels(root: UiNode, limit: Int = 12): List<String> {
        val result = mutableListOf<String>()
        for (node in nodes(root)) {
            for (value in listOfNotNull(node.text, node.contentDescription)) {
                val label = value.trim()
                if (label.isEmpty() || label in result) continue
                result += label
                if (result.size >= limit) return result
            }
        }
        return result
    }

    private fun nodes(root: UiNode): Sequence<UiNode> = sequence {
        val queue = ArrayDeque<Pair<UiNode, Int>>()
        queue.addLast(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            yield(node)
            if (depth >= MAX_DEPTH) continue
            for (index in 0 until node.childCount) {
                val child = node.child(index) ?: continue
                queue.addLast(child to depth + 1)
            }
        }
    }

    private fun attribute(builder: StringBuilder, name: String, value: String?) {
        if (value.isNullOrEmpty()) return
        builder.append(' ').append(name).append("=\"")
        for (character in value) {
            when (character) {
                '&' -> builder.append("&amp;")
                '<' -> builder.append("&lt;")
                '>' -> builder.append("&gt;")
                '"' -> builder.append("&quot;")
                '\n' -> builder.append("\\n")
                else -> builder.append(character)
            }
        }
        builder.append('"')
    }
}
