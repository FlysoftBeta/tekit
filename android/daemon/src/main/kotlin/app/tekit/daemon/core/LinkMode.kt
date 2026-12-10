package app.tekit.daemon.core

import app.tekit.daemon.core.rootd.RootdLink
import kotlinx.coroutines.Job

/**
 * Whether [RootdLink] may make a link, with the background keeper that belongs to the mode. Every
 * transition is pure: it returns the next mode and the keeper the caller must stop, so the owner
 * only applies it under its own lock.
 */
internal sealed interface LinkMode {
    /** The result of a transition: the mode that follows and the keeper to cancel, if any. */
    class Change(val next: LinkMode, val stop: Job? = null)

    /** Connects on demand; a non-null [keeper] also keeps a link up in the background. */
    class Open(val keeper: Job? = null) : LinkMode

    /**
     * Another teksystemd instance is taking over; no link is made until [resume]. [keep] remembers
     * that a background keeper is wanted again by then.
     */
    class Suspended(val keep: Boolean) : LinkMode

    /** tekit is being removed; no link is ever made again. */
    data object Closed : LinkMode

    /** Wants a background keeper; [launch] starts one when none is running. */
    fun keepAlive(launch: () -> Job): Change = when (this) {
        is Open -> Change(if (keeper?.isActive == true) this else Open(launch()))
        is Suspended -> Change(Suspended(keep = true))
        Closed -> Change(Closed)
    }

    fun suspend(): Change = when (this) {
        is Open -> Change(Suspended(keep = keeper != null), keeper)
        is Suspended -> Change(this)
        Closed -> Change(Closed)
    }

    /** Only a suspended link resumes; the keeper is launched again when one was wanted. */
    fun resume(launch: () -> Job): Change = when (this) {
        is Suspended -> Change(Open(if (keep) launch() else null))
        is Open, Closed -> Change(this)
    }

    fun close(): Change = when (this) {
        is Open -> Change(Closed, keeper)
        is Suspended, Closed -> Change(Closed)
    }
}
