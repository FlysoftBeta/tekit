# build

Implementation contract for the Gradle project, module graph, toolchain, R8 rules, version sources
and test commands. The release archive, signing inputs, upload commands and version bump procedure
are in [release.md](release.md); the host boot suite's own build and tests are in
[boot/README.md](../../boot/README.md).

Code: [`settings.gradle.kts`](../../settings.gradle.kts), [`build.gradle.kts`](../../build.gradle.kts),
[`app/build.gradle.kts`](../../app/build.gradle.kts),
[`daemon/build.gradle.kts`](../../daemon/build.gradle.kts),
[`vpn/build.gradle.kts`](../../vpn/build.gradle.kts),
[`proxy/build.gradle.kts`](../../proxy/build.gradle.kts),
[`rewriter/build.gradle.kts`](../../rewriter/build.gradle.kts),
[`adb/build.gradle.kts`](../../adb/build.gradle.kts),
[`bridge/build.gradle.kts`](../../bridge/build.gradle.kts),
[`protocol/build.gradle.kts`](../../protocol/build.gradle.kts),
[`activation/build.gradle.kts`](../../activation/build.gradle.kts),
[`hidden-api/build.gradle.kts`](../../hidden-api/build.gradle.kts),
[`app/proguard-rules.pro`](../../app/proguard-rules.pro),
[`gradle/wrapper/gradle-wrapper.properties`](../../gradle/wrapper/gradle-wrapper.properties),
[`tools/release/package.js`](../../tools/release/package.js).

## Modules

Root project `tekit`; settings includes `:protocol`, `:hidden-api`, `:bridge`, `:activation`,
`:daemon`, `:adb`, `:okhttp`, `:proxy`, `:rewriter`, `:vpn`, `:app` and
`:okhttp-idna-mapping-table` (the `okhttp/idna` directory).

| Module | Type | Dependencies (project) | Contents |
| --- | --- | --- | --- |
| `:protocol` | Kotlin/JVM | none | `Endpoints`, `Methods`, DTOs, frames/errors/dispatch, `DaemonLaunch` |
| `:hidden-api` | Android library | none | Compile-only hidden framework stubs (`IActivityManager`, `IPackageManager`, `IPackageInstaller*`, `IContentProvider`, `UiAutomation`, `ServiceManager`, etc.) |
| `:bridge` | Android library, AIDL | none | `IDaemonService`, `IDaemonCallback` |
| `:activation` | Android library | none | Engineer-mode accessibility automation (`EngineerModeAutomator`, `UiAutomationSource`, node/step types) |
| `:daemon` | Android library | `:protocol`, `:bridge`; `:hidden-api` compileOnly | Daemon entry, runtime, handlers, profile setup, system wrappers |
| `:adb` | Android library | `:activation`, `:protocol`; `:hidden-api` compileOnly | Bootstrap helper and shell APIs |
| `:okhttp` | Kotlin Multiplatform (JVM + Android) | `:okhttp-idna-mapping-table` for generation | OkHttp/Okio fork used by the device rewriter |
| `:proxy` | Android library | none (native Go) | mihomo Go kernel and Kotlin JNI boundary |
| `:rewriter` | Kotlin/JVM | `:okhttp` (api), `:protocol` | Device rewriter server, rules, TLS, relay |
| `:vpn` | Android library | `:rewriter` (api), `:proxy`, `:protocol` | VPN service, profile/config store, owner/TUN channels, local admin |
| `:app` | Android application | `:protocol`, `:bridge`, `:daemon`, `:activation`, `:adb`, `:vpn`, `:proxy` | Compose UI, ProductRuntime, state, bridge provider, logs, update, activation |

`app` depends on `daemon` and `adb` so the Application APK contains the daemon and bootstrap classes
(`app_process` launches them from the installed App path). `:vpn` carries `DEFAULT_REWRITER_PEM`
from `develop/release/cert/iflytek.pem` and adds `mock/` as an asset source. `:rewriter` exposes
OkHttp types through its public `RewriterServer` upstream client.

