package app.tekit.adb

import app.tekit.protocol.Endpoints

/**
 * Shared-storage channel between the shell bootstrap (uid 2000), the engineering-mode page (uid
 * 1000) and the App's own processes. Scripts, results and diagnostics live under `/sdcard/tekit`;
 * the APK and appConfig stay in the bootstrap APK directory.
 */
internal object BootstrapChannel {
    const val DIR = "/sdcard/tekit"
    const val ROW_SCRIPT = "$DIR/row.sh"
    const val ROW_STATUS = "$DIR/row.status"
    const val ROW_STARTED = "$DIR/row.started"
    const val ROW_LOG = "$DIR/row.log"
    const val ROW_CHECK = "$DIR/row-check.log"
    const val SYSTEM_PACKAGES = "$DIR/system-packages.txt"
    const val PROFILE_SCRIPT = "$DIR/profile.sh"
    const val PROFILE_STATUS = "$DIR/profile.status"
    const val PROFILE_STARTED = "$DIR/profile.started"
    const val PROFILE_LOG = "$DIR/profile.log"
    const val PROFILE_RESULT = "$DIR/profile.result"

    /** The one command submitted on the page for each script. */
    const val ROW_COMMAND = "/system/bin/sh $ROW_SCRIPT"
    const val PROFILE_COMMAND = "/system/bin/sh $PROFILE_SCRIPT"

    /** Outputs of an earlier run removed before a new run; the scripts themselves are overwritten. */
    val STALE_OUTPUTS = listOf(
        ROW_STATUS,
        ROW_STARTED,
        ROW_LOG,
        ROW_CHECK,
        SYSTEM_PACKAGES,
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

/** `ApplicationInfo.FLAG_SYSTEM`; updated system apps keep this flag too. */
internal const val SYSTEM_APPLICATION_FLAG = 0x00000001

/** One installed package and its `ApplicationInfo.flags`. */
internal data class InstalledPackage(val name: String, val flags: Int)

/** Selects the system packages that the managed-profile setup receives. */
internal object SystemPackages {
    /** System package names, sorted and deduplicated, with blank names dropped. */
    fun names(packages: List<InstalledPackage>): List<String> = packages.asSequence()
        .filter { it.flags and SYSTEM_APPLICATION_FLAG != 0 }
        .map { it.name }
        .filter { it.isNotBlank() }
        .distinct()
        .sorted()
        .toList()
}

/** The self-row script: update or insert the MDM row, then report `rc` and whether it is listed. */
internal fun rowScript(row: SelfRow): String = buildString {
    appendLine("#!/system/bin/sh")
    appendLine("exec >${BootstrapChannel.ROW_LOG} 2>&1")
    appendLine("echo started > ${BootstrapChannel.ROW_STARTED}")
    appendLine(SelfRowCommand.full(row))
    appendLine("rc=$?")
    appendLine("${SelfRowCommand.query()} > ${BootstrapChannel.ROW_CHECK} 2>&1")
    appendLine(
        "if grep -q ${Endpoints.APP_PACKAGE} ${BootstrapChannel.ROW_CHECK}; " +
            "then present=yes; else present=no; fi",
    )
    appendLine("echo \"rc=\$rc present=\$present\" > ${BootstrapChannel.ROW_STATUS}")
}

/**
 * The one-shot profile helper command, run by uid 1000 from the installed APK. The page splits on
 * whitespace, so the installed APK directory must stay one token.
 */
internal fun profileSetupCommand(
    sourceDir: String,
    packagesPath: String = BootstrapChannel.SYSTEM_PACKAGES,
    resultPath: String = BootstrapChannel.PROFILE_RESULT,
): String {
    requireToken("the App APK source directory", sourceDir)
    requireToken("the system-packages path", packagesPath)
    requireToken("the profile result path", resultPath)
    return "/system/bin/env CLASSPATH=$sourceDir /system/bin/app_process /system/bin " +
        "app.tekit.daemon.ProfileSetupMain --packages $packagesPath --result $resultPath"
}

/**
 * The profile script starts the helper, waits at most [PROFILE_SETUP_WAIT_SECONDS] for it to exit
 * and writes `rc=... timeout=...`. A zero exit without a result file is reported as `rc=1`.
 */
internal fun profileScript(sourceDir: String): String {
    val launch = profileSetupCommand(sourceDir)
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

internal data class RowScriptStatus(val rc: Int, val present: Boolean)

internal data class ProfileScriptStatus(val rc: Int, val timeout: Boolean)

private val SCRIPT_RC = Regex("""\brc=(-?\d+)""")
private val ROW_PRESENT = Regex("""\bpresent=(yes|no)""")
private val PROFILE_TIMEOUT = Regex("""\btimeout=(yes|no)""")
private val PROFILE_USER_ID = Regex("""\buserId=(\d+)""")

/** Parses the row status line `rc=<n> present=yes|no`. */
internal fun parseRowScriptStatus(text: String): RowScriptStatus? {
    val rc = SCRIPT_RC.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
    val present = ROW_PRESENT.find(text)?.groupValues?.getOrNull(1) ?: return null
    return RowScriptStatus(rc, present == "yes")
}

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
