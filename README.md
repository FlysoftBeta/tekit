# tekit

The design: one signed APK in two App roles, one uid-1000 `app_process` daemon and a shell-side
bootstrap helper. Main runs in user 0; Companion runs in tekit's minimal Managed Profile.
This directory is a self-contained Gradle project; the build, signing and release inputs live below
it.

## Documentation

- [Architecture](docs/architecture.md) — processes, modules, bridge, state, install/update,
  MDM, VPN/rewriter/proxy, UI and build.
- [Contracts](docs/contracts.md) — `Endpoints`, bridge attach keys, AIDL order, method table,
  frames, errors, hydration lifecycle, `app-state.json` version 6 and daemon wire constants.
- [Bootstrap and boot host](docs/bootstrap.md) — install, Companion profile provisioning and manual
  recovery, installer phases, rewriter, composite package and failure modes.
- [Release](docs/release.md) — signing inputs, packaging, GitHub and Gitee uploads, versioning.
- [Primitive reference](docs/primitives/README.md) — OEM/Android primitives behind the daemon,
  bootstrap and rewriter, with the ACL/rules assets they refer to.
- [boot/README.md](boot/README.md) — the pure-JS host suite's own reference.

## Processes

- Main App (`app.tekit` in user 0) — Compose UI, `app-state.json`, bridge provider, accessibility
  activation, VPN/rewriter/proxy. Companion in the Managed Profile shares the APK and bridge but
  has no Main runtime.
- `tekit-daemon` — uid 1000, `app_process`, `app.tekit.daemon.DaemonMain`, single instance on the
  abstract socket `app.tekit.daemon`.
- `tekit-adb` — uid 2000 `BootstrapMain` for Main installation and Companion provisioning.
- Host boot suite and release — `boot/installer`, `boot/rewriter`, `tools/release/package.js`;
  they run on the build machine, not on the device.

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

With the version already committed on a clean `v2` branch, `node tools/release/release.js` builds,
packages, pushes, and publishes the current release to GitHub and Gitee.

`node tools/release/package.js` builds and signs `:app:assembleRelease` and writes the composite
package `develop/release/out/tekit-<versionName>-<versionCode>.tar.zst` with its checksum file and
Gitee volumes without uploading. The signing inputs, package contents, version files, publish
options, and manual upload commands are in [docs/release.md](docs/release.md).

## Boot install

The host installer is pure JavaScript (Node.js 20+). From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
node boot/installer/index.js
```

From the source tree set `"apk"` in that config; the composite package has `update/tekit.apk` at its
root and needs no `apk`. The flow is in [docs/bootstrap.md](docs/bootstrap.md), the config, phases
and failure report in [boot/README.md](boot/README.md).

## Companion recovery

There is no host or adb hydrate entry and no launcher activity. A tekit with Main hidden is
recovered from the exported Companion Activity inside its Managed Profile. Companion connects to a
running daemon, or opens the engineering mode for the user to paste its generated `app_process`
command in the managed profile and again in the main user, and triggers the same daemon-owned
hydrate conversion as the Action Key. The flow is in
[docs/bootstrap.md](docs/bootstrap.md#companion-recovery).

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.4; `compileSdk 37` (minor 2), `targetSdk 37`, build-tools 37.0.0,
`minSdk 28`, Java 17.
