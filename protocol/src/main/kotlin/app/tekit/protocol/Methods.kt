package app.tekit.protocol

import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * The Phase 0 method table. The names are the wire contract; the serializers are the strict shapes
 * the params and results must have.
 */
object Methods {
    val SystemHello = Method("system.hello", Unit.serializer(), HelloResult.serializer())
    val SystemStatus = Method("system.status", Unit.serializer(), DaemonStatus.serializer())
    val SystemPermissions = Method("system.permissions", Unit.serializer(), PermissionSnapshot.serializer())
    val SystemRepair = Method("system.repair", Unit.serializer(), PermissionSnapshot.serializer())
    val SystemSprdStartup = Method("system.sprdStartup", Unit.serializer(), SprdStartupStatus.serializer())

    val SystemPolicy = Method("system.policy", DevicePolicy.serializer(), Unit.serializer())

    /** Read-only lifecycle state; answerable by an attached App in every hydration state. */
    val SystemHydration = Method("system.hydration", Unit.serializer(), HydrationStatus.serializer())

    /** Companion's only state-changing entry: starts the daemon's existing dehydrate-key hydrate. */
    val SystemHydrateMain = Method("system.hydrateMain", Unit.serializer(), Unit.serializer())

    /** Starts the reversible dehydrate transition. */
    val SystemDehydrate =
        Method("system.dehydrate", DehydrateParams.serializer(), DehydrateResult.serializer())

    /** Unhides the listed packages during hydration with the attached App's package service. */
    val SystemHydrateApps =
        Method("system.hydrateApps", HydrateAppsParams.serializer(), HydrateAppsResult.serializer())

    /** Finishes hydration once the App has pushed its normal policy. */
    val SystemHydrateComplete = Method("system.hydrateComplete", Unit.serializer(), Unit.serializer())

    /** Applies the package recovery and completes hydration under one exclusive call. */
    val SystemHydrateApply =
        Method("system.hydrateApply", HydrateAppsParams.serializer(), HydrateAppsResult.serializer())


    val SystemStartActivity = Method("system.startActivity", StartActivityParams.serializer(), Unit.serializer())
    val SystemReboot = Method("system.reboot", Unit.serializer(), Unit.serializer())
    val SystemStop = Method("system.stop", Unit.serializer(), Unit.serializer())
    val SystemRestart = Method("system.restart", Unit.serializer(), Unit.serializer())

    /** How long `system.restart` waits for the new process; its first start from a new APK is slow. */
    const val RESTART_TIMEOUT_MS = 120_000L

    val DisplayBaseline =
        Method("display.baseline", DisplayBaselineParams.serializer(), app.tekit.protocol.DisplayBaseline.serializer())
    val DisplayTry = Method("display.try", DisplayDensityParams.serializer(), DisplayTrial.serializer())
    val DisplayConfirm = Method("display.confirm", Unit.serializer(), Unit.serializer())
    val DisplayCancel = Method("display.cancel", Unit.serializer(), Unit.serializer())
    val DisplayRecover =
        Method("display.recover", DisplayRecoveryPlan.serializer(), DisplayRecoveryResult.serializer())

    val IflyLogin = Method("ifly.login", Unit.serializer(), IflyLoginState.serializer())

    /** The catalogue read by the system-app store; it carries the installed package facts too. */
    val MdmApps =
        Method("mdm.apps", Unit.serializer(), app.tekit.protocol.MdmApps.serializer())

    /** Catalogue row write; never installs or uninstalls a package. */
    val MdmRowWrite = Method("mdm.rowWrite", MdmRow.serializer(), Unit.serializer())

    /** High-level owned rows; the caller supplies the already-disguised row values. */
    val MdmOwnedWrite = Method("mdm.ownedWrite", OwnedRowWriteParams.serializer(), Unit.serializer())

    /** Catalogue row delete plus the mdmservice refresh; never uninstalls a package. */
    val MdmRowDelete = Method("mdm.rowDelete", PackageParams.serializer(), Unit.serializer())

