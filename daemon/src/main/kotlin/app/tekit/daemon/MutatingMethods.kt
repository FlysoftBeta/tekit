package app.tekit.daemon

import app.tekit.protocol.Methods

/**
 * The RPC methods that change device or catalogue state and therefore hold the instance
 * exclusively while they run.
 *
 * The classification is the dispatch contract: a mutating method is refused with `UNAVAILABLE`
 * while another exclusive operation runs or the instance is stopping, and a read-only method is
 * never blocked. Methods not listed here are dispatched without the gate; a new method that writes
 * state must be added to [names].
 */
internal object MutatingMethods {
    /** How long an App-initiated write waits for the running exclusive operation. */
    const val EXCLUSIVE_TIMEOUT_MS = 5_000L

    private val names: Set<String> = setOf(
        Methods.SystemPolicy.name,
        Methods.MainUserVpnPolicy.name,
        Methods.ProfileVpnPolicy.name,
        Methods.SystemRepair.name,
        Methods.SystemStartActivity.name,
        Methods.SystemReboot.name,
        Methods.SystemStop.name,
        Methods.SystemRestart.name,
        Methods.MdmRowWrite.name,
        Methods.MdmRowDelete.name,
        Methods.MdmInstall.name,
        Methods.MdmUninstall.name,
        Methods.ProfileInstall.name,
        Methods.SystemdAppListApply.name,
        Methods.UpdateInstall.name,
        Methods.CompanionSetup.name,
        Methods.CompanionRemove.name,
        Methods.ManagedProfileDelete.name,
        Methods.DisplayTry.name,
        Methods.DisplayConfirm.name,
        Methods.DisplayCancel.name,
    )

    fun requiresExclusive(method: String): Boolean = method in names
}
