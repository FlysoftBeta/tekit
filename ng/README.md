# tekit ng

The design: one signed APK, one uid-1000 `app_process` daemon and one shell-side bootstrap helper.
`ng/` is a standalone Gradle project.

## Documentation

- [Architecture](docs/architecture.md) — processes, modules, bridge, state, install/update,
  MDM, VPN/rewriter/proxy, UI, build and limits.
- [Contracts](docs/contracts.md) — `Endpoints`, bridge attach keys, AIDL order, method table,
  frames, errors, `app-state.json` version 2 and daemon version constants.
- [Bootstrap and boot host](docs/bootstrap.md) — helper flow, phased host installer, diagnostics,
  failure modes and Gate 0.
- [bootstrap/README.md](bootstrap/README.md) — the helper's own reference.

## Processes

- App (`app.tekit`) — Compose UI, `app-state.json`, bridge provider, accessibility activation,
  VPN/rewriter/proxy.
- `tekit-daemon` — uid 1000, `app_process`, `app.tekit.daemon.DaemonMain`, single instance on the
  abstract socket `app.tekit.daemon`.
- `tekit-adb` — uid 2000, `app_process`, `app.tekit.adb.BootstrapMain`, one bootstrap run.
- Host bootstrap and release — `bootstrap/install.sh`, `tools/boot/install.js`,
  `tools/release/package.js`; they run on the build machine, not on the device.

## Build and test

`JAVA_HOME` must point at the Android Studio JDK. Gradle reads the SDK from the gitignored
`ng/local.properties` (`sdk.dir=%LOCALAPPDATA%/Android/Sdk`). From `ng/`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug

.\gradlew.bat :protocol:test :activation:testDebugUnitTest :adb:testDebugUnitTest `
  :daemon:testDebugUnitTest :app:testDebugUnitTest :vpn:testDebugUnitTest `
  :rewriter:test :okhttp:jvmTest
```

Debug APKs ship `x86_64`; release APKs ship `arm64-v8a`. The mihomo native library is built with Go
(`C:/Program Files/Go/bin/go.exe` or `GO`) and NDK `30.0.16248370`.

## Release

The release is signed with the private key described by the gitignored
`../develop/release/keystore.properties`: `storeFile` resolves from `ng/` to
`../develop/release/keystore/tekit-release.jks`. From `ng/`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

The script builds `:app:assembleRelease`, verifies the APK with build-tools 37.0.0 `apksigner`
against the keystore certificate, and writes under `../develop/release/out/ng/`:

- `tekit.apk` and `tekit-<versionName>-<versionCode>.apk`;
- `SHA256SUMS`;
- `tekit-<versionName>-<versionCode>.zip` with the APK, checksums, `install.sh` and `README.txt`.

`--skip-build` packages an existing release APK. It never uploads. Current version: versionCode 55,
versionName `2.0.0-ng` (also compiled into the daemon). R8 stays off.

## Boot install

From `ng/`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/boot/install.js
```

Options: `--apk <path>`, `--serial <serial>`, `--out <dir>`, `--timeout <seconds>`.

It pushes the APK, runs `tekit-adb`, verifies the installed `app.tekit` and waits for the App to
activate `tekit-daemon`. Every phase is recorded in `summary.json`; a failed run also writes
`device.txt`, `package.txt`, `settings.txt`, `processes.txt`, `logcat.txt`, `bootstrap.log` and
`README.txt` to the scene directory. Exit 0 requires every phase to pass.

`bootstrap/install.sh [apk]` is the minimal equivalent (push, run the helper, return its exit
status); it does not wait for the daemon. See [docs/bootstrap.md](docs/bootstrap.md).

## Current limits

- No on-device validation yet; the tests are JVM-only and every Gate 0 item in
  [docs/bootstrap.md](docs/bootstrap.md#gate-0-unverified) is open.
- The MDM application-list plan/apply is implemented but has no UI call site.
- R8 is off until a signed release APK is verified on a device.
- Task thumbnails read `/data/system_ce/0/snapshots/<id>_reduced.jpg` unverified; icons are the
  fallback.
- There is intentionally no launcher icon and no `MAIN`/`LAUNCHER` activity.

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), build-tools 37.0.0, `minSdk 28`,
Java 17.

## Not in ng

No `tekrootd`, `tekfiled`, `mdmstored`/`mdmserviced`, `cmd_skt`, setuid entry or static C binary;
no `/data/local/tmp/tekit` deployment directory (`deploy.json`, `token`, `update.json`,
`staging/current/previous/incoming`); no root `boot/` installer or network module in the product.
