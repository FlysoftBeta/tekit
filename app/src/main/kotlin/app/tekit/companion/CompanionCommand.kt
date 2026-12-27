package app.tekit.companion

import app.tekit.protocol.Endpoints

/** Builds the one manual engineering-mode command that starts the waiting companion daemon. */
internal object CompanionCommand {
    const val SCRIPT_NAME = "companion.sh"

    fun script(sourceDir: String, companionUserId: Int): String {
        require(sourceDir.isNotBlank()) { "the App APK source directory is blank" }
        val quoted = "'${sourceDir.replace("'", "'\\''")}'"
        return """
            #!/system/bin/sh
            CLASSPATH=$quoted
            export CLASSPATH
            exec /system/bin/app_process /system/bin --nice-name=${Endpoints.DAEMON_NICE_NAME} app.tekit.daemon.DaemonMain hydrate --companion-user $companionUserId --replace
        """.trimIndent() + "\n"
    }

    fun command(scriptPath: String): String = "/system/bin/sh $scriptPath"
}
