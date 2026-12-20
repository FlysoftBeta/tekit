# Bootstrap 实现

Bootstrap 是 tekit 工作资料的建置入口。它通过 Android 9 的平台接口部署 Primary 并检查页面就绪回执。主机单独报告 Daemon 辅助启动结果。主机入口见 [boot/README.md](../../boot/README.md)，发布包见 [release.md](release.md)，Daemon 会话见 [daemon.md](daemon.md)。

## 前检

Bootstrap requires an authorized ADB shell connection. Main User must be in the foreground, running and unlocked with the keyguard dismissed.

[`PrimaryDeployment`](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryDeployment.kt) checks the APK and holds an exclusive device lock and a partial WakeLock during deployment. [Bootstrap preflight](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapPreflight.kt) checks both the 180-second deadline and `WakeLock.isHeld` before profile work, at deployment checkpoints and after the matching Primary receipt. If the WakeLock expires, is lost or cannot be verified, deployment fails and Bootstrap withholds `primary-ready`.

## 输入与安装结果

The device entry point is `BootstrapMain <apk> [--app-config <path>]`. It accepts one base APK for `app.tekit`. When the path is omitted, Bootstrap reads it from `CLASSPATH`. [APK preflight](../../bootstrap/src/main/kotlin/app/tekit/adb/ApkMetadata.kt) checks the full `longVersionCode` against the Primary receipt's range of 1 through 2,147,483,647 before converting it to an integer or changing profile state. Extra APK paths, unknown arguments and duplicate or blank `--app-config` values are errors. Bootstrap exits with 0 on success and 1 on failure.

`--app-config` 是可选的原始字节文件，最大 64 KiB。指定文件缺失、读取失败或超限时，部署在资料校验前失败。Bootstrap 用无折行 Base64 将内容传给 `app.tekit.installer.APP_CONFIG`。Primary 在首次安装时验证并应用有效配置。配置格式与应用时机见 [state.md](state.md)。

## 资料指针

Bootstrap uses the decimal user ID in `Settings.Global.tekit_managed_profile_user` as its sole work profile pointer. When the pointer is absent, it requests a profile from Android, validates the returned user and checks the WakeLock before recording the ID. It reads the pointer back, installs Primary and registers `app.tekit/app.tekit.primary.PrimaryAdminReceiver` as Profile Owner.

If the WakeLock check fails immediately after creation, Bootstrap reports the new user ID and stops before writing the pointer or installing Primary. If installation fails after the pointer is saved, the pointer stays in place. A subsequent deployment requires the selected profile to have the expected active tekit Profile Owner and to be initialized, running and unlocked.

