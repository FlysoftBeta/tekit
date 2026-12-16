package app.tekit.daemon.profile

/**
 * The profile owner lookup result. [owner] is a flattened `ComponentName`; `null` with
 * [ownerKnown] true means the system answered that there is no owner. [ownerKnown] false means the
 * query failed and must never be read as "no owner".
 */
internal data class ProfileOwner(
    val ownerKnown: Boolean,
    val owner: String?,
)

/**
 * The pure part of the profile owner lookup: the fallback order and the interpretation of the App
 * bridge reply.
 *
 * The daemon first asks its own `DevicePolicyManager`. The vendor daemon domain may be denied the
 * `device_policy` service, so a failed local lookup falls back to the App's `DevicePolicyManager`
 * through the bridge provider. A local answer that succeeds with no owner is final; only a failed
 * local query consults the App. If both fail the result is unknown.
 */
internal object ProfileOwners {
    fun known(owner: String?): ProfileOwner =
        ProfileOwner(ownerKnown = true, owner = owner?.takeIf { it.isNotBlank() })

    fun unknown(): ProfileOwner = ProfileOwner(ownerKnown = false, owner = null)

    fun resolve(local: ProfileOwner, bridge: ProfileOwner): ProfileOwner =
        if (local.ownerKnown) local else bridge

    /**
     * The App provider reply has two independent facts: `ownerKnown` says whether the query
     * succeeded, and `owner` is absent when the successful query found no owner. A reply without
     * the known key is a failed query, never an empty owner.
     */
    fun fromBridgeReply(ownerKnown: Boolean?, owner: String?): ProfileOwner =
        if (ownerKnown == true) known(owner) else unknown()
}
