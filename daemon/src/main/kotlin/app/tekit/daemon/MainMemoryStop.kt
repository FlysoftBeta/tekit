package app.tekit.daemon

/** Correlates live, UID-bearing logcat records from the C8's reclaim and cleanup paths. */
internal class MainMemoryStop(private val listenStartedAtMs: Long) {
    enum class Cause { LMK, LAUNCHER_CLEANUP }
    data class Stop(val timestampMs: Long, val appUid: Int, val cause: Cause?, val launcherUid: Int? = null)
    private data class Kill(val timestampMs: Long, val appUid: Int)
    private data class LauncherCleanup(val timestampMs: Long, val uid: Int, val pid: String)

    private var kill: Kill? = null
    private var cleanup: LauncherCleanup? = null

    fun accept(line: String): Stop? {
        val entry = ENTRY.matchEntire(line) ?: return null
        val (seconds, fraction, uid, pid, tag, text) = entry.destructured
        val timestamp = (seconds.toLongOrNull() ?: return null) * 1_000 + fraction.take(3).toInt()
        if (timestamp < listenStartedAtMs) return null

        if ((uid == "0" || uid == "root") && tag in LMK_TAGS) {
            val victim = KILL.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            kill = Kill(timestamp, victim)
            return null
        }
        if (tag == "Iflytek_lzchen3" && CLEANUP.matches(text)) {
            cleanup = LauncherCleanup(timestamp, uid.toIntOrNull() ?: return null, pid)
            return null
        }
        if ((uid != "1000" && uid != "system") || tag != "ActivityManager") return null
        val stop = STOP.matchEntire(text) ?: return null
        val (appUid, reason) = stop.destructured
        val packageUid = appUid.toIntOrNull() ?: return null
        val lmk = kill
        val launcher = cleanup
        kill = null
        cleanup = null
        if (lmk != null && lmk.appUid == packageUid &&
            timestamp - lmk.timestampMs in 0..PAIR_WINDOW_MS && reason == "from pid $pid"
        ) return Stop(timestamp, packageUid, Cause.LMK)
        if (launcher != null && timestamp - launcher.timestampMs in 0..PAIR_WINDOW_MS &&
            reason == "from pid ${launcher.pid}"
        ) return Stop(timestamp, packageUid, Cause.LAUNCHER_CLEANUP, launcher.uid)
        return Stop(timestamp, packageUid, cause = null)
    }

    private companion object {
        const val PAIR_WINDOW_MS = 100L
        val LMK_TAGS = setOf("lowmemorykiller", "lmkd")
        val ENTRY = Regex("""\s*(\d+)\.(\d{3,6})\s+(\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+(\S+)\s*:\s*(.*)""")
        val KILL = Regex("""^Kill 'app\.tekit' \(\d+\), uid (\d+), oom_adj -?\d+\b""")
        val CLEANUP = Regex("""auto clean apk pkg=\s*app\.tekit""")
        val STOP = Regex("""Force stopping app\.tekit appid=(\d+) user=0: (.+)""")
    }
}
