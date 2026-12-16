# tekit

The design: one signed APK installed in the main user and the managed profile, one uid-1000
`app_process` daemon for a target user, and one shell-side bootstrap helper.
This directory is a self-contained Gradle project; the build, signing and release inputs live below
it.

## Documentation

- [Architecture](docs/architecture.md) — processes, modules, bridge, state, install/update,
  MDM, VPN/rewriter/proxy, UI and build.
- [Contracts](docs/contracts.md) — `Endpoints`, bridge attach keys, AIDL order, method table,
  frames, errors, `app-state.json` version 2 and daemon version constants.
- [Bootstrap and boot host](docs/bootstrap.md) — first-install flow, the managed profile marker,
  installer phases, rewriter, composite package, the CLI failure report and failure modes.
- [Release](docs/release.md) — signing inputs, packaging, GitHub and Gitee uploads, versioning.
- [Primitive reference](docs/primitives/README.md) — OEM/Android primitives behind the daemon,
  bootstrap and rewriter, with the ACL/rules assets they refer to.
- [boot/README.md](boot/README.md) — the pure-JS host suite's own reference.

## Processes

- App (`app.tekit`) — one APK in the main user and the managed profile; the managed Primary runs the
  Compose UI and the main Companion has no UI. The App owns its per-user `app-state.json`, the bridge
  provider, the Primary's manual EngineerMode activation command and the Companion's automatic
  activation. The Managed Primary is the VPN source of truth: it runs its own core
  `TekitVpnService` with mihomo and the rewriter, and its switch sets `vpnWanted` and pushes the
  policy. The Companion is a daemon-like role whose process-level VPN mode is the forwarder: it
  establishes the main-user TUN, offers the descriptor to the daemon and follows the main user's
  always-on VPN selection. It has no independent VPN profile, rules, rewriter or switch.
