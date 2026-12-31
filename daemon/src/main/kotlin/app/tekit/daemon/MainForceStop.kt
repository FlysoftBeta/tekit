package app.tekit.daemon

/** A system ActivityManager force-stop record for Main in user 0. */
internal data class MainForceStop(val timestampMs: Long, val appUid: Int) {
    companion object {
        private val ENTRY = Regex(
            """\s*(\d+)\.(\d{3,6})\s+(?:1000|system)\s+\d+\s+\d+\s+[A-Z]\s+ActivityManager\s*:\s*""" +
                """Force stopping app\.tekit appid=(\d+) user=0: .+""",
        )

        fun parse(line: String, listenStartedAtMs: Long): MainForceStop? {
            val entry = ENTRY.matchEntire(line) ?: return null
            val (seconds, fraction, uid) = entry.destructured
            val timestamp = (seconds.toLongOrNull() ?: return null) * 1_000 + fraction.take(3).toInt()
            if (timestamp < listenStartedAtMs) return null
            return MainForceStop(timestamp, uid.toIntOrNull() ?: return null)
        }
    }
}
