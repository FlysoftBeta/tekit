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
 * Drives the vendor engineering-mode UI from the vendor dumps (`ui-debug-log.xml`,
 * `ui-debug-log-2.xml`):
 *
 * - tabs TELEPHONY / DEBUG&LOG / CONNECTIVITY / HARDWARE, the label sits in a clickable
 *   `ActionBar$Tab`;
 * - DEBUG&LOG content contains the `Adb shell` row, which is a non-clickable TextView inside a
 *   non-clickable LinearLayout/ListView; it has to be activated by injecting a tap at its bounds;
 * - the Adb shell page is identified by `com.sprd.engineermode:id/adb_shell_cmd1` (first command
 *   EditText) and `com.sprd.engineermode:id/start_btn1` (first START button). The same button reads
 *   END while its command runs; it is pressed first so the page returns to START before the
 *   command is entered again.
 *
 * A step only advances when the *structure* of the next page is visible; a click or injected tap
 * returning true is not enough (the tap can be swallowed and the tab can be restored, which leaves
 * the automator waiting on the wrong page).
 *
 * The caller polls [tick] with its own interval and deadline and starts the engineering-mode
 * activity itself; this class only reads the active window through [RootSource].
 */
class EngineerModeAutomator(
    private val source: RootSource,
    private val command: String,
) {
    private var step = ActivationStep.IDLE

    /** True after the tab was clicked in the no-selection-metadata fallback. */
    private var tabClicked = false

    val currentStep: ActivationStep
        get() = step

    fun start(): ActivationProgress {
        step = ActivationStep.OPENING_ENGINEER_MODE
        tabClicked = false
        return ActivationProgress(step)
    }

    fun fail(message: String): ActivationProgress {
        step = ActivationStep.FAILED
        return ActivationProgress(step, message)
    }

    /** Advances the state machine based on the page that is actually visible. */
    fun tick(): ActivationProgress {
        if (step == ActivationStep.IDLE) return start()
        if (step == ActivationStep.DONE || step == ActivationStep.FAILED) {
            return ActivationProgress(step)
        }
        val root = source.activeRoot()
            ?: return ActivationProgress(step, "waiting for the engineering-mode window")
        return when (step) {
            ActivationStep.OPENING_ENGINEER_MODE -> {
                when {
                    findCommandField(root) != null -> advance(ActivationStep.ADB_SHELL)
                    debugTabState(root) == true && findShellRow(root) != null -> advance(ActivationStep.DEBUG_LOG)
                    debugTabState(root) == false -> selectDebugTab(root, "selecting the DEBUG&LOG tab")
                    findShellRow(root) != null -> {
                        if (tabClicked) {
                            advance(ActivationStep.DEBUG_LOG)
                        } else {
                            tabClicked = true
                            selectDebugTab(root, "selecting the DEBUG&LOG tab")
                        }
                    }
                    else -> selectDebugTab(root, "waiting for the DEBUG&LOG tab")
                }
            }
            ActivationStep.DEBUG_LOG -> when {
                findCommandField(root) != null || findCommandButton(root) != null -> {
                    advance(ActivationStep.ADB_SHELL)
                }
                debugTabState(root) == false -> selectDebugTab(root, "selecting the DEBUG&LOG tab")
                else -> openShellPage(root)
            }
            ActivationStep.ADB_SHELL -> {
                val field = findCommandField(root)
                val button = findCommandButton(root)
                when {
                    field == null -> openShellPage(root)
                    // A command left running by an earlier activation shows END; entering the
                    // command into the field while it runs would make the next press end it.
                    button != null && commandRunning(button) -> endRunningCommand(button)
                    setTextVerified(field, command) -> advance(ActivationStep.COMMAND)
                    else -> ActivationProgress(step, "waiting for the command text readback")
                }
            }
            ActivationStep.COMMAND -> {
                val button = findCommandButton(root)
                when {
                    button != null && commandRunning(button) -> {
                        // The field was edited while the command kept running; end it and enter
                        // the command again, since ending can clear the field.
                        step = ActivationStep.ADB_SHELL
                        endRunningCommand(button)
                    }
                    button != null && activateNode(button) -> {
                        if (source.pressHome()) advance(ActivationStep.DONE) else fail("could not leave the engineering-mode UI")
                    }
                    findShellRow(root) != null -> openShellPage(root)
                    else -> ActivationProgress(step, "waiting for the START button")
                }
            }
            else -> ActivationProgress(step)
        }
    }

    private fun selectDebugTab(root: UiNode, message: String): ActivationProgress {
        clickDebugTab(root)
        return ActivationProgress(step, message)
    }

    /** Keeps tapping the Adb shell row (or its tab) until the Adb shell page is visible. */
    private fun openShellPage(root: UiNode): ActivationProgress {
        val row = findShellRow(root)
        if (row != null && activateNode(row)) {
            return ActivationProgress(step, "opening the Adb shell page")
        }
        if (clickDebugTab(root)) {
            return ActivationProgress(step, "opening the DEBUG&LOG tab")
        }
        return ActivationProgress(step, "waiting for the Adb shell row")
    }

    private fun advance(next: ActivationStep): ActivationProgress {
        step = next
        tabClicked = false
        return ActivationProgress(step)
    }

    private fun clickDebugTab(root: UiNode): Boolean {
        val tab = nodes(root).firstOrNull { node -> nodeLabels(node).any { it == DEBUG_LOG_TAB } }
        return activateNode(tab)
    }

    /**
     * Selected state of the DEBUG&LOG tab: true selected, false another known tab is selected,
     * null when the platform does not expose tab selection (then the row itself decides).
     */
    private fun debugTabState(root: UiNode): Boolean? {
        var anySelected = false
        var debugSelected: Boolean? = null
        for (node in nodes(root)) {
            val labels = nodeLabels(node)
            val isDebug = labels.any { it == DEBUG_LOG_TAB }
            val isOther = labels.any { it in OTHER_TABS }
            if (!isDebug && !isOther) continue
            val selected = selectedWithAncestors(node)
            if (selected) anySelected = true
            if (isDebug) debugSelected = selected
        }
        return when {
            debugSelected == true -> true
            anySelected -> false
            else -> null
        }
    }

    private fun selectedWithAncestors(node: UiNode): Boolean {
        var current: UiNode? = node
        var depth = 0
        while (current != null && depth < MAX_TAB_ANCESTORS) {
            if (current.selected) return true
            current = current.parent()
            depth++
        }
        return false
    }

    private fun findShellRow(root: UiNode): UiNode? =
        nodes(root).firstOrNull { node -> nodeLabels(node).any { it == ADB_SHELL_ROW } }

    /** First command field; other rows belong to further commands. */
    private fun findCommandField(root: UiNode): UiNode? {
        val editables = nodes(root).filter { it.editable }.toList()
        return editables.firstOrNull { it.viewId?.endsWith(COMMAND_FIELD_ID) == true }
            ?: editables.firstOrNull()
    }

    /**
     * First command row's START/END toggle. The label switches to END while its command runs; the
     * resource id stays the same.
     */
    private fun findCommandButton(root: UiNode): UiNode? {
        val all = nodes(root).toList()
        all.firstOrNull { it.viewId?.endsWith(START_BUTTON_ID) == true }
            ?.let { return it }
        return all.firstOrNull { node -> nodeLabels(node).any { it == START_LABEL || it == END_LABEL } }
    }

    private fun commandRunning(button: UiNode): Boolean =
        nodeLabels(button).contains(END_LABEL)

    /** Presses END so the page returns to its idle state before the command is entered again. */
    private fun endRunningCommand(button: UiNode): ActivationProgress =
        if (activateNode(button)) {
            ActivationProgress(step, "ending the command that is still running")
        } else {
            ActivationProgress(step, "waiting for the END button to respond")
        }

    /** Clicks an element, otherwise injects a tap at its centre when it is not clickable. */
    private fun activateNode(node: UiNode?): Boolean {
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
        const val MAX_TAB_ANCESTORS = 3
        const val DEBUG_LOG_TAB = "debuglog"
        const val ADB_SHELL_ROW = "adbshell"
        const val START_LABEL = "start"
        const val END_LABEL = "end"
        const val COMMAND_FIELD_ID = "adb_shell_cmd1"
        const val START_BUTTON_ID = "start_btn1"
        val OTHER_TABS = setOf("telephony", "connectivity", "hardware")
    }
}
