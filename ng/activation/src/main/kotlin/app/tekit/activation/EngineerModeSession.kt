package app.tekit.activation

import java.util.concurrent.TimeUnit

/** Outcome of one engineering-mode Adb shell command. */
data class CommandResult(
    val command: String,
    /** Text and content descriptions of the page as it was read after the command. */
    val output: String,
    /** True only when the command was started and `id/start_btn1` returned to `START`. */
    val completed: Boolean,
    /** Why the command did not complete; null on success. */
    val failure: String? = null,
)

/**
 * One Adb shell command on the vendor engineering-mode page.
 *
 * [open] drives from any page to the command input (`DEBUG&LOG` tab, then the `Adb shell` row);
 * [run] ends a running command, enters the command text, starts it and waits for the button to
 * return to `START`; [CommandResult.output] is the page text read back afterwards. A page that
 * never appears or a command that never finishes is reported as `false`/`completed = false`, not
 * as an exception.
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

    /** Runs [command] on the page [open] reached; does not press Home. */
    fun run(command: String): CommandResult {
        val source = windowSource
            ?: return CommandResult(command, "", false, "the session is closed")
        val deadline = deadline()
        var page = commandPage(source)
            ?: return CommandResult(
                command,
                "",
                false,
                "the Adb shell command page is not visible; call open() first",
            )
        if (EngineerModeNodes.running(page.button)) {
            if (!EngineerModeNodes.activate(source, page.button)) {
                return CommandResult(command, capture(source), false, "could not stop the running command")
            }
            page = awaitIdle(source, deadline)
                ?: return CommandResult(command, capture(source), false, "the running command did not finish")
        }
        if (!EngineerModeNodes.setTextVerified(page.field, command)) {
            return CommandResult(command, capture(source), false, "the command text could not be entered")
        }
        page = commandPage(source)
            ?: return CommandResult(command, capture(source), false, "the Adb shell command page disappeared")
        if (!EngineerModeNodes.activate(source, page.button)) {
            return CommandResult(command, capture(source), false, "could not start the command")
        }
        // The page needs a frame to flip to END; reading START before that is not a finished command.
        pause(deadline)
        if (awaitIdle(source, deadline) == null) {
            return CommandResult(
                command,
                capture(source),
                false,
                "the command did not finish within $timeoutMs ms",
            )
        }
        return CommandResult(command, capture(source), true)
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

    /** Reads the page until the button reads `START` again. */
    private fun awaitIdle(source: WindowSource, deadline: Long): CommandPage? {
        while (true) {
            val page = commandPage(source)
            if (page != null && EngineerModeNodes.idle(page.button)) return page
            if (expired(deadline)) return null
            pause(deadline)
        }
    }

    /** The command page has no output view id, so the whole page text is the output. */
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

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val POLL_MS = 200L
    }
}
