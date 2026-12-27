package app.tekit.daemon

import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods

/**
 * Which RPC methods each hydration state accepts.
 *
 * `HYDRATED` accepts the normal surface. While `HYDRATING` only the App's hydration handshake
 * (policy, permissions, MDM catalogue/owned rows, task and display cleanup) and the hydrate
 * completion methods are accepted. `DEHYDRATED` and `DEHYDRATING` accept only the status methods,
 * `system.stop` and (while `DEHYDRATED`) a dehydrate retry.
 */
internal object HydrationGate {
    private val alwaysAllowed = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
        Methods.SystemHydration.name,
        Methods.SystemStop.name,
    )

    private val hydratingHandshake = setOf(
        Methods.SystemPolicy.name,
        Methods.SystemPermissions.name,
        Methods.MdmApps.name,
        Methods.MdmOwnedWrite.name,
        Methods.MdmReconcile.name,
        Methods.DisplayCancel.name,
        Methods.TasksRecent.name,
        Methods.TasksRemove.name,
    )

    private val hydratingOnly = setOf(
        Methods.SystemHydrateApps.name,
        Methods.SystemHydrateComplete.name,
        Methods.SystemHydrateApply.name,
    )

    private val dehydrateRetry = setOf(Methods.SystemDehydrate.name)
    private val companionHydrate = setOf(Methods.SystemHydrateMain.name)

    fun allows(method: String, state: HydrationState): Boolean = when (state) {
        HydrationState.HYDRATED -> method !in hydratingOnly && method !in companionHydrate
        HydrationState.HYDRATING ->
            method in alwaysAllowed || method in hydratingHandshake || method in hydratingOnly ||
                method in companionHydrate
        HydrationState.DEHYDRATING -> method in alwaysAllowed
        HydrationState.DEHYDRATED ->
            method in alwaysAllowed || method in dehydrateRetry || method in companionHydrate
    }

    /** Whether the independent AIDL entries (log streams, task snapshots) may serve. */
    fun allowsAidl(state: HydrationState): Boolean = state == HydrationState.HYDRATED
}
