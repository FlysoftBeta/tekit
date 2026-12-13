package app.tekit.activation

/** Steps of the fixed engineering-mode script. */
enum class Step {
    OPENING,
    DEBUG_LOG,
    ADB_SHELL,
    COMMAND,
    DONE,
    FAILED,
}

/**
 * Drives the vendor engineering-mode screens for one command:
 * `OPENING -> DEBUG_LOG -> ADB_SHELL -> COMMAND -> DONE/FAILED`.
 *
 * The caller opens the engineering-mode activity, polls [tick] at its own interval and applies its
 * own deadline. Lookups and actions live in [EngineerModeNodes], shared with [EngineerModeSession].
 * A click or tap returning true is not evidence that the page changed: every step re-reads the tree
 * and corrects a transition that did not happen.
 */
class EngineerModeAutomator(
    private val source: WindowSource,
    private val command: String,
) {
    var step: Step = Step.OPENING
        private set

    /** Why the script stopped in [Step.FAILED]; null otherwise. */
    var failure: String? = null
        private set

    fun tick(): Step {
        if (step == Step.DONE || step == Step.FAILED) return step
        val window = source.window() ?: return step
        val all = EngineerModeNodes.all(window)
        when (step) {
            Step.OPENING -> when {
                EngineerModeNodes.findField(all) != null -> step = Step.ADB_SHELL
                EngineerModeNodes.findRow(all) != null -> step = Step.DEBUG_LOG
                else -> activate(EngineerModeNodes.findTab(all))
            }
            Step.DEBUG_LOG -> when {
                EngineerModeNodes.findField(all) != null -> step = Step.ADB_SHELL
                activate(EngineerModeNodes.findRow(all)) -> step = Step.ADB_SHELL
                else -> activate(EngineerModeNodes.findTab(all))
            }
            Step.ADB_SHELL -> {
                val field = EngineerModeNodes.findField(all)
                val button = EngineerModeNodes.findButton(all)
                when {
                    field == null -> activate(EngineerModeNodes.findRow(all))
                    EngineerModeNodes.running(button) -> activate(button)
                    EngineerModeNodes.setTextVerified(field, command) -> step = Step.COMMAND
                    else -> Unit
                }
            }
            Step.COMMAND -> {
                val button = EngineerModeNodes.findButton(all)
                when {
                    button == null -> if (EngineerModeNodes.findRow(all) != null) step = Step.DEBUG_LOG
                    EngineerModeNodes.running(button) -> {
                        activate(button)
                        step = Step.ADB_SHELL
                    }
                    activate(button) -> {
                        if (source.pressHome()) {
                            step = Step.DONE
                        } else {
                            fail("could not leave the engineering-mode screen")
                        }
                    }
                    else -> Unit
                }
            }
            Step.DONE, Step.FAILED -> Unit
        }
        return step
    }

    private fun activate(node: UiNode?): Boolean = EngineerModeNodes.activate(source, node)

    private fun fail(reason: String) {
        failure = reason
        step = Step.FAILED
    }
}
