package app.tekit.activation

/** Steps of the engineering-mode activation shared by the App and tekadbd. */
enum class ActivationStep {
    IDLE,
    OPENING_ENGINEER_MODE,
    DEBUG_LOG,
    ADB_SHELL,
    COMMAND,
    DONE,
    FAILED,
}

data class ActivationProgress(val step: ActivationStep, val message: String? = null)

/**
 * Drives the vendor engineering-mode UI: the DEBUG&LOG tab, the "Adb shell" list row, the first
 * command field, its START button and Home. The exact labels and resource ids come from the vendor
 * dumps (`ui-debug-log.xml`, `ui-debug-log-2.xml`):
 *
 * - tabs: TELEPHONY / DEBUG&LOG / CONNECTIVITY / HARDWARE, the label sits in a clickable
 *   `ActionBar$Tab`;
 * - row: `Adb shell` is a non-clickable TextView inside a non-clickable LinearLayout/ListView, so
 *   it has to be activated by injecting a tap at its bounds centre;
 * - command page: `com.sprd.engineermode:id/adb_shell_cmd1` (EditText) and
 *   `com.sprd.engineermode:id/start_btn1` (Button, text START).
 *
 * The caller polls [tick] with its own interval and deadline and starts the engineering-mode
 * activity itself; this class only reads the active window through [RootSource].
 */
class EngineerModeAutomator(
    private val source: RootSource,
    private val command: String,
) {
    private var step = ActivationStep.IDLE

    val currentStep: ActivationStep
        get() = step

    fun start(): ActivationProgress {
        step = ActivationStep.OPENING_ENGINEER_MODE
        return ActivationProgress(step)
    }

    fun fail(message: String): ActivationProgress {
        step = ActivationStep.FAILED
        return ActivationProgress(step, message)
    }

    /** Advances the state machine as far as the current window allows. */
    fun tick(): ActivationProgress {
        if (step == ActivationStep.IDLE) return start()
        if (step == ActivationStep.DONE || step == ActivationStep.FAILED) {
            return ActivationProgress(step)
        }
        val root = source.activeRoot()
            ?: return ActivationProgress(step, "waiting for the engineering-mode window")
        return when (step) {
            ActivationStep.OPENING_ENGINEER_MODE -> {
                if (activateExact(root, DEBUG_LOG_TAB)) advance(ActivationStep.DEBUG_LOG)
                else ActivationProgress(step, "waiting for the DEBUG&LOG tab")
            }
            ActivationStep.DEBUG_LOG -> {
                if (activateExact(root, ADB_SHELL_ROW)) advance(ActivationStep.ADB_SHELL)
                else ActivationProgress(step, "waiting for the Adb shell row")
            }
            ActivationStep.ADB_SHELL -> {
                val field = findCommandField(root)
                if (field != null && setTextVerified(field, command)) {
                    advance(ActivationStep.COMMAND)
                } else {
                    ActivationProgress(step, "waiting for the command field or text readback")
                }
            }
            ActivationStep.COMMAND -> {
                if (activateNode(root, findStartButton(root))) {
                    if (source.pressHome()) advance(ActivationStep.DONE) else fail("could not leave the engineering-mode UI")
                } else {
                    ActivationProgress(step, "waiting for the START button")
                }
            }
            else -> ActivationProgress(step)
        }
    }

    private fun advance(next: ActivationStep): ActivationProgress {
        step = next
        return ActivationProgress(step)
    }

    /** Activates the first node whose label matches [label] exactly (normalised), ignoring case. */
    private fun activateExact(root: UiNode, label: String): Boolean {
        val target = nodes(root).firstOrNull { node -> nodeLabels(node).any { it == normalize(label) } }
        return activateNode(root, target)
    }

    private fun activateNode(root: UiNode, node: UiNode?): Boolean {
        if (node == null) return false
        if (clickTarget(node)) return true
        val point = node.tapPoint() ?: return false
        return source.tap(point.first, point.second)
    }

    /** Clicks the nearest clickable ancestor (the node itself included). */
    private fun clickTarget(node: UiNode): Boolean {
        var current: UiNode? = node
        var depth = 0
        while (current != null && depth < MAX_DEPTH) {
            if (current.clickable && current.click()) return true
            current = current.parent()
            depth++
        }
        return false
    }

    /** The first command row's EditText; other rows belong to further commands. */
    private fun findCommandField(root: UiNode): UiNode? {
        val editables = nodes(root).filter { it.editable }.toList()
        return editables.firstOrNull { it.viewId?.endsWith(COMMAND_FIELD_ID) == true }
            ?: editables.firstOrNull()
    }

    /** The first command row's START button, matched by resource id first. */
    private fun findStartButton(root: UiNode): UiNode? {
        val all = nodes(root).toList()
        all.firstOrNull { it.viewId?.endsWith(START_BUTTON_ID) == true }
            ?.let { return it }
        return all.firstOrNull { node -> nodeLabels(node).any { it == normalize(START_LABEL) } }
    }

    private fun setTextVerified(node: UiNode, value: String): Boolean {
        repeat(FULL_ATTEMPTS) {
            if (setTextExact(node, value)) return true
        }
        // Some vendor input fields mangle a long setText but accept a progressively longer text.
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

    private fun nodeLabels(node: UiNode): List<String> =
        listOfNotNull(node.text, node.contentDescription)
            .map(::normalize)
            .filter { it.isNotEmpty() }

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

    private fun normalize(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }

    private companion object {
        const val FULL_ATTEMPTS = 3
        const val MAX_NODES = 512
        const val MAX_DEPTH = 32
        const val DEBUG_LOG_TAB = "DEBUG&LOG"
        const val ADB_SHELL_ROW = "Adb shell"
        const val START_LABEL = "START"
        const val COMMAND_FIELD_ID = "adb_shell_cmd1"
        const val START_BUTTON_ID = "start_btn1"
    }
}
