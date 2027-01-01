package app.tekit.daemon

import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods

/**
 * Which RPC methods each hydration state accepts.
 *
 * `HYDRATED` accepts the normal surface. In `APP_READY` only the App's hydration handshake
 * (policy, permissions, MDM catalogue/owned rows, task and display cleanup), the hydration
 * completion methods and `system.hydrateMain` are accepted. `NOT_HYDRATED` accepts only the status
 * methods, `system.stop`, `system.dehydrate` and `system.hydrateMain`.
 */
internal object HydrationGate {
    private val alwaysAllowed = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
        Methods.SystemHydration.name,
        Methods.SystemStop.name,
    )

    private val appReadyHandshake = setOf(
        Methods.SystemPolicy.name,
        Methods.SystemPolicyV2.name,
        Methods.SystemPermissions.name,
        Methods.MdmApps.name,
        Methods.MdmOwnedWrite.name,
        Methods.MdmReconcile.name,
        Methods.DisplayCancel.name,
        Methods.TasksRecent.name,
        Methods.TasksRemove.name,
    )

    private val hydrateOnly = setOf(
        Methods.SystemHydrateApps.name,
        Methods.SystemHydrateComplete.name,
        Methods.SystemHydrateApply.name,
    )

    private val dehydrateRequest = setOf(Methods.SystemDehydrate.name)
    private val companionHydrate = setOf(Methods.SystemHydrateMain.name)

    fun allows(method: String, state: HydrationState): Boolean = when (state) {
        HydrationState.HYDRATED -> method !in hydrateOnly && method !in companionHydrate
        HydrationState.APP_READY ->
            method in alwaysAllowed || method in appReadyHandshake || method in hydrateOnly ||
                method in companionHydrate
        HydrationState.NOT_HYDRATED ->
            method in alwaysAllowed || method in dehydrateRequest || method in companionHydrate
    }

    /** Whether the independent AIDL entries (log streams, task snapshots) may serve. */
    fun allowsAidl(state: HydrationState): Boolean = state == HydrationState.HYDRATED
}
