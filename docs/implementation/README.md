# Implementation guide

The [Daemon and Companion dependency table](../architecture/README.md#daemon-dependencies) identifies the capabilities each connection supplies. [Permission and policy recovery](permissions.md) covers deployment grants and runtime recovery. [Build dependencies](build.md) explains how the app packages the two standalone entry points.

## Entry points

[`TekitApplication`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt) selects the runtime for the current Android user. The UX uses that runtime. [Role and management checks](app.md#进程与角色) cover the main App process in each Android user.

| Entry point | Code | Contracts |
| --- | --- | --- |
| BootstrapMain · ADB shell | [Node.js installer](../../boot/README.md) → [BootstrapMain.kt](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) | [Work profile selection, Primary deployment and Settings receipt](bootstrap-helper.md) |
| DaemonMain · system UID | [DaemonMain.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt) | [Instance handoff and user scope](daemon.md) · [App sessions](bridge.md) · [RPC methods and results](protocol.md) |
| Primary · Managed Profile | [PrimaryRuntime.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) | [Product record](state.md) · [Command owners](app.md#primary-commands) · [VPN core](vpn-runtime.md) |
| Companion · Main User | [CompanionRuntime.kt](../../app/src/main/kotlin/app/tekit/companion/CompanionRuntime.kt) | [Activation and system entry points](app.md) · [Shared preferences](bridge.md#profile-status-sharing) · [VPN forwarding](vpn-runtime.md) |
| UX · App | [MainActivity.kt](../../app/src/main/kotlin/app/tekit/MainActivity.kt) · [Settings](../../app/src/main/kotlin/app/tekit/ui) · [Dock](../../app/src/main/kotlin/app/tekit/dock) | [Navigation, status and system confirmation](ui.md) |

## Follow an operation

- **Deploy Primary.** Match the [startup request](protocol.md#bootstrap-回执) with the [Settings receipt](bootstrap-helper.md#primary-就绪) and check [installer configuration eligibility](state.md#installer-configuration).
- **Connect Companion.** Follow the [Android URI grant](bridge.md#cross-profile-handoff). For saved values, trace the [committed record](state.md#shared-preference-record), [authorized read](bridge.md#profile-status-sharing) and [Companion preferences page](ui.md#profile-status-sharing-ui). For live traffic, trace the [TUN and owner lookups](vpn-runtime.md) and the [Rewriter](rewriter-runtime.md).
- **Manage apps.** Check the target Android user and [package result](installation.md). The [OEM catalogue](mdm.md) reports registration separately from installation.
- **Remove an installation.** Check the [scope, cleanup and completion conditions](removal.md) for removing Companion or deleting the Managed Profile.
- **Build and test.** See [local builds](build.md), [Android 9 emulator tests](emulator.md) and [packaging and publishing](release.md).
