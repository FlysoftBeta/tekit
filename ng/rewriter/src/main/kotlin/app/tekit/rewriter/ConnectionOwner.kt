package app.tekit.rewriter

/**
 * Resolves the application that owns a local connection. The VPN/App supplies the implementation
 * because only it has an Android `Context`; the rewriter only needs `uid -> name` for mihomo's
 * `PROCESS-NAME` matching and never holds platform objects itself.
 */
fun interface OwnerResolver {
    /** The package or shared-user name for [uid], or null when it is unknown. */
    fun ownerName(uid: Int): String?
}
