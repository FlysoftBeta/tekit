package app.tekit.daemon.core.deploy

import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.DeployStatus

/**
 * The decisions of every write to `state/deploy.json`, as functions of the record the writer just
 * read under the deployment lock. A writer acts for one installer run, named by its deploy id; a
 * record that carries another id belongs to a run that replaced it, and nothing writes over it.
 */
internal object DeployTransitions {
    /** The record to write after moving run [deployId] from one of [from] to [phase], or null. */
    fun advance(
        current: DeployRecord?,
        deployId: String,
        from: Set<DeployPhase>,
        phase: DeployPhase,
        detail: String?,
        now: Long,
    ): DeployRecord? =
        if (current == null || current.deployId != deployId || current.status.phase !in from) {
            null
        } else {
            current.copy(status = DeployStatus(phase, detail, now))
        }

    /**
     * The record to write when run [deployId] failed in one of [from] (any phase when null), or
     * null when it must stay as it is. A missing record gets a failed one: the installer reads the
     * failure from it.
     */
    fun fail(
        current: DeployRecord?,
        deployId: String,
        from: Set<DeployPhase>?,
        detail: String,
        now: Long,
    ): DeployRecord? {
        val status = DeployStatus(DeployPhase.FAILED, detail, now)
        return when {
            current == null -> DeployRecord(deployId = deployId, deploy = null, status = status)
            current.deployId != deployId -> null
            from != null && current.status.phase !in from -> null
            else -> current.copy(status = status)
        }
    }

    /** What the App's handover confirmation does to the record. */
    sealed interface Completion {
        /** The input is already cleared. */
        data object AlreadyComplete : Completion

        data class Write(val record: DeployRecord) : Completion

        data class Rejected(val phase: DeployPhase) : Completion
    }

    fun complete(current: DeployRecord, now: Long): Completion = when {
        current.deploy == null && current.status.phase == DeployPhase.COMPLETE -> Completion.AlreadyComplete
        current.status.phase == DeployPhase.APP_INSTALLED || current.status.phase == DeployPhase.COMPLETE ->
            Completion.Write(
                current.copy(deploy = null, status = DeployStatus(DeployPhase.COMPLETE, null, now)),
            )
        else -> Completion.Rejected(current.status.phase)
    }

    /**
     * The record to write when tekadbd adopts the installer's [seed], or null when the record
     * already is that run's (an earlier adoption crashed before removing the seed): the run's
     * progress must not be reset.
     */
    fun adopt(current: DeployRecord?, seed: DeployRecord): DeployRecord? =
        if (current?.deployId == seed.deployId) null else seed
}
