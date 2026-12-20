# Build and test

Build the Android APK, run the JVM and host test suites, or prepare a Debug APK for device testing. For the complete distribution archive and its private inputs, see [Release packaging](release.md). For host configuration and operation, see [Boot](../../boot/README.md).

<a id="配置构建环境"></a>

## Build environment

Set `sdk.dir` in `local.properties` at the project root. Use the path to your Android SDK.

```properties
sdk.dir=C:/dev/Android/Sdk
```

From the project root, point the Gradle Wrapper to the JDK that ships with Android Studio. Adjust the path if Android Studio is installed elsewhere.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
```

| Tool or target | Setting | Source |
| --- | --- | --- |
| Gradle | Wrapper 9.9.3 | [Wrapper properties](../../gradle/wrapper/gradle-wrapper.properties) |
| Gradle build process | JVM 25 | [Daemon JVM properties](../../gradle/gradle-daemon-jvm.properties) |
| Build plugins and bytecode | Android Gradle Plugin 9.5.3, Kotlin 2.5.0, Java and Kotlin bytecode target 17 | [Root build](../../build.gradle.kts) · [Version catalog](../../gradle/libs.versions.toml) · individual module builds |
| App Android SDK | `compileSdk = 37`, `compileSdkMinor = 2`, `targetSdk = 37`, `minSdk = 28`, Build Tools 37.0.0 | [App build](../../app/build.gradle.kts) |
| Native build | NDK 30.0.16248370 and Go 1.27.0. Set `GO` to your Go executable if it is outside `C:/Program Files/Go/bin/go.exe`. | [mihomo build](../../mihomo/build.gradle.kts) · [Go module](../../mihomo/src/main/go/go.mod) |
| Host tools | Node.js 20 or later for the boot suite, emulator runner and release packager | [Boot package](../../boot/package.json) · [Emulator runner](emulator.md) · [Release packaging](release.md#build-and-package) |

Gradle resolves plugins and project dependencies from Google, Maven Central and Gradle Plugin Portal. Project dependencies also use Mozilla Maven for GeckoView. The settings file registers the modules and imports the `okhttpLibs` catalog. [Gradle settings](../../settings.gradle.kts) · [OkHttp version catalog](../../okhttp/gradle/libs.versions.toml)

| Dependency | Version | Source |
| --- | --- | --- |
| OkHttp fork and Okio | 5.5.1 and 3.18.2 | [OkHttp version catalog](../../okhttp/gradle/libs.versions.toml) |
| Compose BOM, activity-compose, Lifecycle and core-ktx | 2026.12.00, 1.13.0, 2.11.1 and 1.19.1 | [App build](../../app/build.gradle.kts) |
| Coroutines and kotlinx-serialization-json | 1.11.0 and 1.13.0 | [Protocol build](../../protocol/build.gradle.kts) |
| GeckoView | 161.0.20261130185826, with a separate dependency for each App ABI | [App build](../../app/build.gradle.kts) |
| material-color-utilities, zstd-jni and commons-compress | 6.1.0, 1.6.0-1 and 1.28.0 | [App build](../../app/build.gradle.kts) |

## Build an APK or a release archive

Run the commands from the project root. Debug targets `x86_64` and includes the corresponding GeckoView binary.

```powershell
.\gradlew.bat :app:assembleDebug
```

Release targets `arm64-v8a` and includes the corresponding GeckoView binary. Configure the signing inputs before building. Gradle checks for `develop/release/keystore.properties` before executing a task graph that includes an App Release task. [Signing and private build inputs](release.md#签名与私有构建输入)

```powershell
.\gradlew.bat :app:assembleRelease
```

Gradle writes the APK and `output-metadata.json` to `app/build/outputs/apk/<variant>/`. To build and verify the complete release archive with the signed APK and host tools, run the packager. It writes the archive, checksums and Gitee volumes to `develop/release/out/`. Pass `--skip-build` to reuse an existing signed Release APK and the metadata from its build. [Build and package](release.md#build-and-package)

```powershell
node tools/release/package.js
```

## Run tests

From the project root, use `testDebugUnitTest` for local Android JVM tests, `test` for Kotlin/JVM modules and `jvmTest` for the JVM target of the OkHttp multiplatform module.

```powershell
.\gradlew.bat :protocol:test :activation:testDebugUnitTest :bootstrap:testDebugUnitTest `
  :daemon:testDebugUnitTest :app:testDebugUnitTest :vpn:testDebugUnitTest `
  :mihomo:testDebugUnitTest :rewriter:test :okhttp:jvmTest