The `mihomo` native library is built by `:proxy` tasks `buildMihomoArm64` and `buildMihomoX86_64`
using `go build -buildmode=c-shared -tags=with_gvisor,cmfa` with the NDK clang wrappers; the output
is `libmihomo.so` for `arm64-v8a` and `x86_64` under `build/generated/mihomo/jniLibs`. The Go
module is `tekit/mihomo` with `github.com/metacubex/mihomo v1.19.34` and Go 1.27.0.

## Toolchain

| Tool | Version / setting |
| --- | --- |
| Gradle | 9.9.3 (wrapper distribution) |
| Android Gradle Plugin | 9.5.3 |
| Kotlin | 2.5.0 (JVM/`plugin.compose`/`plugin.serialization`) |
| Java | 17 source/target (`JAVA_HOME` at the Android Studio JDK for builds) |
| compileSdk | 37, minor 2 |
| targetSdk | 37 |
| minSdk | 28 |
| Build tools | 37.0.0 |
| NDK | 30.0.16248370 |
| Go | from `GO` when set, else `C:/Program Files/Go/bin/go.exe`; `go.mod` declares 1.27.0 |
| Node.js | 20 or newer for `boot/` and `tools/release/package.js` |
| Kotlin/OkHttp | OkHttp fork 5.5.1, Okio 3.18.2 |
| Compose | BOM `2026.12.00`; activity-compose `1.13.0`; lifecycle `2.11.1`; core-ktx `1.19.1` |
| Coroutines / serialization | `1.11.0` / `1.13.0` (kotlinx-serialization-json) |
| GeckoView | `161.0.20261130185826`; debug `x86_64`, release `arm64-v8a` |
| Other App libraries | material-color-utilities `6.1.0`, zstd-jni `1.6.0-1`, commons-compress `1.28.0` |

`local.properties` holds `sdk.dir` and is gitignored. Gradle repositories are `google()`,
`mavenCentral()`, `gradlePluginPortal()` and `maven("https://maven.mozilla.org/maven2/")`; a
`okhttpLibs` version catalog reads `okhttp/gradle/libs.versions.toml`.

DEBUG builds filter ABIs to `x86_64`; release builds filter to `arm64-v8a`. `compileSdkMinor = 2`
and `buildToolsVersion = "37.0.0"` are set in every Android module.

## R8 and release variant

`app` release sets `isMinifyEnabled = true` and `isShrinkResources = false`, with
`proguard-android-optimize.txt` and `app/proguard-rules.pro`.

The rules:

- keep whole classes under `app.tekit.daemon`, `app.tekit.adb`, `app.tekit.protocol`,
  `app.tekit.activation` and `app.tekit.bridge` (cross-process entrypoints started by class name);
- `-keepnames class app.tekit.** { *; }` and keep `SourceFile`/`LineNumberTable`, so stack traces
  retain source names; the release mapping file retraces line numbers;
- keep the manifest-instantiated components (`TekitApplication`, `MainActivity`, `SettingsActivity`,
  `DockActivity`, `InstallActivity`, `BootReceiver`, `EngineerModeActivationService`, `BridgeProvider`,
  `LogContentProvider`, `TekitVpnService`);
- keep serialization annotations/companions and the generated `$$serializer` classes;
- keep the whole `app.tekit.mihomo.MihomoCore` class for the native owner callback and native
  entrypoints;
- `-dontwarn` every hidden-api stub class listed in `hidden-api`; keep that list equal to the stub
  files.

The release build requires `develop/release/keystore.properties`; a Gradle task graph that contains a
release task of `:app` fails before running when that file is absent. Debug builds do not require
it. A signed release APK and the complete package are produced by
[`tools/release/package.js`](../../tools/release/package.js); see [release.md](release.md).

## Version sources

| Value | File | Consumers |
| --- | --- | --- |
| App `versionCode` / `versionName` | `app/build.gradle.kts` `defaultConfig` | App build, `DaemonVersionCheck.appCode`, `UpdateInstallParams`, release archive name |
| Daemon `VERSION_CODE` / `VERSION_NAME` | `daemon/build.gradle.kts` `buildConfigField` | `DaemonVersion`; `system.hello`/`system.status` |
| `PROTOCOL_VERSION` | `protocol/.../Endpoints.kt` | Bridge attach, handshake |
| Rewriter certificate | `develop/release/cert/iflytek.pem` → `BuildConfig.DEFAULT_REWRITER_PEM` in `:vpn` | Device rewriter, boot-network pinning, host package staging |
| OEM MDM SDK credentials | `develop/release/mdm-sdk.properties` → `BuildConfig.MDM_SDK_*` | `MdmApi` |
| mihomo version | `proxy/src/main/go/go.mod` | Native build `-ldflags` and version string |
| OkHttp version | `okhttp/gradle/libs.versions.toml` | Fork build and version source |

