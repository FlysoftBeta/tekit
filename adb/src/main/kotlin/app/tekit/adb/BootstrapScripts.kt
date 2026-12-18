package app.tekit.adb

import app.tekit.protocol.Endpoints

/**
 * Shared-storage channel between the shell bootstrap (uid 2000), the engineering-mode page (uid
 * 1000) and the App's own processes. Scripts, results and diagnostics live under `/sdcard/tekit`;
 * the APK and appConfig stay in the bootstrap APK directory.
 */
internal object BootstrapChannel {
    const val DIR = "/sdcard/tekit"
    const val PROFILE_SCRIPT = "$DIR/profile.sh"
    const val PROFILE_STATUS = "$DIR/profile.status"
    const val PROFILE_STARTED = "$DIR/profile.started"
    const val PROFILE_LOG = "$DIR/profile.log"
    const val PROFILE_RESULT = "$DIR/profile.result"

    /** The one command submitted on the page for the profile script. */
    const val PROFILE_COMMAND = "/system/bin/sh $PROFILE_SCRIPT"

    /** Outputs of an earlier run removed before a new run; the script itself is overwritten. */
    val STALE_OUTPUTS = listOf(
        PROFILE_STATUS,
        PROFILE_STARTED,
        PROFILE_LOG,
        PROFILE_RESULT,
    )
}

/** The profile setup script waits this long for the one-shot helper before it reports timeout. */
internal const val PROFILE_SETUP_WAIT_SECONDS = 120

/** The bootstrap timeout for the profile status file; it exceeds the script's own wait. */
internal const val PROFILE_RESULT_TIMEOUT_MS = (PROFILE_SETUP_WAIT_SECONDS + 30) * 1000L

/**
 * The one-shot profile helper command, run by uid 1000 from the pushed APK. The page splits on
 * whitespace, so the pushed APK path must stay one token. The helper reads the main user's system
 * package facts itself and applies the App's packaged package policy.
 */
internal fun profileSetupCommand(
    apkPath: String,
    resultPath: String = BootstrapChannel.PROFILE_RESULT,
): String {
    requireToken("the pushed APK path", apkPath)
    requireToken("the profile result path", resultPath)
    return "/system/bin/env CLASSPATH=$apkPath /system/bin/app_process /system/bin " +
        "app.tekit.daemon.ProfileSetupMain --result $resultPath"
}

/**
 * The profile script starts the helper, waits at most [PROFILE_SETUP_WAIT_SECONDS] for it to exit
 * and writes `rc=... timeout=...`. A zero exit without a result file is reported as `rc=1`.
 */
internal fun profileScript(apkPath: String): String {
    val launch = profileSetupCommand(apkPath)
    return buildString {
        appendLine("#!/system/bin/sh")
        appendLine("exec >${BootstrapChannel.PROFILE_LOG} 2>&1")
        appendLine("echo started > ${BootstrapChannel.PROFILE_STARTED}")
        appendLine("rm -f ${BootstrapChannel.PROFILE_RESULT} ${BootstrapChannel.PROFILE_STATUS}")
        appendLine("$launch &")
        appendLine("pid=$!")
        appendLine("remaining=$PROFILE_SETUP_WAIT_SECONDS")
        appendLine("while [ \"\$remaining\" -gt 0 ]; do")
        appendLine("  if ! kill -0 \"\$pid\" 2>/dev/null; then")
        appendLine("    wait \"\$pid\"")
        appendLine("    rc=\$?")
        appendLine(
            "    if [ ! -s ${BootstrapChannel.PROFILE_RESULT} ] && [ \"\$rc\" -eq 0 ]; " +
                "then rc=1; fi",
        )
        appendLine("    echo \"rc=\$rc timeout=no\" > ${BootstrapChannel.PROFILE_STATUS}")
        appendLine("    exit 0")
        appendLine("  fi")
        appendLine("  sleep 1")
        appendLine("  remaining=\$((remaining - 1))")
        appendLine("done")
        appendLine("kill \"\$pid\" 2>/dev/null")
        appendLine("echo \"rc=124 timeout=yes\" > ${BootstrapChannel.PROFILE_STATUS}")
    }
}

internal data class ProfileScriptStatus(val rc: Int, val timeout: Boolean)

private val SCRIPT_RC = Regex("""\brc=(-?\d+)""")
private val PROFILE_TIMEOUT = Regex("""\btimeout=(yes|no)""")
private val PROFILE_USER_ID = Regex("""\buserId=(\d+)""")

/** Parses the profile status line `rc=<n> timeout=yes|no`. */
internal fun parseProfileScriptStatus(text: String): ProfileScriptStatus? {
    val rc = SCRIPT_RC.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
    val timeout = PROFILE_TIMEOUT.find(text)?.groupValues?.getOrNull(1) ?: return null
    return ProfileScriptStatus(rc, timeout == "yes")
}

/** Reads the successful profile result `userId=<id>`; only a non-main user id is accepted. */
internal fun parseProfileUserId(text: String): Int? {
    val userId = PROFILE_USER_ID.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
    return userId.takeIf { it in 1..Endpoints.MAX_USER_ID }
}

/** The whitespace-separated process ids printed by `pidof`. */
internal fun parsePids(text: String): List<Int> = text
    .split(WHITESPACE)
    .mapNotNull { it.toIntOrNull() }

/** Rejects a blank or whitespace-containing token that the page would split into several. */
internal fun requireToken(what: String, value: String): String {
    require(value.isNotBlank()) { "$what is blank" }
    require(value.none { it.isWhitespace() }) { "$what contains whitespace" }
    return value
}

/** Accepts the main user or any valid profile user id. */
internal fun requireValidUserId(userId: Int): Int {
    require(userId in Endpoints.USER_ID..Endpoints.MAX_USER_ID) {
        "the user id $userId is outside ${Endpoints.USER_ID}..${Endpoints.MAX_USER_ID}"
    }
    return userId
}

private val WHITESPACE = Regex("""\s+""")
