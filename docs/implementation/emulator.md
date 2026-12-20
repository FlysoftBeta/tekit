# Android 模拟器测试

从项目根目录运行 [模拟器运行器](../../tools/emulator/run.js)。需要 Node.js 20 或更新版本、Android SDK 的 Emulator 与 Platform Tools，以及本地配置好的测试 AVD。SDK 路径依次取 `--sdk`、`ANDROID_HOME`、`ANDROID_SDK_ROOT` 和 `local.properties` 的 `sdk.dir`。编译环境见[编译与测试](build.md)。

| AVD | Android 版本 | 验证范围 |
| --- | --- | --- |
| `tekit28_test` | Android 9 / API 28，Google APIs `x86_64` | Android 9 平台行为。Google APIs 镜像与纯 AOSP 镜像属于不同的测试环境。 |
| `tekit36` | API 36 | API 36 平台行为。 |

应用清单测试使用 Android 管道验证 GZIP 上传解码、大小限制和文件描述符生命周期。目录同步测试使用 Android 的 `ContentValues`、`MatrixCursor` 和 Provider 测试替身，覆盖同步计划、应用变更、自身条目、失败重试与游标字段处理。实际 OEM MDM Provider 的调用与权限需要在装有该服务的设备上验证。

## 启动检查

运行器启动一台无窗口的只读实例，关闭快照并使用软件图形渲染。它按分配的模拟器序列号核对 AVD 名称、启动完成标记、API 级别和 Android 系统包可查询性。每次运行结束时只清理本次启动的进程。

```powershell
node tools/emulator/run.js --avd tekit28_test --smoke
node tools/emulator/run.js --avd tekit36 --smoke
```

`tekit28_test` 每次从系统镜像初始化独立的 `userdata`，文件位于 `develop/tmp/emulator-userdata-*`。这可避免复用 AVD 的数据镜像时出现的 ADB 离线问题。需要为完整数据分区留出磁盘空间，并为首次初始化留出启动时间。运行器停掉模拟器后会删除本次的数据目录。

串行启动测试实例。启动超过 `--boot-timeout` 时，运行器返回非零退出码并输出最后一次启动检查和模拟器日志尾部。默认启动期限为 240 秒。若 Windows WHPX 上 ADB 长时间离线，先等运行器退出，再用 `adb devices -l` 核对上一次的序列号是否已经消失。

## 运行设备侧测试

在配置好构建环境后编译 daemon 测试 APK。把 `--avd` 设为需要验证的测试设备。

```powershell
.\gradlew.bat :daemon:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_test `
  --test-apk daemon/build/outputs/apk/androidTest/debug/daemon-debug-androidTest.apk `
  --runner app.tekit.daemon.test/androidx.test.runner.AndroidJUnitRunner
```

需要单独安装被测应用时，加上 `--target-apk <file>`。`--test-timeout` 设置 instrumentation 期限，默认为 180 秒。运行器输出 instrumentation 结果，测试运行成功且至少一项通过时返回成功。

Android 9 的 Daemon 测试包含 [实例锁用例](../../daemon/src/androidTest/kotlin/app/tekit/daemon/DaemonLockInstrumentedTest.kt)。普通测试进程先绑定 `app.tekit.daemon` 作为持有者，检查探测连接只产生 EOF、交接只发送一次 `0x59`，并验证持续占锁时接管超时。测试进程无法绑定时用例直接失败。UID 1000 的请求鉴权、持有者实际退出和新进程启动需在目标设备验证。

## Android 9 工作资料建置

在 `tekit28_test` 的临时数据分区中执行。测试使用普通 ADB shell 和 Debug APK，主用户无需安装 tekit。

```powershell
.\gradlew.bat :app:assembleDebug
node tools/emulator/run.js --avd tekit28_test --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk
```

