package app.tekit.companion

import app.tekit.client.DaemonCommand

/**
 * Builds the single manual engineering-mode command of Companion activation.
 *
 * The same command is pasted twice: in the managed profile the `--jump-engineermode` process
 * opens the main user's engineering mode, and in the main user the command replaces a live
 * holder and starts the daemon, which opens Companion in its profile.
 */
internal object CompanionCommand {
    fun command(sourceDir: String): String = DaemonCommand.companion(sourceDir)
}
