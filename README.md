# tekit

tekit is one signed APK installed in the main user and the managed profile, one uid-1000
`app_process` daemon serving the managed App and the fixed main-user scope, and one shell-side
bootstrap helper. This directory is a self-contained Gradle project; the build, signing and release
inputs live below it.

## Documentation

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

The host installer is pure JavaScript (Node.js 20+). From the project root:

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json
node boot/installer/index.js
```

The first-install intent and phases are in [first install](docs/idea/first-install.md); the device
helper path is in [bootstrap-helper](docs/implementation/bootstrap-helper.md); the host runbook is
[boot/README.md](boot/README.md).

## Versions

AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3; `compileSdk 37` (minor 2), `targetSdk 37`, build-tools 37.0.0,
`minSdk 28`, Java 17.
