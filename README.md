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
  Compose UI, while the main Companion has no UI. The App owns its per-user `app-state.json`, the
  bridge provider, the Primary's manual EngineerMode activation command, the Companion's automatic
  activation and the local VPN/rewriter/proxy runtime. Both App roles currently run the full local
  `TekitVpnService`/mihomo/rewriter stack. The Managed App is the sole VPN source of truth in the
  target split; the Companion is a daemon-like role that supplies the main-user TUN descriptor and
  main-user owner lookups, with no independent VPN profile, rules, rewriter or switch.
- `tekit-daemon` — uid 1000, `app_process`, `app.tekit.daemon.DaemonMain`, one target user, single
  instance on the abstract socket `app.tekit.daemon`. When the target is not the main user it also
  attaches to the main Companion through a second bridge; the companion session's generic RPC
  allowlist is `system.hello` and `system.status`. A main target has no companion bridge. The
  managed Primary handshake pushes the persisted `DevicePolicy` and reads `system.permissions`; the
  main Companion handshake sends only `system.hello` and `system.status`. For a managed target the
  daemon creates the main-user Ensure engine on primary attach and starts its loop only after the
  Primary's first `system.policy`, applying that policy first; the default policy does not write the
  main user's settings. The main-user engine does not write the managed user's settings. The daemon
  holds one companion TUN descriptor supplied by the companion session through typed AIDL methods:
  the primary session takes a duplicate, either session can withdraw it, and these methods bypass
  the generic dispatcher and the exclusive gate (see [contracts](docs/contracts.md#session-authorization)).
  Cross-App VPN/rewriter configuration transfer is not implemented: the Managed App has no path to
  drive a main-user Companion forwarder, and the Companion owns no independent VPN profile, rules,
  rewriter or switch.
- `tekit-adb` — uid 2000, `app_process`, `app.tekit.adb.BootstrapMain`, one bootstrap run; installs
  both App users, prepares the managed profile and starts the managed Primary and daemon.
- Host boot suite and release — `boot/installer`, `boot/rewriter`, `tools/release/package.js`; they
  run on the build machine, not on the device.

The Companion's automatic activation starts the daemon for the managed-profile marker user and is
suppressed for the boot in which the daemon was deliberately stopped; it requires the enabled
accessibility service. Without a Companion or its accessibility service, the Primary's manual
EngineerMode command remains the path.

## VPN split

Both App users can hold a `VpnService`. In the target split the Managed App is the only owner of the
VPN profile, rules, rewriter, master switch and single mihomo core. The main-user Companion is a
daemon-like role: it establishes the main-user TUN, offers that descriptor to the daemon, resolves
main-user connection owners and delivers the results to the Managed App, and follows the Managed
App's lifecycle. Without the Companion, the Managed App's own `VpnService` is required to work for
the managed user on its own; the Companion does not own an independent VPN configuration or switch.
The Managed App's own VPN permission, consent and AppOp are not configured by the bootstrap.

The current code has the second-TUN and owner-name foundations: `CoreOverrides.forwardTunFd` and the
synthetic mihomo inbound `companion-tun`, the `Metadata.InName` JNI hop with the four-argument owner
resolver, and the typed daemon methods for offering, taking and withdrawing the descriptor. No
production caller sets `forwardTunFd`; the Companion does not run a forwarder, the Managed App does
not take the descriptor, main-user owner transfer and dual-end start/stop/status are not
implemented, and simultaneous two-TUN forwarding has no device verification. Both App roles
currently run the full local `TekitVpnService`/mihomo/rewriter stack, which is the active VPN path.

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
the main user and the managed profile, starts the managed Primary with the appConfig extra and starts
the managed-target daemon. The main Companion is installed without a UI and is not started by the
bootstrap; the bootstrap enables its accessibility service, which the Companion's automatic
activation requires. The installer verifies the main version, the marker and the managed package,
then observes the daemon. The flow is in [docs/bootstrap.md](docs/bootstrap.md), the config, phases
and failure report in [boot/README.md](boot/README.md).

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), `targetSdk 37`, build-tools 37.0.0,
`minSdk 28`, Java 17.
