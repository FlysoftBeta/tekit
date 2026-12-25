# tekit

The design: one signed APK, one uid-1000 `app_process` daemon and shell-side bootstrap and hydrate
helpers.
This directory is a self-contained Gradle project; the build, signing and release inputs live below
it.

## Documentation

- [Architecture](docs/architecture.md) — processes, modules, bridge, state, install/update,
  MDM, VPN/rewriter/proxy, UI and build.
- [Contracts](docs/contracts.md) — `Endpoints`, bridge attach keys, AIDL order, method table,
  frames, errors, hydration lifecycle, `app-state.json` version 4 and daemon version constants.
- [Bootstrap and boot host](docs/bootstrap.md) — install and hydrate helper flows, installer and
  hydrate phases, rewriter, composite package, the CLI failure report and failure modes.
- [Release](docs/release.md) — signing inputs, packaging, GitHub and Gitee uploads, versioning.
- [Primitive reference](docs/primitives/README.md) — OEM/Android primitives behind the daemon,
  bootstrap and rewriter, with the ACL/rules assets they refer to.
- [boot/README.md](boot/README.md) — the pure-JS host suite's own reference.

## Processes

- App (`app.tekit`) — Compose UI, `app-state.json`, bridge provider, accessibility activation,
  VPN/rewriter/proxy.
- `tekit-daemon` — uid 1000, `app_process`, `app.tekit.daemon.DaemonMain`, single instance on the
  abstract socket `app.tekit.daemon`.
- `tekit-adb` — uid 2000, `app_process`, `app.tekit.adb.BootstrapMain` (install bootstrap) or
  `app.tekit.adb.HydrateMain` (hydrate bring-up).
- Host boot suite and release — `boot/installer`, `boot/hydrate`, `boot/rewriter`,
  `tools/release/package.js`; they run on the build machine, not on the device.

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
root and needs no `apk`. The flow is in [docs/bootstrap.md](docs/bootstrap.md), the config, phases
and failure report in [boot/README.md](boot/README.md).

## Boot hydrate

The host hydrate command starts the hydrate bring-up for a dehydrated tekit without pushing or
installing an APK. It uses the installed App, runs the shell helper that registers tekit, unhides it
and submits the daemon hydrate entry, then checks that `tekit-daemon` exists. The run does not wait
for the App to finish hydration; the App or device continues that handshake:

```powershell
node boot/hydrate/index.js
```

The config `boot/config/hydrate.json` is optional; create it from
`boot/config.example/hydrate.json` only for a serial or timeout override. The flow is in
[docs/bootstrap.md](docs/bootstrap.md#hydrate-command); the command and phases are in
[boot/README.md](boot/README.md#hydrate).

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), `targetSdk 37`, build-tools 37.0.0,
`minSdk 28`, Java 17.
