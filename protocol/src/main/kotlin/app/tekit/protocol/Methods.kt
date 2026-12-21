package app.tekit.protocol

import kotlinx.serialization.builtins.serializer

/**
 * The wire method table. The names are the wire contract; the serializers are the strict shapes
 * the params and results must have.
 */
object Methods {
    val SystemHello = Method("system.hello", Unit.serializer(), HelloResult.serializer())
    val SystemStatus = Method("system.status", Unit.serializer(), DaemonStatus.serializer())
    val SystemPermissions = Method("system.permissions", Unit.serializer(), PermissionSnapshot.serializer())
    val SystemRepair = Method("system.repair", Unit.serializer(), PermissionSnapshot.serializer())

    val SystemPolicy = Method("system.policy", DevicePolicy.serializer(), Unit.serializer())

    /** Sets Tekit's live Always-on policy in the caller's Main User or Managed Profile. */
    val MainUserVpnPolicy = Method("mainVpn.setPolicy", VpnPolicyParams.serializer(), Unit.serializer())
    val ProfileVpnPolicy = Method("profileVpn.setPolicy", VpnPolicyParams.serializer(), Unit.serializer())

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

    val IflyLogin = Method("ifly.login", Unit.serializer(), IflyLoginState.serializer())

    /** Main User package observations independent of OEM catalogue registration. */
    val PackageVersions = Method(
        "packages.versions",
        PackageVersionsParams.serializer(),
        app.tekit.protocol.PackageVersions.serializer(),
    )

    /** The catalogue read by the system-app store; it carries the installed package facts too. */
    val MdmApps =
        Method("mdm.apps", Unit.serializer(), app.tekit.protocol.MdmApps.serializer())

    /** Catalogue row write; never installs or uninstalls a package. */
    val MdmRowWrite = Method("mdm.rowWrite", MdmRow.serializer(), Unit.serializer())

    /** Catalogue row delete plus the mdmservice refresh; never uninstalls a package. */
    val MdmRowDelete = Method("mdm.rowDelete", PackageParams.serializer(), Unit.serializer())

    /**
     * The APK files travel as `IDaemonService.callWithFiles` descriptors, base first; a descriptor
     * may be a pipe.
     */
    val MdmInstall = Method("mdm.install", MdmInstallParams.serializer(), MdmInstalled.serializer())
    val MdmUninstall = Method("mdm.uninstall", PackageParams.serializer(), Unit.serializer())

    /**
     * Installs an APK set into the daemon's Managed Profile without a catalogue row. Primary
     * writes the install allowlist before dispatch; the descriptors are base first and may be
     * pipes.
     */
    val ProfileInstall =
        Method("profile.install", ProfileInstallParams.serializer(), ProfileInstalled.serializer())

    /** The gzip application list travels as the `IDaemonService.callWithFile` descriptor. */
    val SystemdAppListPlan = Method("mdm.appListPlan", Unit.serializer(), AppListPlan.serializer())
    val SystemdAppListApply = Method("mdm.appListApply", AppListApply.serializer(), AppListSyncResult.serializer())

    /** The APK travels as the `IDaemonService.callWithFile` descriptor, which may be a pipe. */
    val UpdateInstall = Method("update.install", UpdateInstallParams.serializer(), UpdateInstallReceipt.serializer())

    /** Reads the installed bit of app.tekit in Main User, including a hidden installation. */
    val CompanionInstalled = Method("companion.installed", Unit.serializer(), Boolean.serializer())

    /** Installs and configures Companion in Main User and reports the verified result. */
    val CompanionSetup =
        Method("companion.setup", Unit.serializer(), CompanionSetupResult.serializer())

    /**
     * Removes the main-user App, its own MDM registration and the main-user state tekit changed.
     * The daemon verifies package absence within the exclusive call, including for an absent App.
     */
    val CompanionRemove =
        Method("companion.remove", Unit.serializer(), CompanionRemoveResult.serializer())

    /**
     * Deletes the daemon's managed profile and clears the marker that names it. The daemon target
     * is the managed profile. The call checks for the target's absence and returns any cleanup
     * failures. Android may stop the calling App during deletion.
     */
    val ManagedProfileDelete =
        Method("managedProfile.delete", Unit.serializer(), ManagedProfileDeleteResult.serializer())

    /** The system's recent tasks of the daemon's target user, most recent first; raw, the App decides what to show. */
    val TasksRecent = Method("tasks.recent", Unit.serializer(), RecentTasks.serializer())

    /** Brings a recent task to the front the way the system recents screen does. */
    val TasksStart = Method("tasks.start", TaskParams.serializer(), Unit.serializer())

    /** Removes a recent task (and finishes its activities), like swiping its card away; idempotent. */
    val TasksRemove = Method("tasks.remove", TaskParams.serializer(), Unit.serializer())

    /** Foreground switches of the daemon's target user from UsageStats; raw, the App decides what counts as a use. */
    val UsageForeground =
        Method("usage.foreground", ForegroundSwitchesParams.serializer(), ForegroundSwitches.serializer())
}
