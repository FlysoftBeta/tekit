# Bootstrap 实现

Android 负责创建工作资料并登记 Profile Owner。Bootstrap 验证管理员已注册的资料，部署 Primary 并核对其页面就绪回执。主机检查资料标记和安装结果，单独报告 Daemon 辅助启动的观察结果。Companion 的安装和主用户配置由 `companion.setup` 负责。主机入口见 [boot/README.md](../../boot/README.md)，构建与发布包见 [release.md](release.md)，Daemon 的附着与会话见 [daemon.md](daemon.md)。

## 管理员注册

Main User 的「tekit 管理员部署」入口实现在 [ProfileProvisioningActivity.kt](../../app/src/main/kotlin/app/tekit/primary/ProfileProvisioningActivity.kt)。用户确认后，入口要求设备支持 `FEATURE_MANAGED_USERS`，`UserManager.userProfiles` 仅包含当前用户，且 `DevicePolicyManager.isProvisioningAllowed(ACTION_PROVISION_MANAGED_PROFILE)` 返回 `true`。启动前要求当前为 Main User、该用户已解锁且锁屏已关闭。入口仅启动系统应用的注册 Activity，并传入 `app.tekit/app.tekit.primary.PrimaryAdminReceiver` 作为管理员组件。系统决定工作资料初始启用的系统软件包集合。已有资料时入口拒绝发起注册。出现移除现有工作资料的系统提示时应取消部署。