[设备测试入口](../../bootstrap/src/debug/kotlin/app/tekit/adb/ManagedProfileSmokeMain.kt) 与 Bootstrap 共用 [`PrimaryDeployment`](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeployment.kt)。用例从空指针开始，经过部署锁和 WakeLock、解锁检查、资料创建、APK 安装、Profile Owner 登记、[部署授权](bootstrap-helper.md#部署授权)和设置页就绪回执。系统包集合按镜像提供的包和 14 项保留清单核对。测试在授权前后核对工作资料的安装限制和安装来源 AppOp。OEM 重装前置操作和 Daemon 辅助启动仅由正式入口执行。

只提供 Debug APK 或运行域内安装用例时，测试覆盖同一工作资料中的三次启动。

1. 初装携带 Base64 编码的 `{"autoActivation":false}` 安装配置，等待设置页就绪。
2. 设置页处于前台时，发送独立的启动请求，收到本次请求的回执后输出 `MANAGED_PROFILE_RELAUNCH_OK`。
3. 重新读取工作资料指针，核对用户 ID 后通过 `PackageInstaller` 重装同一个 APK。测试复核版本和部署授权，传入默认配置 `{}`，等待新的回执后输出 `MANAGED_PROFILE_REINSTALL_OK`。

运行器依次检查初装的 `primary-ready`、热启动标记、重装的 `primary-ready` 和重装完成标记，并核对每次部署的用户 ID 和版本与最终报告一致。双用户用例通过 Debug 偏好初始化入口转到设置页，仅部署一次，随后按原指针复查资料归属、管理身份和可用性。

## Android 9 域内安装受限

使用同一调试签名构建三个 APK。[安装样本](../../tools/emulator/install-fixture/src/main/AndroidManifest.xml) 没有代码、组件或权限。这个用例和 `--vpn-smoke` 分开运行。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :install-fixture:assembleDebug
node tools/emulator/run.js --avd tekit28_test --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --blocked-install-apk tools/emulator/install-fixture/build/outputs/apk/debug/install-fixture-debug.apk
```

运行器将样本推送到模拟器的临时目录，在新建的工作资料内运行[安装用例](../../app/src/androidTest/kotlin/app/tekit/primary/apps/ProfileInstallInstrumentedTest.kt)。用例先读回 Primary 保存的自动激活偏好，确认初装写入的关闭值在重装后得到保留。用例要求 Primary 是未关联的 Profile Owner，Daemon 未连接，资料有 `DISALLOW_INSTALL_UNKNOWN_SOURCES` 限制，且 tekit 缺少安装来源授权。

Primary 通过 `InstallPackages.prepare` 和 `ProfileApps.install` 提交安装请求。用例要求返回安装来源受限错误、未调用确认回调，且 `PackageManager` 与域内应用列表均查不到样本。运行器检查 `tekitProfileInstall=blockedByPolicy`、instrumentation 成功结果和 Main User 中 tekit 与样本均未安装。

<a id="android-9-域内安装确认"></a>

## Android 9 install, uninstall and reinstall in My Apps

Run the three Debug APKs from the restricted install test in a fresh, disposable Managed Profile.

```powershell
node tools/emulator/run.js --avd tekit28_test --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --confirmed-install-apk tools/emulator/install-fixture/build/outputs/apk/debug/install-fixture-debug.apk
```

The Google APIs image uses `com.google.android.packageinstaller` for system confirmation. After checking the profile’s retained system packages, the runner enables that installer in the test profile. Primary runs as an unaffiliated Profile Owner, with Daemon disconnected.

[ProfileInstallInstrumentedTest](../../app/src/androidTest/kotlin/app/tekit/primary/apps/ProfileInstallInstrumentedTest.kt) checks the fixture’s debug signature, package name, version and label. It requires an APK with no code, permissions or components. The test administrator temporarily changes only its own [install-source restriction](../primitives/03-install.md#工作资料的安装策略) and restores it on exit. Restrictions from another authority fail the test.

The test uses the English system UI. UI Automator selects tekit as an installation source in Android Settings and verifies the installer package and fixture label before confirming installation.

1. Check the installed version in `PackageManager` and the profile app list.
2. Open **My Apps (我的应用)**, locate the fixture by label, package and version, and confirm removal in the system dialog. Check the result on the page and verify that the package is absent.
3. Reinstall the fixture while the original settings task is in the background. Bring that task forward and check that the same activity lists the fixture without reporting the earlier uninstall as unsuccessful.

The runner requires `tekitProfileInstall=confirmedByUser`, `tekitProfileUninstall=passed` and a passing instrumentation result. It checks that the fixture is installed in the Managed Profile and that Main User has neither tekit nor the fixture.

## Android 9 双用户状态共享与 VPN 配对

在工作资料建置测试中附加 App 测试 APK。运行器先确认 tekit 仅安装在工作资料中，随后在本次临时镜像的 Main User 中启用同一 Debug APK，登记测试用 Profile Owner 并运行跨资料用例。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_test --managed-profile-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Debug 启动器在新资料中将自动激活偏好设为开、VPN 偏好设为关，并将启动请求交给正式设置页。Primary 返回就绪回执后，用例从设置的「维护 → 运行状态 → 向域外共享状态」发起配对，从 Companion 的「域外 VPN → 查看域内状态」查看结果。

用例第一次在 Companion 取消确认，检查 Primary 显示未共享、Companion 显示配对指引、持久读授权为空且 VPN 未配对。再次发起并在双方确认后，用例核对 Companion 显示的偏好、正式 Provider 的返回值和单条 URI 的持久读权限。

Companion 保持共享页在前台。测试从首次查询的游标中取得只读 Binder，关闭游标，向 Primary 主进程的 Debug 接收器发送固定请求，由 Primary 保存关闭自动激活的偏好。用例核对同一页面自动刷新后的两项偏好、同一 Binder 的读数和 Provider 返回值，并检查授权 URI、读写权限和持久化时间保持一致。此时 VPN 尚未配对。

默认用例在 VPN 配对前检查两种暂时不可用的情况。

- 工作资料停止时，Companion 前台页面隐藏两项偏好，原 Binder 调用抛出 `RemoteException`。资料重新启动并解锁后，页面自动显示保存值，测试通过原 URI 取得新的只读 Binder。
- 测试将 tekit 工作资料指针临时指向另一个用户 ID，检查 Primary 拒绝原 URI 的查询和已取得的 Binder 调用，Companion 隐藏两项偏好并保留撤销入口。恢复指针后，同一 Binder 可读取保存值。

每次恢复后，测试核对 Provider 返回值及原只读授权的 URI 和持久化时间。用例还在已运行的 Primary 中检查指针错配时的设置入口。界面只能显示工作资料重装指引，恢复指针后可重新打开设置。运行器要求 `tekitProfileAvailabilitySmoke=passed`、`tekitPrimaryPointer=passed` 和 instrumentation 成功结果。`--vpn-smoke` 在工作资料持续运行时检查两侧 VPN。

两种用例随后通过 VPN 确认页配对，核对 Companion 经 Binder 收到 `vpnWanted=false`，且 VPN 服务处于停止状态。测试分别从两侧撤销状态共享。

1. Companion 撤销后，双方再次在界面确认。新授权只允许读取新的状态 URI，首次授权的 URI 应拒绝查询。
2. Primary 撤销后，Companion 回到配对指引，两次授权的 URI 均应拒绝查询。

每次撤销后，测试检查已取得的状态 Binder 抛出 `SecurityException`，Companion 的持久状态授权和偏好显示已清空，VPN 的读授权和 Binder 会话继续有效，VPN 服务保持停止。两种模式都要求收到 `tekitStatusReader=passed`。自动激活只验证偏好读写。

## Android 9 双侧 VPN 策略与 TUN 交接

在双用户用例上显式添加 `--vpn-smoke`。此选项只适用于 `tekit28_test` 的临时数据分区，要求同时提供 Debug APK 和对应的测试 APK。

```powershell
node tools/emulator/run.js --avd tekit28_test --managed-profile-smoke --vpn-smoke `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Primary 在 VPN 配对后和状态共享撤销后各开关一次 VPN。第一轮检查 Companion 前台页面与 Provider 返回的 VPN 偏好都随开关变化，自动激活保持关闭，状态 URI、只读权限和持久化时间保持不变。第二轮检查 VPN 独立运行，状态共享授权保持为空。

每轮启动时，两侧分别读取本用户的 Always-on VPN 包名、Lockdown 和 VPN 授权，并检查服务运行状态。Companion 等待 Primary 确认已接管本次转发 TUN。关闭开关后，两侧检查服务停止和策略撤回。测试通过需要收到 `tekitVpnSmoke=passed` 和 instrumentation 成功结果。该用例不发送业务请求，TUN 交接确认仅证明描述符已交付并挂载。

## 单用户管理权限、启动回执与 URI 授权

App 测试需要同时安装 Debug APK 和测试 APK。将 `--avd` 设为 `tekit28_test` 或 `tekit36`，逐台运行。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
node tools/emulator/run.js --avd tekit28_test `
  --target-apk app/build/outputs/apk/debug/app-debug.apk `
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk `
  --runner app.tekit.test/androidx.test.runner.AndroidJUnitRunner
```

单用户用例要求 Main User 中的 tekit 未登记为管理员。测试分别打开域外 VPN 和状态共享页面，检查页面只显示管理权限缺失和重装指引，且进程的 VPN 模式为 `DISABLED`。

启动回执测试在 Main User 验证普通应用调用被拒绝、shell 可查询、资料用户不匹配时读不到回执。匹配的资料用户由内存记录模拟。

状态共享测试启动独立 UID 的测试 Activity。它向正式 Provider 查询，验证拿到 Android URI 读授权的异包调用方也会被拒绝。Debug 专用 Provider 提供固定的偏好数据，用于验证读授权的精确路径、持久化、游标内容和撤销。两个 APK 位于同一 Android 用户，跨资料用例在缺少工作资料参数时跳过。
