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
 * Drives the vendor engineering-mode UI: DEBUG&LOG -> Adb Shell -> fixed command -> START -> Home.
 *
 * The caller polls [tick] with its own interval and deadline and starts the engineering-mode
 * activity itself; this class only reads the active window through [RootSource]. The logic is
 * identical for the App's AccessibilityService and tekadbd's UiAutomation, which is why both use
 * this automator instead of an external UI automation framework.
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
                if (clickText(root, DEBUG_TEXTS)) advance(ActivationStep.DEBUG_LOG)
                else ActivationProgress(step, "waiting for DEBUG&LOG")
            }
            ActivationStep.DEBUG_LOG -> {
                if (clickText(root, SHELL_TEXTS)) advance(ActivationStep.ADB_SHELL)
                else ActivationProgress(step, "waiting for Adb Shell")
            }
            ActivationStep.ADB_SHELL -> {
                val field = findEditable(root)
                if (field != null && setTextVerified(field, command)) advance(ActivationStep.COMMAND)
                else ActivationProgress(step, "waiting for the command field or text readback")
            }
            ActivationStep.COMMAND -> {
                if (clickText(root, START_TEXTS)) {
                    val home = source.pressHome()
                    if (home) advance(ActivationStep.DONE) else fail("could not leave the engineering-mode UI")
                } else {
                    ActivationProgress(step, "waiting for START")
                }
            }
            else -> ActivationProgress(step)
        }
    }

    private fun advance(next: ActivationStep): ActivationProgress {
        step = next
        return ActivationProgress(step)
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

    private fun clickText(root: UiNode, needles: List<String>): Boolean {
        for (node in nodes(root)) {
            val text = node.text.orEmpty()
            val description = node.contentDescription.orEmpty()
            val matches = needles.any { needle ->
                text.contains(needle, ignoreCase = true) || description.contains(needle, ignoreCase = true)
            }
            if (!matches) continue
            val target = clickableAncestor(node) ?: node
            if (target.click()) return true
        }
        return false
    }

    private fun findEditable(root: UiNode): UiNode? =
        nodes(root).firstOrNull { node ->
            node.editable && (node.className?.contains("EditText") == true || node.editable)
        }

    private fun clickableAncestor(node: UiNode): UiNode? {
        var current: UiNode? = node
        var depth = 0
        while (current != null && depth < MAX_DEPTH) {
            if (current.clickable) return current
            current = current.parent()
            depth++
        }
        return null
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

    private companion object {
        const val FULL_ATTEMPTS = 3
        const val MAX_NODES = 256
        const val MAX_DEPTH = 24
        val DEBUG_TEXTS = listOf("DEBUG&LOG", "DEBUG & LOG", "DEBUG")
        val SHELL_TEXTS = listOf("Adb Shell", "ADB Shell", "adb shell")
        val START_TEXTS = listOf("START", "Start")
    }
}