```

Run the host installer and Rewriter tests from `boot/`. `npm test` generates `rewriter/mock.data.js` from the root `mock/*.json` inputs with `node scripts/build-mocks.js` and then runs `node --test`. Rewriter tests bind to port `0` for an ephemeral port. [Boot package scripts](../../boot/package.json)

```powershell
Set-Location boot
npm test
```

From the project root, run `node --test tools/emulator/run.test.js` to check the emulator runner's arguments, launch isolation and result handling. For Android behavior such as file descriptor transfer or OEM catalogue field mapping, use the relevant device scenario and its test APKs on an image or device with the matching ABI. Start with the AOSP Android 9 (API 28) image, and use the API 36 image for platform version comparisons. [Android emulator tests](emulator.md)

## Gradle module boundaries

The Gradle root project is `tekit`. The table shows direct project dependencies. An `api` dependency puts its exposed types on the consuming module's compile classpath.

| Module | Build role | Direct project dependencies |
| --- | --- | --- |
| [`:app`](../../app/build.gradle.kts) | Android application containing Primary, Companion, their cross-profile Binder connection and the Compose UX | `:protocol`, `:bridge`, `:activation`, `:vpn`, `:mihomo`, plus `:bootstrap` and `:daemon` (`runtimeOnly`). The Binder fixture also uses `:daemon` through `debugImplementation`. |
| [`:protocol`](../../protocol/build.gradle.kts) | Kotlin/JVM library for endpoints, methods, DTOs, framing, errors, dispatch and `DaemonLaunch` | None |
| [`:bridge`](../../bridge/build.gradle.kts) | Android library for `IDaemonService` and `IDaemonCallback` AIDL | None |
| [`:hidden-api`](../../hidden-api/build.gradle.kts) | Android library of compile-time Android framework stubs | None |
| [`:activation`](../../activation/build.gradle.kts) | Android library for engineering-mode automation and its node and step types | None |
| [`:daemon`](../../daemon/build.gradle.kts) | Android library for the standalone Daemon entry point, request handling and system operations | `:protocol`, `:bridge`, `:hidden-api` (`compileOnly`) |
| [`:bootstrap`](../../bootstrap/build.gradle.kts) | Android library for the standalone Bootstrap entry point and its shell-side Android calls | `:activation`, `:protocol`, `:hidden-api` (`compileOnly`) |
| [`:vpn`](../../vpn/build.gradle.kts) | Android library for the VPN service, configuration, TUN and owner channels, and local management | `:rewriter` (`api`), `:mihomo`, `:protocol` |
| [`:mihomo`](../../mihomo/build.gradle.kts) | Android library for the mihomo Go core and Kotlin JNI interface | None |
| [`:rewriter`](../../rewriter/build.gradle.kts) | Kotlin/JVM library for the device Rewriter server, rules, TLS and forwarding | `:okhttp` (`api`), `:protocol` |
| [`:okhttp`](../../okhttp/build.gradle.kts) | OkHttp fork targeting JVM and Android | `:okhttp-idna-mapping-table` (generator classpath) |
| [`:okhttp-idna-mapping-table`](../../okhttp/idna/build.gradle.kts) | Kotlin/JVM code generator in `okhttp/idna/` | None |
| [`:install-fixture`](../../tools/emulator/install-fixture/build.gradle.kts) | Standalone Android APK used in emulator install scenarios | None |

The `runtimeOnly` declarations package Bootstrap and Daemon in the App APK for `app_process` and keep both implementations off the Release compile classpath. The private Debug services use the [dispatcher fixture](../../daemon/src/debug/kotlin/app/tekit/daemon/RegistryFixtureDispatcher.kt) to run generic calls through Daemon's production dispatcher with simulated handlers. App code uses `:protocol` for message types and `:bridge` for Daemon Binder interfaces. [Process architecture](../architecture/README.md) · [Release keep rules](../../app/proguard-rules.pro)

`VpnConfig` exposes the Rewriter's `LocalPolicy` type, and `RewriterServer` exposes OkHttp types. The VPN module includes the root `mock/` directory as Android assets and compiles the configured Rewriter PEM into `BuildConfig.DEFAULT_REWRITER_PEM`. [VPN build](../../vpn/build.gradle.kts) · [Rewriter build](../../rewriter/build.gradle.kts)

## Native build and R8

In `:mihomo`, `buildMihomoArm64` and `buildMihomoX86_64` run `go build -buildmode=c-shared -tags=with_gvisor,cmfa` with cgo and the Windows NDK's Android API 31 Clang wrappers. `generateMihomoJniLibs` stages both `arm64-v8a` and `x86_64` copies of `libmihomo.so` under `mihomo/build/generated/mihomo/jniLibs/` for the Android variants. The App packages the ABI selected for its variant. The `tekit/mihomo` Go module pins `github.com/metacubex/mihomo v1.19.34`. The native build passes that dependency version to the linker as the core's version string. [mihomo build](../../mihomo/build.gradle.kts) · [Go module](../../mihomo/src/main/go/go.mod)

Release enables R8 code shrinking and optimization with `isMinifyEnabled = true` and `isShrinkResources = false`. Rules come from `proguard-android-optimize.txt` and the [App keep rules](../../app/proguard-rules.pro).

- Keep the `app_process` entry points, Binder and protocol types, and Android components that the manifest resolves by name. Check the APK dependency and keep rule together when adding a name-loaded entry point.
- Keep the serialization lookup entry points and generated serializers. Keep `MihomoCore` and verify native method names and the `resolvePackage` callback signature when changing the JNI interface.
- Daemon and Bootstrap compile against the hidden API stubs. For a new stub, verify the target framework signature and the matching R8 `-dontwarn` rule.
- The rules retain tekit names, `SourceFile` and `LineNumberTable`. Use the mapping file from the same Release build to retrace its stack frames.

When changing Go or the NDK, verify both `libmihomo.so` ABIs and the corresponding App variants.

## Version sources and private inputs

| Value | Source | Build or runtime use |
| --- | --- | --- |
| Product version | `tekitProductVersion` in the [Gradle version catalog](../../gradle/libs.versions.toml) | The [App](../../app/build.gradle.kts) and [Daemon](../../daemon/build.gradle.kts) compile their own `BuildConfig.PRODUCT_VERSION` for attachment and handshake. The App build generates `assets/tekit-version.properties` for each APK variant and the packager reads the signed Release APK's asset. |
| Android package version | `tekitAndroidCode = "110"` and `tekitAndroidName = "tekit"` in the [Gradle version catalog](../../gradle/libs.versions.toml) | Fixed Android package metadata, the Daemon's package checks and the corresponding `output-metadata.json` fields. |
| Rewriter PEM | `develop/release/cert/iflytek.pem` | `BuildConfig.DEFAULT_REWRITER_PEM`, host Rewriter TLS and Boot Network certificate checks |
| OEM MDM SDK fields | `develop/release/mdm-sdk.properties` | `BuildConfig.MDM_SDK_*` fields used by `MdmApi` |

A missing local Rewriter PEM produces an empty `DEFAULT_REWRITER_PEM`. The VPN core requires a valid PEM at startup. Missing MDM SDK properties produce empty fields. [Release preparation](release.md#prepare-a-release) · [Signing and private build inputs](release.md#签名与私有构建输入)
