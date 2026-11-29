package app.tekit.mitm

/**
 * Relay for requests the MITM would otherwise forward to the origin. Returns null only when no
 * boot network is present (caller forwards directly). Once a boot network was detected a failure
 * must be reported as a response (e.g. 502), never as null.
 */
fun interface MitmRelay {
    fun relay(method: String, url: String, headers: List<Pair<String, String>>, body: ByteArray?): MitmResponse?
}