创建资料时，[ManagedProfilePackagePolicy.kt](../../bootstrap/src/main/kotlin/app/tekit/adb/ManagedProfilePackagePolicy.kt) 根据系统包清单和 14 个保留包计算初始排除列表。包名见 [工作资料软件包保留策略](../primitives/07-hidden-api.md#79-工作资料软件包保留策略)。安装契约见 [安装实现](installation.md)。`managedProfile.delete` 在删除匹配的资料后清理指针。删除规则见 [移除实现](removal.md)。

## 部署授权

初装和重跑都要核对工作资料中的 Primary 已启用、版本与输入 APK 一致且安装路径非空。登记或确认 Profile Owner 后，Bootstrap 以已获用户授权的 ADB shell 身份调用 Android 服务。必需授权写入失败或读回不符时，部署报错并在启动 Primary 前结束。

| Android 9 授权项 | 接口与作用域 |
| --- | --- |
| `READ_EXTERNAL_STORAGE`、`WRITE_EXTERNAL_STORAGE` | [包服务](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellPermissions.kt)向工作资料中的 tekit 授予运行时权限，用于文件选择与共享存储。 |
| `WRITE_SECURE_SETTINGS` | 包服务按 development 权限授予。[AOSP 9](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/permission/PermissionManagerService.java#L1343-L1354) 按包保存这项授权，同包在其他用户中的安装也会受影响。 |
| `WRITE_SETTINGS`、VPN 预授权 | [AppOps](../../bootstrap/src/main/kotlin/app/tekit/adb/ShellAppOps.kt) 按工作资料中 tekit 的 UID 和包名设置 `android:write_settings` 与 `android:activate_vpn`。两侧的 Always-on 与 Lockdown 由各自的 VPN 策略管理。 |
| 安装来源 | 在 Android 9 上，Bootstrap 检查目标资料的 `DISALLOW_INSTALL_UNKNOWN_SOURCES` 和 `DISALLOW_INSTALL_APPS`。两项均未设置时为 tekit 配置 `android:request_install_packages`。任一限制生效时，Bootstrap 报告限制，保留当前模式并继续启动 Primary。见[域内安装与卸载](installation.md#域内安装与卸载)。 |

安装来源授权允许发起安装请求。静默安装资格由 Android 的安装会话判定。[`INSTALL_PACKAGES`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/res/AndroidManifest.xml#L2660-L2661) 属于签名或特权权限，ADB 的运行时授权接口无法授予它。

## Primary 就绪

接收安装配置的 `SettingsActivity` 要求外部调用方持有 `android.permission.DUMP`。ADB shell 可携带安装参数直接启动该页面。普通启动器通过 `MainActivity` 打开应用，Primary 使用新的显式 Intent 进入设置页。

Bootstrap 以 ADB shell 身份调用 [Android 9 的 `IActivityManager.startActivityAsUser`](../primitives/09-system-context.md#android-9-的-adb-shell-调用)，向目标资料中的 `app.tekit/.SettingsActivity` 发送显式 Intent。Intent 使用 `NEW_TASK`、`CLEAR_TOP` 和 `SINGLE_TOP`，携带本次启动请求和可选安装配置。请求绑定资料用户与 APK 版本。

启动调用和等待匹配回执共用 30 秒期限。系统报告启动成功、任务移到前台、请求交给栈顶实例或暂缓切换应用时，Bootstrap 继续等待回执。其他返回码使部署失败，错误包含目标组件、资料用户和系统返回码。

设置页处理安装配置后，在生命周期达到 `RESUMED`、窗口有焦点、产品记录已加载且当前资料已解锁时，核对资料指针与管理权限后发布内存回执。读取时，Provider 先验证调用者是 ADB shell，再以本侧身份复查资料指针与管理权限。回执的读取权限、格式及有效期见 [Bootstrap 回执](protocol.md#bootstrap-回执)。

首次安装时，有效的安装配置须保存并发布后才允许返回本次回执。保存失败时，Primary 显示错误，Bootstrap 等待回执超时。已有产品记录和无效配置的处理见[状态与配置](state.md)。

设置页收到新的启动请求时取消前一次等待。窗口重建沿用该请求的就绪截止时间。重复发布同一请求的回执时，保留首次发布的有效期。

Bootstrap 读取匹配回执后输出 `primary-ready`。主机核对回执、资料指针和安装结果。回执超时或不匹配属于正式部署失败。

## Daemon 辅助启动

Bootstrap 输出 `primary-ready` 后，使用工程模式尝试启动面向该资料的 Daemon，等待同名进程最多 60 秒，并输出独立的 `daemon-assist` 结果。辅助启动失败时设备端记录警告。主机在收到有效的就绪结果后遇到辅助启动超时、失败、结果缺失或复查未观察到同名进程时，将 `daemon` 阶段记为警告。主机以 Primary 部署及安装复核作为完成依据，并将 Daemon 会话状态报告为未知。RPC 可用性由 Primary 与 Daemon 的会话建立决定。

## 管理入口权限

Primary 的设置、安装和 Dock 要求当前用户与工作资料指针一致。入口验证当前工作资料中的 Profile Owner 身份和活动管理员组件，并确认该组件有权读取本资料的常开 VPN 策略。Companion 的 Assistant 跳转和 VPN 入口独立验证 Main User 的 Device Owner 或 Profile Owner 身份、活动管理员组件及本用户的 VPN 策略读取权限。受限入口查询失败或权限不足时转入只读状态页。主侧页面提示由设备管理员重新安装域外应用并核对 Main User 授权。身份校验见 [ManagementAuthority.kt](../../app/src/main/kotlin/app/tekit/ManagementAuthority.kt)，窗口访问规则见 [ManagementUiAccess.kt](../../app/src/main/kotlin/app/tekit/ui/ManagementUiAccess.kt)。

## 诊断与代码位置

主机安装器报告失败阶段、设备端输出和筛选后的 `logcat`。设备端部署成功时清理位于 `/data/local/tmp` 的输入 APK。主机也清理它在该目录暂存的 APK 与配置文件。

入口见 [BootstrapMain.kt](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)，设备端回执见 [PrimaryStartup.kt](../../bootstrap/src/main/kotlin/app/tekit/adb/PrimaryStartup.kt)。
