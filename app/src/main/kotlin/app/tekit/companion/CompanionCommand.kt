package app.tekit.companion

import app.tekit.protocol.Endpoints

/**
 * Builds the two manual engineering-mode commands of Companion activation.
 *
 * Stage one runs in the managed profile's engineering-mode process: it asks Companion for the
 * second stage and then opens the engineering mode in the main user. Stage two runs in that
 * main-user process, under system app ID 1000, and starts the waiting hydrate daemon.
 */
internal object CompanionCommand {
    const val SCRIPT_NAME = "companion.sh"
    const val ACTIVATION_SCRIPT_NAME = "activate.sh"
    const val TOKEN_FILE_NAME = "stage.token"
    const val READY_FILE_NAME = "stage2.ready"

    fun stageOne(companionUserId: Int, readyPath: String, token: String): String {
        require(companionUserId > 0) { "the Companion user id is not positive" }
        require(readyPath.isNotBlank()) { "the ready marker path is blank" }
        require(token.isNotEmpty() && token.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            "the stage token is not a word"
        }
        val quotedReady = shellQuote(readyPath)
        return """
            #!/system/bin/sh
            am broadcast --include-stopped-packages --user $companionUserId -n ${Endpoints.COMPANION_STAGE2_RECEIVER} -a ${Endpoints.COMPANION_STAGE2_ACTION} --es ${Endpoints.EXTRA_COMPANION_STAGE2_TOKEN} $token >/dev/null 2>&1
            i=0
            while [ "${'$'}i" -lt 100 ]; do
              [ "${'$'}(cat $quotedReady 2>/dev/null)" = "$token" ] && break
              sleep 0.2
              i=${'$'}((i+1))
            done
            am start --user ${Endpoints.USER_ID} -n ${Endpoints.ENGINEER_MODE_PACKAGE}/${Endpoints.ENGINEER_MODE_ACTIVITY} >/dev/null 2>&1
        """.trimIndent() + "\n"
    }

    fun stageTwo(sourceDir: String, companionUserId: Int): String {
        require(sourceDir.isNotBlank()) { "the App APK source directory is blank" }
        require(companionUserId > 0) { "the Companion user id is not positive" }
        val quoted = shellQuote(sourceDir)
        return """
            #!/system/bin/sh
            CLASSPATH=$quoted
            export CLASSPATH
            exec /system/bin/app_process /system/bin --nice-name=${Endpoints.DAEMON_NICE_NAME} app.tekit.daemon.DaemonMain hydrate --companion-user $companionUserId --replace
        """.trimIndent() + "\n"
    }

    fun command(scriptPath: String): String = "/system/bin/sh $scriptPath"

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"
}
