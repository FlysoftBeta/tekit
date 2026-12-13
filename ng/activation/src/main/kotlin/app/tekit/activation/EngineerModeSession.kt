package app.tekit.activation

import java.util.concurrent.TimeUnit

/** Outcome of one submission to the engineering-mode Adb shell page. */
data class SubmitResult(
    val command: String,
    /** Text and content descriptions of the page as it was read after the submission. */
    val pageText: String,
    /** True when the command was entered and the start button was pressed. */
    val submitted: Boolean,
    /** Why the command was not submitted; null on success. */
    val failure: String? = null,
)

/**
 * One submission to the vendor engineering-mode Adb shell page.
 *
 * [open] drives from any page to the command input (`DEBUG&LOG` tab, then the `Adb shell` row);
 * [submit] resets a page whose button is stuck on `END` with `CLEAR DATA`, enters the command and
 * presses the start button. It does not wait for the command: the page's `start_btn1` does not
 * return to `START`, so completion is observed outside the UI (the bootstrap polls the files its
 * script writes).
 *
 * The page is not a shell: it splits arguments on whitespace, does not expand `$VAR` and treats
 * `;` literally. [submit] therefore only ever receives one short executable plus arguments, never a
 * compound command. The page reports output in a `Command result:` area instead of returning it.
 *
 * The session never presses Home: leaving the page is the caller's decision, [pressHome] is
 * exposed for it, and [close] only drops the window source. All calls block and must run on the
 * thread that owns [source] (a `UiAutomation` connection is bound to one thread).
 */
class EngineerModeSession(
    source: WindowSource,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : AutoCloseable {
    private var windowSource: WindowSource? = source

    /** Drives to the Adb shell command page; false when it does not appear within [timeoutMs]. */
    fun open(): Boolean {
        val source = windowSource ?: return false
        val deadline = deadline()
        while (true) {
            val window = source.window()
            if (window != null) {
                val all = EngineerModeNodes.all(window)
                if (EngineerModeNodes.findField(all) != null) return true
                val row = EngineerModeNodes.findRow(all)
                if (row != null) {
                    EngineerModeNodes.activate(source, row)
                } else {
                    EngineerModeNodes.activate(source, EngineerModeNodes.findTab(all))
                }
            }
            if (expired(deadline)) return false
            pause(deadline)
        }
    }

    /**
     * Submits [command] on the page [open] reached and returns without waiting for its result.
     *
     * An `END` button means the previous command never returned to `START`; `CLEAR DATA` resets the
     * page. When that does not bring the button back to `START`, the submission fails instead of
     * polling.
     */
    fun submit(command: String): SubmitResult {
        val source = windowSource
            ?: return SubmitResult(command, "", false, "the session is closed")
        var page = commandPage(source)
            ?: return SubmitResult(
                command,
                capture(source),
                false,
                "the Adb shell command page is not visible; call open() first",
            )
        var pressedClearData = false
        if (EngineerModeNodes.running(page.button)) {
            val window = source.window()
                ?: return SubmitResult(command, "", false, "the Adb shell command page disappeared")
            val clear = EngineerModeNodes.findClearData(EngineerModeNodes.all(window))
            if (clear == null) {
                return SubmitResult(
                    command,
                    capture(source),
                    false,
                    "start_btn1 is END and the page has no $CLEAR_DATA button; the previous " +
                        "command never returned to START",
                )
            }
            EngineerModeNodes.activate(source, clear)
            pressedClearData = true
            pauseOneFrame()
            page = commandPage(source)
                ?: return SubmitResult(
                    command,
                    capture(source),
                    false,
                    "the Adb shell command page disappeared after pressing $CLEAR_DATA",
                )
        }
        if (!EngineerModeNodes.idle(page.button)) {
            val reset = if (pressedClearData) " after $CLEAR_DATA" else ""
            return SubmitResult(
                command,
                capture(source),
                false,
                "start_btn1 reads \"${page.button.text ?: "(no label)"}\" instead of " +
                    "START$reset; the page cannot submit a command",
            )
        }
        if (!EngineerModeNodes.setTextVerified(page.field, command)) {
            return SubmitResult(
                command,
                capture(source),
                false,
                "the command text could not be entered",
            )
        }
        page = commandPage(source)
            ?: return SubmitResult(
                command,
                capture(source),
                false,
                "the Adb shell command page disappeared",
            )
        if (!EngineerModeNodes.activate(source, page.button)) {
            return SubmitResult(command, capture(source), false, "could not start the command")
        }
        // The page needs a frame to show the submitted command; the caller must not read it earlier.
        pauseOneFrame()
        return SubmitResult(command, capture(source), true)
    }

    /** Leaves the engineering-mode page; the session stays usable for another [open]. */
    fun pressHome(): Boolean = windowSource?.pressHome() == true

    /** Drops the window source; pressing Home is the caller's decision ([pressHome]). */
    override fun close() {
        windowSource = null
    }

    private class CommandPage(val field: UiNode, val button: UiNode)

    private fun commandPage(source: WindowSource): CommandPage? {
        val window = source.window() ?: return null
        val all = EngineerModeNodes.all(window)
        val field = EngineerModeNodes.findField(all) ?: return null
        val button = EngineerModeNodes.findButton(all) ?: return null
        return CommandPage(field, button)
    }

    /** The command page has no output view id, so the whole page text is its result area. */
    private fun capture(source: WindowSource): String {
        val window = source.window() ?: return ""
        return EngineerModeNodes.all(window)
            .flatMap { node -> listOfNotNull(node.text, node.contentDescription) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun deadline(): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)

    private fun expired(deadline: Long): Boolean = System.nanoTime() - deadline >= 0

    /** Sleeps for one poll, never past [deadline]. */
    private fun pause(deadline: Long) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return
        val wait = TimeUnit.NANOSECONDS.toMillis(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_MS)))
        try {
            Thread.sleep(wait.coerceAtLeast(1))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("interrupted while waiting for the engineering-mode page", interrupted)
        }
    }

    /** Lets the page apply one click before the tree is read again. */
    private fun pauseOneFrame() {
        try {
            Thread.sleep(FRAME_MS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("interrupted while submitting an engineering-mode command", interrupted)
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val POLL_MS = 200L
        const val FRAME_MS = 50L
        const val CLEAR_DATA = EngineerModeNodes.CLEAR_DATA_LABEL
    }
}