The App and daemon version fields are bumped together (see [release.md](release.md)); the daemon
reports the version compiled into the APK it was started from. `PROTOCOL_VERSION` is a wire constant,
not a release version.

## Build and test commands

From the project root with the Android Studio JDK in `JAVA_HOME`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug
```

For a release APK only (the private signing inputs must exist):

```powershell
.\gradlew.bat :app:assembleRelease
```

The complete signed package (build, verify, stage, archive, volumes) is:

```powershell
node tools/release/package.js
```

`--skip-build` repackages an existing release APK. The script never uploads; upload is a separate
explicit step in [release.md](release.md).

Unit tests:

```powershell
.\gradlew.bat :protocol:test :activation:testDebugUnitTest :adb:testDebugUnitTest `
  :daemon:testDebugUnitTest :app:testDebugUnitTest :vpn:testDebugUnitTest `
  :proxy:testDebugUnitTest :rewriter:test :okhttp:jvmTest
```

Host suite tests:

```powershell
Set-Location boot
node scripts/build-mocks.js
node --test
```

`node scripts/build-mocks.js` regenerates `boot/rewriter/mock.data.js` from `mock/*.json`;
`node --test` runs the installer and rewriter tests (the rewriter tests bind port 0 only). The
`tools/release/package.js` run invokes the mock builder and the APK distribution checks.

Debug and release ABIs: debug `x86_64`, release `arm64-v8a`. The VPN native library is built for
`arm64-v8a` and `x86_64`; the release APK carries the `arm64-v8a` device library.

## Upgrade notes

- A new module is added to `settings.gradle.kts` and `build.gradle.kts` as needed; the App's
  `app_process` entrypoints depend on `:daemon` and `:adb` being implementation dependencies of
  `:app`. A new cross-process class must be kept in the R8 rules by name.
- A version bump changes `app/build.gradle.kts` and `daemon/build.gradle.kts` together; the daemon
  version is compiled into the daemon APK and compared by the App handshake. Do not bump only one.
- `hidden-api` is compile-only in the daemon and bootstrap modules; a new hidden stub needs its
  matching `-dontwarn` rule and the real framework signature must match the target Android releases
  (minSdk 28).
- The Go kernel build relies on the NDK clang wrappers, Go 1.27.0 and `go.mod` mihomo version; a Go
  or NDK change also changes the `libmihomo.so` build. The JNI callback `resolvePackage` must stay
  kept by R8.
- The release certificate exists only in the private `develop/release/cert` directory and is
  compiled into the VPN BuildConfig; a build without it has an empty `DEFAULT_REWRITER_PEM` and a
  core VPN start fails. `release.md` verifies the APK embeds the private key.
- The unit-test task names differ by module type: `:protocol:test`, `:rewriter:test`,
  `:okhttp:jvmTest` for JVM modules; `testDebugUnitTest` for Android library/app modules. The
  `:app` unit tests run on the JVM (JUnit) and do not exercise Android runtime paths.
- Build outputs (`build/`, `develop/release/out/`, `develop/tmp/`) are not committed. The version
  and release package rules are in [release.md](release.md).

## Code paths

| Path | Role |
| --- | --- |
| `settings.gradle.kts`, `build.gradle.kts` | Module list, plugins, repositories |
| `*/build.gradle.kts` | Module configuration and dependencies |
| `gradle/wrapper/gradle-wrapper.properties` | Gradle distribution |
| `gradle/libs.versions.toml`, `okhttp/gradle/libs.versions.toml` | Version catalogs |
| `app/proguard-rules.pro` | R8 keep rules |
| `proxy/src/main/go/*`, `proxy/build.gradle.kts` | Native kernel build |
| `tools/release/package.js` | Release packaging (see [release.md](release.md)) |
| `boot/package.json`, `boot/scripts/build-mocks.js`, `boot/**/test` | Host suite build and tests |
