# tekit ng

Phase 0 Gradle skeleton of the rewritten tekit. The obsolete ng prototype was discarded and none of
its code is reused; every module is empty on purpose.

Architecture and phase plan: [develop/tmp/ng/architecture-plan.md](../develop/tmp/ng/architecture-plan.md).

## Processes

- `tekit-daemon` — the system-side `app_process` daemon (uid 1000), started through
  `app.tekit.daemon.DaemonMain`.
- `tekit-adb` — the shell-side bootstrap helper (`app_process`, uid 2000), started through
  `app.tekit.adb.BootstrapMain` and described in [bootstrap/README.md](bootstrap/README.md).

## Build

`JAVA_HOME` must point at the Android Studio JDK. Gradle discovers the Android SDK through the
gitignored `ng/local.properties` (`sdk.dir=%LOCALAPPDATA%/Android/Sdk`). From `ng/`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :protocol:test :app:assembleDebug
```

## Release

The release APK is signed with the private key described by `develop/release/keystore.properties`
(both the keystore and `develop/release/out/` are gitignored). From `ng/`:

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
node tools/release/package.js
```

`package.js` runs `:app:assembleRelease`, reads `app/build/outputs/apk/release/output-metadata.json`,
verifies the APK with build-tools 37.0.0 `apksigner` against the keystore certificate, and writes
under `../develop/release/out/ng/`:

- `tekit.apk` and `tekit-<versionName>-<versionCode>.apk` — the same signed APK.
- `SHA256SUMS` — `sha256sum -c` format for both APK copies.
- `tekit-<versionName>-<versionCode>.zip` — `tekit.apk`, `SHA256SUMS`, `bootstrap/install.sh` and
  `README.txt` with the version, versionCode, signing certificate SHA-256 and install command.

The script never uploads; uploading is a separate, explicit step. `--skip-build` packages an
existing release APK. Current version: versionCode 55, versionName `2.0.0-ng`. R8 stays off
(`isMinifyEnabled = false`) until the signed APK is verified on a device; `app/proguard-rules.pro`
already holds the keep rules for that pass.

## Versions

- AGP 9.5.3, Kotlin 2.5.0, Gradle 9.9.3.
- `compileSdk = 37`, `compileSdkMinor = 2`, build-tools 37.0.0, `minSdk = 28`, Java 17.
- App `versionCode = 55` and `versionName = "2.0.0-ng"` are provisional until the first ng release.