[工作资料软件包保留策略](../primitives/07-hidden-api.md#79-工作资料软件包保留策略)及其参数计算仅用于参考和单元测试。参数计算位于 [ManagedProfilePackagePolicy.kt](../../daemon/src/test/kotlin/app/tekit/daemon/profile/ManagedProfilePackagePolicy.kt)，部署产物只使用 Android 系统提供的初始软件包集合。

系统 Activity 的成功结果表示 Android 已接受请求。收到注册完成回调后，[PrimaryAdminReceiver.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryAdminReceiver.kt) 核对当前资料的 Profile Owner、活动管理员组件与资料类型，启用资料并在该资料内停用管理员部署入口。管理员完成系统配置、启用并解锁工作资料后，才运行 Bootstrap。公开平台接口见 [DPC 工作资料注册](../primitives/07-hidden-api.md#78-dpc-工作资料注册)。

## 前检

使用者在设备上解锁 Main User 和工作资料、关闭锁屏、停留在 Main User，并授权 ADB 连接。主机要求选定设备在 ADB 中处于 `device` 状态，并在推送前和调用 Bootstrap 前等待 Main User 运行且已解锁、锁屏未显示。若窗口策略输出没有可识别的锁屏状态，主机将锁屏确认交给设备端。

设备端要求前台用户为 Main User，该用户已运行且解锁，窗口服务确认锁屏已关闭。Bootstrap 在读取 APK 元数据前、配置安装条件前和启动 Primary 前检查该状态。状态不符合或查询失败时终止正式部署。

## 输入与安装结果

设备端入口 `BootstrapMain <apk> [--app-config <path>]` 接收一个包名为 `app.tekit` 的基准 APK。省略 APK 参数时，从 `CLASSPATH` 取路径。多余的 APK 参数、未知参数、重复或空白的 `--app-config` 均使入口退出 1，成功退出 0。

`--app-config` 是可选的原始字节文件，最大 64 KiB。指定文件缺失、读取失败或超限时，部署在资料校验前失败。Bootstrap 用无折行 Base64 将内容传给 `app.tekit.installer.APP_CONFIG`。Primary 在首次安装时验证并应用有效配置。配置格式与应用时机见 [state.md](state.md)。

部署依次确认 APK 元数据、校验目标资料、安装 Primary、复核目标并登记资料标记、配置安装权限、启动 Primary 并等待回执，最后复核资料、标记和安装版本。正式部署从安装开始尝试持有部分 WakeLock，上限为 180 秒，结束时释放。获取失败时记录警告并继续执行。Bootstrap 对单个基准 APK 创建安装会话，应用安装的拆分 APK 契约见 [installation.md](installation.md)。VPN 授权见 [VPN 运行时](vpn-runtime.md)。

## Primary 就绪

Bootstrap 为本次启动生成绑定资料用户与 APK 版本的请求，随 `SettingsActivity` 的 Intent 传入，并在目标资料中最多等待 30 秒的匹配回执。设置页处理可选安装配置后，在生命周期达到 `RESUMED`、窗口有焦点、产品记录已加载且当前资料已解锁时，再核对管理权限并发布内存回执。回执的读取权限、格式及有效期见 [Bootstrap 回执](protocol.md#bootstrap-回执)。

Bootstrap 在读取匹配回执并通过最终复核后输出 `primary-ready`。主机要求这条结果有效且唯一，随后核对资料标记、目标用户的软件包安装以及可解析的系统包版本。回执超时或不匹配属于正式部署失败。安装配置的接受条件由 [状态与配置](state.md) 定义。

## Daemon 辅助启动

Bootstrap 输出 `primary-ready` 后，使用工程模式尝试启动面向该资料的 Daemon，等待同名进程最多 60 秒，并输出独立的 `daemon-assist` 结果。辅助启动失败时设备端记录警告。主机在收到有效的就绪结果后遇到辅助启动超时、失败、结果缺失或复查未观察到同名进程时，将 `daemon` 阶段记为警告。主机以 Primary 部署及安装复核作为完成依据，并将 Daemon 会话状态报告为未知。RPC 可用性由 Primary 与 Daemon 的会话建立决定。

## 资料归属与重试

`ProvisionedProfile` 要求 Main User 下有且仅有一个 Managed Profile，Profile Owner 必须为 `app.tekit/app.tekit.primary.PrimaryAdminReceiver` 且管理员处于活动状态。资料须已启用、初始化、运行并解锁，且未处于安静模式。系统查询失败、缺少所有者或第三方所有者均使 Bootstrap 退出。

`Settings.Global.tekit_managed_profile_user` 由 Main User 的设置服务持有，值为十进制资料用户 ID，范围为 `1..99999`。标记缺失时，Bootstrap 在验证资料与安装后写入标记并读回校验。已有标记必须精确匹配经验证的资料 ID，否则退出并保留原值。安装后、启动 Primary 前及输出 `primary-ready` 前均重新验证同一目标资料。

失败保留资料、标记、安装和进程状态。资料冲突由获授权的管理员核对系统资料、所有者与标记。资料已暂停、停止或锁定时，通过 Android 启用并解锁，再重跑 Bootstrap。标记用于 Companion 的自动激活目标，并由 `managedProfile.delete` 在匹配时清除。资料移除规则见 [removal.md](removal.md)。

## 管理入口权限

Primary 的受限入口验证当前工作资料中的 Profile Owner 身份和活动管理员组件，并确认该组件有权读取本资料的常开 VPN 策略。Companion 的 Assistant 跳转和 VPN 入口独立验证 Main User 的 Device Owner 或 Profile Owner 身份、活动管理员组件及本用户的 VPN 策略读取权限。受限入口查询失败或权限不足时转入只读状态页。主侧页面提示由设备管理员重新安装域外应用并核对 Main User 授权。校验实现见 [ManagementUiAccess.kt](../../app/src/main/kotlin/app/tekit/ui/ManagementUiAccess.kt)。

## 诊断与代码位置

主机安装器报告失败阶段、设备端输出和筛选后的 `logcat`。设备端部署成功时清理位于 `/data/local/tmp` 的输入 APK。主机也清理它在该目录暂存的 APK 与配置文件。

参数、退出和部署阶段见 [BootstrapMain.kt](../../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)，主用户前检见 [BootstrapPreflight.kt](../../adb/src/main/kotlin/app/tekit/adb/BootstrapPreflight.kt)，资料与标记校验见 [ProvisionedProfile.kt](../../adb/src/main/kotlin/app/tekit/adb/ProvisionedProfile.kt)，设备端回执核对见 [PrimaryStartup.kt](../../adb/src/main/kotlin/app/tekit/adb/PrimaryStartup.kt)。
