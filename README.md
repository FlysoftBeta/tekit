# tekit

The design: one signed APK, one uid-1000 `app_process` daemon and one shell-side bootstrap helper.
This directory is a self-contained Gradle project; the build, signing and release inputs live below
it.

## Documentation

- [Architecture](docs/architecture.md) — processes, modules, bridge, state, install/update,
  MDM, VPN/rewriter/proxy, UI, build and limits.
- [Contracts](docs/contracts.md) — `Endpoints`, bridge attach keys, AIDL order, method table,
  frames, errors, `app-state.json` version 1 and daemon version constants.
- [Bootstrap and boot host](docs/bootstrap.md) — helper flow, installer phases, rewriter, composite
  package, the CLI failure report, failure modes and Gate 0.
- [Release](docs/release.md) — signing inputs, packaging, GitHub and Gitee uploads, versioning.
- [Primitive reference](docs/primitives/README.md) — OEM/Android primitives behind the daemon,
  bootstrap and rewriter, with the ACL/rules assets they refer to.
- [boot/README.md](boot/README.md) — the pure-JS host suite's own reference.

## Processes

- App (`app.tekit`) — Compose UI, `app-state.json`, bridge provider, accessibility activation,
  VPN/rewriter/proxy.
- `tekit-daemon` — uid 1000, `app_process`, `app.tekit.daemon.DaemonMain`, single instance on the
  abstract socket `app.tekit.daemon`.
- `tekit-adb` — uid 2000, `app_process`, `app.tekit.adb.BootstrapMain`, one bootstrap run.
- Host boot suite and release — `boot/installer`, `boot/rewriter`, `tools/release/package.js`; they
  run on the build machine, not on the device.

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
(`C:/Program Files/Go/bin/go.exe` or `GO`) and NDK `30.0.16248370`.

## Release

The release is signed with the private key described by the gitignored
`develop/release/keystore.properties`: `storeFile` resolves from the project root to
`develop/release/keystore/tekit-release.jks`. The combined rewriter PEM is the gitignored
`develop/release/cert/iflytek.pem`. From the project root:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

The script builds `:app:assembleRelease`, verifies the APK with build-tools 37.0.0 `apksigner`
against the keystore certificate, and writes under `develop/release/out/`:

- `tekit-<versionName>-<versionCode>.tar.zst` — one composite package: `tekit/boot/` (pure-JS
  installer, rewriter, scripts and the single `config.example/`), `tekit/cert/iflytek.pem` (the
  combined PEM, also embedded in the APK for the device rewriter), `tekit/update/tekit.apk`,
  `tekit/README.txt` and `tekit/SHA256SUMS`; current `tekit-2.0.0-100.tar.zst`;
- `SHA256SUMS` — SHA-256 of the archive;
- `volumes/` — the archive split into at most 90 MiB parts for Gitee, with its own `SHA256SUMS`
  and `README.txt`.

`SHA256SUMS` inside the package lists `update/tekit.apk`, `cert/iflytek.pem` and every file under
`boot/`. A failed install prints the failed phase, the primary error, the bootstrap helper output
and a filtered logcat tail to stderr, and writes no files. `--skip-build` packages an existing
release APK; the run writes the archive, its checksum file and the volumes, and never uploads.
Current version: versionCode 100, versionName `2.0.0` (also compiled into the daemon). R8 stays off.
Upload steps are in [docs/release.md](docs/release.md).

## Boot install

The host installer is pure JavaScript (Node.js 20+). From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
node boot/installer/index.js
```

Set `"apk"` in that config when the APK is not at `<project>/update/tekit.apk`; the source tree has
no such file by default, while the composite package has `update/tekit.apk` at its root. `appConfig` in
the same file is opaque: the installer passes it through unchanged, and the App strictly decodes it
and applies it only on a fresh install (no `app-state.json` when it starts).

It pushes the APK and the optional appConfig, runs `tekit-adb`, verifies the installed `app.tekit`
and waits for the App to activate `tekit-daemon`. The vendor `Adb shell` page is not a shell, so the
helper writes its row command to `/sdcard/tekit/row.sh`, submits only
`/system/bin/sh /sdcard/tekit/row.sh` and requires `rc=0 present=yes` from
`/sdcard/tekit/row.status`; the engineering-mode page is only a launcher, so the automator ends a
command still showing `END`, enters the short command and clicks the button once before Home. A
failed run prints the failed phase, the primary error, the helper output and a bounded logcat tail
to stderr; it writes no diagnostics directory or files. A successful run prints the serial, the
installed version and the daemon pid. Exit 0 requires every phase to pass. See
[docs/bootstrap.md](docs/bootstrap.md) and [boot/README.md](boot/README.md).

## Current limits

- No on-device validation yet; the tests are JVM-only and every Gate 0 item in
  [docs/bootstrap.md](docs/bootstrap.md#gate-0-unverified) is open.
- The V7 application list is not filtered by the device support list yet; the response schema for
  that list is not decoded, so every normalised row is uploaded.
- R8 is off until a signed release APK is verified on a device.
- Task thumbnails read `/data/system_ce/0/snapshots/<id>_reduced.jpg` unverified; icons are the
  fallback.
- There is intentionally no launcher icon and no `MAIN`/`LAUNCHER` activity.

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), build-tools 37.0.0, `minSdk 28`,
Java 17.

## Not in this project

No `tekrootd`, `tekfiled`, `mdmstored`/`mdmserviced`, `cmd_skt`, setuid entry or static C binary;
no `/data/local/tmp/tekit` deployment directory (`deploy.json`, `token`, `update.json`,
`staging/current/previous/incoming`); no root-level `boot/` pnpm workspace or `network` module in
the product.
