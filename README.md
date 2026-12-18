# tekit

tekit is one App installation, `app.tekit`, with two per-user placements: the Managed Primary in the
managed profile owns the product UI, product record, setup intent and VPN core; the Companion in the
main user provides the main-user session, forwarder, automatic daemon activation and Assistant entry
and keeps no product file. One uid-1000 `app_process` daemon per instance serves the managed target
and the fixed main-user scope. A managed-only host bootstrap creates or adopts the managed profile,
installs the managed App and starts the daemon.

This directory is a self-contained Gradle project; the build, signing and release inputs live below it.

## Documentation

- [Architecture](docs/architecture/README.md) — the single architecture entry: roles, scopes,
  ownership, primitive composition, business paths and failure boundaries.
- [Documentation map](docs/README.md) — the Primitive/Idea/Architecture/Implementation layers,
  product dimensions and shortest reading paths.
- [Primitives](docs/primitives/README.md) — Android/OEM capabilities, constraints and response
  assets behind the daemon, bootstrap and rewriter.
- [boot/README.md](boot/README.md) — the package-local host installer/rewriter runbook.
- [Release](docs/implementation/release.md) — signing inputs, packaging and upload.
- [AGENTS.md](AGENTS.md) — working rules for agents in this repository.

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
The module graph and toolchain details are in [build](docs/implementation/build.md).

## Release

`node tools/release/package.js` builds and signs `:app:assembleRelease` and writes the composite
package `develop/release/out/tekit-<versionName>-<versionCode>.tar.zst` with its checksum file and
Gitee volumes; it never uploads. Signing inputs, package contents, version files and upload steps
are in [release](docs/implementation/release.md).

## Boot install

The host installer is pure JavaScript (Node.js 20+). It pushes a signed APK and the optional opaque
`appConfig` over adb, then runs the shell-side `tekit-adb` helper for the managed-only bootstrap:
the helper ensures the install whitelist, creates or adopts the managed profile through the uid-1000
helper from the pushed APK, installs `app.tekit` into that profile, grants its storage permissions
and VPN app op, starts the managed Primary with the config, and starts `tekit-daemon` for the
managed target. The host verifies the managed profile marker and the managed App and waits for the
daemon. The main Companion and main-user configuration belong to the App's Companion setup, not to
the host bootstrap.

From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
# source tree: edit boot/config/installer.json and set "apk" to the built APK
node boot/installer/index.js
```

The architecture boundary is in [Bootstrap](docs/architecture/README.md#bootstrap); the device helper
path is in [bootstrap-helper](docs/implementation/bootstrap-helper.md); the full host runbook is
[boot/README.md](boot/README.md).

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), `targetSdk 37`, build-tools 37.0.0,
`minSdk 28`, Java 17.