    /** The APK files travel as `IDaemonService.callWithFiles` descriptors, base first. */
    val MdmInstall = Method("mdm.install", MdmInstallParams.serializer(), MdmInstalled.serializer())
    val MdmUninstall = Method("mdm.uninstall", PackageParams.serializer(), Unit.serializer())
    val MdmReconcile = Method("mdm.reconcile", MdmReconcileParams.serializer(), MdmReconcileResult.serializer())

    /** The gzip application list travels as the `IDaemonService.callWithFile` descriptor. */
    val SystemdAppListPlan = Method("mdm.appListPlan", Unit.serializer(), AppListPlan.serializer())
    val SystemdAppListApply = Method("mdm.appListApply", AppListApply.serializer(), AppListSyncResult.serializer())

    /** The APK travels as the `IDaemonService.callWithFile` descriptor. */
    val UpdateInstall = Method("update.install", UpdateInstallParams.serializer(), UpdateStatus.serializer())

    val Teardown = Method("teardown", TeardownParams.serializer(), TeardownResult.serializer())
    val TeardownExecute = Method("teardown.execute", TeardownParams.serializer(), TeardownResult.serializer())

    /** PackageManager callback wait for each package in an uninstall or teardown. */
    const val PACKAGE_UNINSTALL_WAIT_MS = 60_000L

    /** The system's recent tasks of user 0, most recent first; raw, the App decides what to show. */
    val TasksRecent = Method("tasks.recent", Unit.serializer(), RecentTasks.serializer())

    /** Brings a recent task to the front the way the system recents screen does. */
    val TasksStart = Method("tasks.start", TaskParams.serializer(), Unit.serializer())
    val DockSplitStart = Method("tasks.dockSplitStart", app.tekit.protocol.DockSplitStart.serializer(), Unit.serializer())
    val DockSplitPick = Method("tasks.dockSplitPick", app.tekit.protocol.DockSplitPick.serializer(), Unit.serializer())
    val DockSplitCancel = Method("tasks.dockSplitCancel", TaskParams.serializer(), Unit.serializer())
    val DockFollowFocus = Method("tasks.dockFollowFocus", DockPanePosition.serializer(), Boolean.serializer())
    val DockFloatAvailability = Method("tasks.dockFloatAvailability", Unit.serializer(), FreeformAvailability.serializer().nullable)
    val DockFloatOpen = Method("tasks.dockFloatOpen", app.tekit.protocol.DockFloatOpen.serializer(), DockFloatingTask.serializer())
    val DockFloatResize = Method("tasks.dockFloatResize", app.tekit.protocol.DockFloatResize.serializer(), DockFloatingTask.serializer())
    val DockFloatCurrent = Method("tasks.dockFloatCurrent", TaskParams.serializer(), DockFloatingTask.serializer().nullable)
    val DockFloatAppearance = Method("tasks.dockFloatAppearance", TaskParams.serializer(), DockFloatingAppearance.serializer().nullable)
    val DockLiveOpen = Method("tasks.dockLiveOpen", LiveFloatOpen.serializer(), Unit.serializer())
    val DockLiveClose = Method("tasks.dockLiveClose", Unit.serializer(), Unit.serializer())
    val DockDisplayOpen = Method("tasks.dockDisplayOpen", LiveFloatOpen.serializer(), Int.serializer())
    val DockDisplayConfigure = Method("tasks.dockDisplayConfigure", Unit.serializer(), Unit.serializer())
    val DockDisplayDismiss = Method("tasks.dockDisplayDismiss", Unit.serializer(), Unit.serializer())
    val DockDisplayTasks = Method("tasks.dockDisplayTasks", Unit.serializer(), ListSerializer(FloatingDisplayTask.serializer()))
    val DockFloatMinimize = Method("tasks.dockFloatMinimize", TaskParams.serializer(), Unit.serializer())
    val DockFloatFullscreen = Method("tasks.dockFloatFullscreen", TaskParams.serializer(), Unit.serializer())

    /** Removes a recent task (and finishes its activities), like swiping its card away; idempotent. */
    val TasksRemove = Method("tasks.remove", TaskParams.serializer(), Unit.serializer())

    /** Foreground switches of user 0 from UsageStats; raw, the App decides what counts as a use. */
    val UsageForeground =
        Method("usage.foreground", ForegroundSwitchesParams.serializer(), ForegroundSwitches.serializer())
}