- `tekit-daemon` — uid 1000, `app_process`, `app.tekit.daemon.DaemonMain`, one target user, single
  instance on the abstract socket `app.tekit.daemon`. When the target is not the main user it also
  attaches to the main Companion through a second bridge; the companion session's generic RPC
  allowlist is `system.hello` and `system.status`. A main target has no companion bridge. The
  managed Primary handshake pushes the persisted `DevicePolicy` and reads `system.permissions`; the
  main Companion handshake sends only `system.hello` and `system.status`. For a managed target the
  daemon creates the main-user Ensure engine on primary attach and starts its loop only after the
  Primary's first `system.policy`, applying that policy first; the default policy does not write the
  main user's settings. The main-user engine does not write the managed user's settings. The daemon
  holds one companion TUN descriptor and its token supplied by the companion session through typed
  AIDL methods: the offer carries the token, the primary session takes a duplicate with that token,
  either session can withdraw it, and these methods bypass the generic dispatcher and the exclusive
  gate (see [contracts](docs/contracts.md#session-authorization)). A same-token offer closes its
  duplicate and keeps the held descriptor; a different token replaces it. The managed Primary takes
  that lease into its core VPN and adds the descriptor to the same mihomo core as a second TUN
  inbound; the Companion offers it while its forwarder runs and creates a new token when it
  establishes a new TUN. Connection-owner lookups
  for that second TUN go from the Managed core through the App-installed `CompanionOwnerBridge` and
  the daemon's typed `resolveCompanionOwner` to the Companion App's `resolveOwner` provider method,
  which resolves with the main-user `ConnectionOwners`; the result returns through the daemon to the
  Managed core. Merged dual-end VPN state/UI is not implemented; the two-end forwarder/core path,
  token replacement, daemon reconnect and descriptor lifetime are not verified on a device.
- `tekit-adb` — uid 2000, `app_process`, `app.tekit.adb.BootstrapMain`, one bootstrap run; installs
  both App users, prepares the managed profile and starts the managed Primary and daemon.
- Host boot suite and release — `boot/installer`, `boot/rewriter`, `tools/release/package.js`; they
  run on the build machine, not on the device.

The Companion's automatic activation starts the daemon for the managed-profile marker user and is
suppressed for the boot in which the daemon was deliberately stopped; it requires the enabled
accessibility service. Without a Companion or its accessibility service, the Primary's manual
EngineerMode command remains the path.

## Display density

The Primary UI's `Device` page density control calls the daemon's `display.baseline`, `display.try`,
`display.confirm` and `display.cancel` methods through the primary session. A daemon targeting the
main user changes the target display; a daemon targeting another user, such as the managed profile,
changes the main user's display (userId 0). The daemon keeps a target display and a main display,
both using the primary session's `windowManager` binder, and closes both on shutdown and exit.
`MainScopedMethods` holds only `teardown` and `update.install`; the four display methods are not
main-target-only. A managed-target daemon does not change the managed target display's baseline.
Teardown and self-update through a managed-target daemon, profile self-management and old main-user
import are not implemented; the [VPN split](#vpn-split) below states its own unimplemented and
unverified boundaries. Real-device density changes on the main user through the managed Primary's
App-supplied `windowManager` binder are not verified: OEM permission and SELinux behavior for
`setForcedDisplayDensityForUser` and `clearForcedDisplayDensityForUser`, rollback and the two-display
close path are not covered by JVM tests.

## VPN split

The Managed Primary owns the VPN profile, rules, rewriter, master switch and one mihomo core, and
runs it as its own `VpnService`. The main-user Companion is a daemon-like role: its process-level
`VpnProcessMode` selects the forwarder, which establishes the main-user TUN, offers the descriptor
and its token to the daemon and follows the main user's `Settings.Secure.always_on_vpn_app`
selection. The forwarder service starts no mihomo, rewriter, connection-owner resolver or local-admin
window, and does not read its local profile or `vpnWanted` as a VPN switch.

The daemon's main-user Ensure engine writes `app.tekit` as the main user's always-on VPN under the
Primary's policy. The Companion forwarder creates a new UUID token each time it establishes the
main-user TUN, including after a forwarder service rebuild, and re-offers that token with the
descriptor every 5 s, so a reconnecting daemon receives the same TUN again. The daemon holds the
descriptor with its token: a same-token offer closes the new duplicate and keeps the held
descriptor, and a different token replaces the held descriptor and closes the old one. The Primary's
core service takes a `CompanionTunLease` (descriptor and token) before start and polls every 2 s
while running. It adds the descriptor to the same mihomo core as the synthetic `companion-tun`
inbound; a same-token offer closes its duplicate and keeps the second TUN without a reload, a
different token replaces the second TUN with the new descriptor and re-applies the profile while
keeping the top-level TUN, rewriter, controller and secret, and a withdrawal detaches the second
TUN. The top-level TUN, rewriter and rules remain. A temporarily unavailable daemon does not remove
a descriptor the service already holds. With process lookup
enabled, the core's public `ConnectionOwners` is registered as the mihomo connection-owner resolver
and receives the inbound name from `Metadata.InName`. `DEFAULT-TUN`, a null name and any other name
resolve the Managed user's packages with the three-argument local path. `companion-tun` calls the
App-installed `CompanionOwnerBridge` (`DaemonCompanionOwnerBridge`), which makes a synchronous typed
call to the daemon on a dedicated thread with a 5 s timeout. The daemon accepts
`resolveCompanionOwner` only from the primary session and only while a companion session exists; it
opens the main-user App provider and calls `resolveOwner`, which uses the main-user Context's
`ConnectionOwners` three-argument path and returns the package. A missing bridge, unknown package,
refusal, missing companion session, failure or timeout is unknown and does not fall back to the
Managed user's resolution. The Companion provider's `ConnectionOwners` is lazily created once, stays
resident for that process and closes with its provider. Each lookup is a synchronous provider open
and call on the daemon thread, not a cached table snapshot.

Merged dual-end VPN state/UI is not implemented. Real-device token replacement, daemon reconnect,
descriptor lifetime and the two-end forwarder/core path are not verified. The JVM tests do not cover
the cross-user provider/owner path, `ConnectivityManager`/`/proc/net` or that device path. Without a
Companion, the Primary's core starts independently for the managed user, but the main user has no
VPN.

The bootstrap grants `android:activate_vpn` to the managed App before starting the managed Primary
and also configures the main Companion's AppOp and accessibility service. It does not grant the
managed App's `VpnService.prepare` consent; the App checks the prepare consent intent. A
Primary switch-off pushes `DevicePolicy.vpnEnabled=false`, runs `vpn.restore` for the main user and
clears the main user's always-on selection, which stops the Companion's live forwarder.

## Build and test

`JAVA_HOME` must point at the Android Studio JDK. Gradle reads the SDK from the gitignored
`local.properties` (`sdk.dir=%LOCALAPPDATA%/Android/Sdk`). From the project root:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug

.\gradlew.bat :protocol:test :activation:testDebugUnitTest :adb:testDebugUnitTest `
  :daemon:testDebugUnitTest :app:testDebugUnitTest :vpn:testDebugUnitTest `
  :rewriter:test :okhttp:jvmTest
```

Debug APKs ship `x86_64`; release APKs ship `arm64-v8a`. The mihomo native library is built with Go
(`C:/Program Files/Go/bin/go.exe` or `GO`) and NDK `30.0.16248370`; Node.js 20+ runs the host tools.

## Release

`node tools/release/package.js` builds and signs `:app:assembleRelease` and writes the composite
package `develop/release/out/tekit-<versionName>-<versionCode>.tar.zst` with its checksum file and
Gitee volumes; it never uploads. The signing inputs, the package contents, the version files and the
upload steps are in [docs/release.md](docs/release.md).

## Boot install

The host installer is pure JavaScript (Node.js 20+). From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
node boot/installer/index.js
```

From the source tree set `"apk"` in that config; the composite package has `update/tekit.apk` at its
root and needs no `apk`. The installer runs the device helper, which writes the self MDM row,
prepares the managed profile through the `tekit_managed_profile_user` marker, installs the App into
the main user and the managed profile, grants the managed App its `android:activate_vpn` AppOp,
starts the managed Primary with the appConfig extra and starts the managed-target daemon. The main
Companion is installed without a UI and is not started by the bootstrap; the bootstrap configures
its AppOp and enables its accessibility service, which the Companion's automatic activation
requires. The installer verifies the main version, the marker and the managed package,
then observes the daemon. The flow is in [docs/bootstrap.md](docs/bootstrap.md), the config, phases
and failure report in [boot/README.md](boot/README.md).

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), `targetSdk 37`, build-tools 37.0.0,
`minSdk 28`, Java 17.
