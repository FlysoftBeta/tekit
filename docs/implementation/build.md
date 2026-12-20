# 编译与测试

本页用于配置 Windows 构建环境、编译 Android APK 和运行本地测试。完整归档、签名输入和分发命令见[发布](release.md)。主机端的运行与配置见 [boot/README.md](../../boot/README.md)。

## 配置构建环境

在项目根目录的本地 `local.properties` 中设置 `sdk.dir`，将下例路径替换为本机 Android SDK 目录。

```properties
sdk.dir=C:/dev/Android/Sdk
```

以 Android Studio 自带的 JDK 启动 Gradle Wrapper。Gradle 守护进程的 JVM 版本与产物的字节码目标分别由各自的配置确定。

| 项目 | 当前配置 | 配置来源 |
| --- | --- | --- |
| Gradle | Wrapper 9.9.3 | [gradle-wrapper.properties](../../gradle/wrapper/gradle-wrapper.properties) |
| Gradle 守护进程 | JVM 25 | [gradle-daemon-jvm.properties](../../gradle/gradle-daemon-jvm.properties) |
| 插件与编译目标 | Android Gradle Plugin 9.5.3，Kotlin 2.5.0，Java/Kotlin 字节码目标 17 | [build.gradle.kts](../../build.gradle.kts)、[gradle/libs.versions.toml](../../gradle/libs.versions.toml)、各模块构建文件 |
| App 的 Android SDK | `compileSdk = 37`、`compileSdkMinor = 2`、`targetSdk = 37`、`minSdk = 28`、Build Tools 37.0.0 | [app/build.gradle.kts](../../app/build.gradle.kts) |
| 原生内核 | NDK 30.0.16248370、Go 1.27.0。Windows 下通过环境变量 `GO` 指定 Go 可执行文件，默认使用 `C:/Program Files/Go/bin/go.exe` | [mihomo/build.gradle.kts](../../mihomo/build.gradle.kts)、[go.mod](../../mihomo/src/main/go/go.mod) |
| 主机工具 | Node.js 20 或更新版本，用于主机端和发布打包 | [boot/package.json](../../boot/package.json)、[发布](release.md#build-and-package) |

[settings.gradle.kts](../../settings.gradle.kts) 注册模块和依赖仓库。插件从 Google、Maven Central 和 Gradle Plugin Portal 解析；项目依赖还可从 Mozilla Maven 仓库解析。`okhttpLibs` 版本目录取自 [okhttp/gradle/libs.versions.toml](../../okhttp/gradle/libs.versions.toml)。

| 依赖 | 版本 | 配置来源 |
| --- | --- | --- |
| OkHttp 分支、Okio | 5.5.1、3.18.2 | [okhttp/gradle/libs.versions.toml](../../okhttp/gradle/libs.versions.toml) |
| Compose BOM、activity-compose、Lifecycle、core-ktx | 2026.12.00、1.13.0、2.11.1、1.19.1 | [app/build.gradle.kts](../../app/build.gradle.kts) |
| Coroutines、kotlinx-serialization-json | 1.11.0、1.13.0 | [protocol/build.gradle.kts](../../protocol/build.gradle.kts) |
| GeckoView | 161.0.20261130185826，按 App 构建变体选取 ABI | [app/build.gradle.kts](../../app/build.gradle.kts) |
| material-color-utilities、zstd-jni、commons-compress | 6.1.0、1.6.0-1、1.28.0 | [app/build.gradle.kts](../../app/build.gradle.kts) |

## 选择构建产物

在项目根目录运行。Debug APK 面向 `x86_64`，包含该 ABI 的 GeckoView。

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug
```

单独编译签名 APK 时选用 Release。该变体面向 `arm64-v8a`，包含对应的 GeckoView。配置 [release 签名输入](release.md#签名与私有构建输入)后运行。

```powershell
.\gradlew.bat :app:assembleRelease
```

Gradle 将 APK 与 `output-metadata.json` 写入 `app/build/outputs/apk/<variant>/`。当任务图包含 `:app` 的 Release 任务时，Gradle 在执行任务前检查 `develop/release/keystore.properties` 是否存在。

组合发布包由下列命令生成，包含签名 APK、主机端组件、归档校验和 Gitee 分卷。复用已编译的 Release APK 时传入 `--skip-build`。参见[构建与打包](release.md#build-and-package)。

```powershell
node tools/release/package.js
node tools/release/package.js --skip-build
```

## 运行本地测试

需要验证 Android 文件描述符或 OEM 目录字段映射时，按[模拟器测试](emulator.md)编译并运行独立测试 APK。优先在 Android 9 上验证，再用 API 36 复查版本差异。运行器本身的参数、启动隔离和结果判定用 `node --test tools/emulator/run.test.js` 验证。

从项目根目录串行执行 Gradle。Android 模块的 `testDebugUnitTest` 是本地 JVM 单测，设备侧运行需在匹配 ABI 的真机或模拟器验证。Kotlin/JVM 模块用 `test`，OkHttp 多平台模块的 JVM 目标用 `jvmTest`。

```powershell
.\gradlew.bat :protocol:test :activation:testDebugUnitTest :bootstrap:testDebugUnitTest `
  :daemon:testDebugUnitTest :app:testDebugUnitTest :vpn:testDebugUnitTest `
  :mihomo:testDebugUnitTest :rewriter:test :okhttp:jvmTest
```

主机端测试覆盖 installer 和 rewriter。先用 `boot/scripts/build-mocks.js` 从 `mock/*.json` 生成 `boot/rewriter/mock.data.js`，再运行 Node.js 测试。Rewriter 测试使用端口 `0` 获取临时端口。`npm test` 在 `boot/` 下执行相同流程。

```powershell
Set-Location boot
node scripts/build-mocks.js
node --test
```

## 确定模块边界

Gradle 根项目名为 `tekit`。下表列出直接项目依赖，`api` 表示依赖类型也进入调用方的编译类路径。

| 模块 | 类型和职责 | 直接项目依赖 |
| --- | --- | --- |
| [`:protocol`](../../protocol/build.gradle.kts) | Kotlin/JVM，端点、方法、DTO、帧、错误、分发和 `DaemonLaunch` | 无 |
| [`:hidden-api`](../../hidden-api/build.gradle.kts) | Android 库，供编译使用的隐藏框架接口桩 | 无 |
| [`:bridge`](../../bridge/build.gradle.kts) | Android 库和 AIDL，`IDaemonService`、`IDaemonCallback` | 无 |
| [`:activation`](../../activation/build.gradle.kts) | Android 库，工程模式页面自动化及其节点、步骤类型 | 无 |
| [`:daemon`](../../daemon/build.gradle.kts) | Android 库，daemon 入口、请求处理、受管资料配置和系统接口 | `:protocol`、`:bridge`、`:hidden-api`（`compileOnly`） |
| [`:bootstrap`](../../bootstrap/build.gradle.kts) | Android 库，设备侧 bootstrap 和 shell 接口 | `:activation`、`:protocol`、`:hidden-api`（`compileOnly`） |
| [`:okhttp-idna-mapping-table`](../../okhttp/idna/build.gradle.kts) | Kotlin/JVM，生成 OkHttp IDNA 映射表，目录为 `okhttp/idna/` | 无 |
| [`:okhttp`](../../okhttp/build.gradle.kts) | Kotlin Multiplatform（JVM、Android），供设备 rewriter 使用的 OkHttp 分支 | `:okhttp-idna-mapping-table`（生成任务） |
| [`:rewriter`](../../rewriter/build.gradle.kts) | Kotlin/JVM，设备侧 rewriter 服务端、规则、TLS 和转发 | `:okhttp`（`api`）、`:protocol` |
| [`:mihomo`](../../mihomo/build.gradle.kts) | Android 库，mihomo Go 内核及 Kotlin JNI 接口 | 无 |
| [`:vpn`](../../vpn/build.gradle.kts) | Android 库，VPN 服务、配置存储、owner/TUN 通道和本地管理 | `:rewriter`（`api`）、`:mihomo`、`:protocol` |
| [`:app`](../../app/build.gradle.kts) | Android application with Primary, Companion and the Compose UX | `:protocol`, `:bridge`, `:activation`, `:vpn`, `:mihomo`, plus `:bootstrap` and `:daemon` at runtime |

`:app` declares `:bootstrap` and `:daemon` as `runtimeOnly`. Gradle packages their entry points in the APK for `app_process` and keeps both implementations off the App compile classpath. The App uses `:protocol` for message types and `:bridge` for Daemon Binder interfaces. [R8 rules](../../app/proguard-rules.pro) preserve the entry points in release builds.

The `RewriterServer` client API exposes OkHttp types. `:vpn` includes the root `mock/` directory in Android assets and generates `BuildConfig.DEFAULT_REWRITER_PEM` from the [private build inputs](release.md#签名与私有构建输入).

## 维护原生内核和 R8 规则

`:mihomo` 的 `buildMihomoArm64` 与 `buildMihomoX86_64` 使用 Windows NDK 的 Android API 31 clang 包装器，以 `go build -buildmode=c-shared -tags=with_gvisor,cmfa` 生成 `libmihomo.so`。`generateMihomoJniLibs` 汇集 `arm64-v8a` 和 `x86_64` 到 `mihomo/build/generated/mihomo/jniLibs/`，作为各变体的 JNI 源目录。Go 模块为 `tekit/mihomo`，上游内核版本由 [go.mod](../../mihomo/src/main/go/go.mod) 中的 `github.com/metacubex/mihomo v1.19.34` 决定，并通过链接参数写入内核版本字符串。

Release 启用 R8 收缩和优化，`isMinifyEnabled = true`、`isShrinkResources = false`，规则来自 `proguard-android-optimize.txt` 和 [app/proguard-rules.pro](../../app/proguard-rules.pro)。

- `app.tekit.daemon`、`app.tekit.adb`、`app.tekit.protocol`、`app.tekit.activation`、`app.tekit.bridge` 的类和成员整体保留。新增按类名加载的跨进程入口时同步核对 APK 依赖和保留规则。
- Manifest 中由 Android 实例化的组件按名保留，包括应用与活动类、`BootReceiver`、`EngineerModeActivationService`、`BridgeProvider`、`LogContentProvider` 和 `TekitVpnService`。
- 序列化注解、`Companion`、`serializer` 查找入口以及生成的 `$$serializer` 类有专门的保留规则。
- `app.tekit.mihomo.MihomoCore` 整体保留。变更 JNI 接口时，同步核对原生入口与 `resolvePackage` 回调的名称及签名。
- 隐藏 API 桩通过 `compileOnly` 供 daemon 和 bootstrap 编译。添加桩时同步维护对应 `-dontwarn`，并核对目标 Android 系统提供的框架签名。
- `-keepnames class app.tekit.** { *; }` 保留可读名称，`SourceFile` 和 `LineNumberTable` 保留定位信息。用同一次 Release 的 R8 mapping 文件还原堆栈行号。

新增模块时在 `settings.gradle.kts` 注册，并按需维护根插件与依赖配置。升级 Go 或 NDK 时验证两种 ABI 的 `libmihomo.so` 及对应的 App 变体。

## 核对构建输入与版本来源

| 值 | 来源 | 用途 |
| --- | --- | --- |
| App 版本 | [app/build.gradle.kts](../../app/build.gradle.kts) 的 `versionCode`、`versionName` | APK 元数据、App 握手、`UpdateInstallParams`、归档命名 |
| Daemon 版本 | [daemon/build.gradle.kts](../../daemon/build.gradle.kts) 的 `VERSION_CODE`、`VERSION_NAME` | `DaemonVersion` 在 `system.hello` 和 `system.status` 报告实际运行的构建身份 |
| Rewriter PEM | `develop/release/cert/iflytek.pem` | `:vpn` 的 `BuildConfig.DEFAULT_REWRITER_PEM`、主机侧 TLS 和 Boot Network 证书校验 |
| OEM MDM SDK 字段 | `develop/release/mdm-sdk.properties` | `:app` 的 `BuildConfig.MDM_SDK_*`，由 `MdmApi` 使用 |

App 和 daemon 的发布版本需要同步调整，见[同步版本与准备发布](release.md#同步版本与准备发布)。本地缺少 Rewriter PEM 时，Gradle 为 `DEFAULT_REWRITER_PEM` 生成空字符串，核心 VPN 启动需要有效的 PEM。构建输出、`develop/release/out/` 与 `develop/tmp/` 均为本地目录。
