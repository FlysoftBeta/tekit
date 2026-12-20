# Protocol 实现

`protocol` 定义 Primary (Managed Profile)、Companion (Main User)、Daemon 与安装辅助进程共享的标识和消息。Binder 传输、连接以及文件描述符归属见 [bridge.md](bridge.md)。Boot 网络帧见 [mdm.md](mdm.md)。

## Endpoints

`Endpoints` 定义跨进程使用的标识。用户 0 是 Companion 所在的 Main User，Daemon 的目标用户是 Primary 所在的 Managed Profile。

### 身份与进程

| 常量 | 值 |
| --- | --- |
| `APP_PACKAGE` | `app.tekit` |
| `USER_ID` | `0` （Main User） |
| `USER_ID_RANGE` | `100000` |
| `MAX_USER_ID` | `99999` |
| `SYSTEM_UID` | `1000` |
| `SHELL_UID` | `2000` |
| `INSTANCE_LOCK_NAME` | `app.tekit.daemon` |
| `DAEMON_NICE_NAME` | `tekit-daemon` |
| `BOOTSTRAP_NICE_NAME` | `tekit-adb` |
| `EXTRA_INSTALLER_APP_CONFIG` | `app.tekit.installer.APP_CONFIG` |
| `SELF_APP_ID` | `1922656` |
| `SELF_DOWNLOAD_PREFIX` | `https://api.changyan.com/tekit/apk/` |

### Bootstrap 标识

| 常量 | 值 |
| --- | --- |
| `EXTRA_PRIMARY_STARTUP_REQUEST` | `app.tekit.installer.PRIMARY_STARTUP_REQUEST` |
| `PRIMARY_STARTUP_AUTHORITY` | `app.tekit.primary-startup` |
| `PRIMARY_STARTUP_METHOD` | `receipt` |
| `PRIMARY_STARTUP_RECEIPT` | `receipt` |
| `PRIMARY_STARTUP_TIMEOUT_MS` | `30000` |

### Bridge 标识

| 常量 | 值 |
| --- | --- |
| `BRIDGE_AUTHORITY` | `app.tekit.bridge` |
| `BRIDGE_METHOD_ATTACH` | `attach` |
| `BRIDGE_EXTRA_DAEMON` | `daemon` |
| `BRIDGE_EXTRA_VERSION_CODE` | `versionCode` |
| `BRIDGE_EXTRA_PID` | `pid` |
| `BRIDGE_EXTRA_UID` | `uid` |
| `BRIDGE_REPLY_PACKAGE_MANAGER` | `packageManager` |
| `BRIDGE_REPLY_PACKAGE_INSTALLER` | `packageInstaller` |
| `BRIDGE_REPLY_WINDOW_MANAGER` | `windowManager` |
| `BRIDGE_REPLY_ACTIVITY_TASK_MANAGER` | `activityTaskManager` |
| `BRIDGE_REPLY_USAGE_STATS_MANAGER` | `usageStatsManager` |
| `BRIDGE_REPLY_APP_UID` | `appUid` |
| `BRIDGE_REPLY_APP_USER_ID` | `userId` |
| `BRIDGE_REPLY_PACKAGE` | `packageName` |
| `BRIDGE_REPLY_SOURCE_DIR` | `sourceDir` |
| `BRIDGE_REPLY_PROCESS_SOURCE_DIR` | `processSourceDir` |
| `BRIDGE_REPLY_VERSION_CODE` | `versionCode` |
| `BRIDGE_REPLY_VERSION_NAME` | `versionName` |
| `BRIDGE_REPLY_SIGNATURE` | `signature` |
| `BRIDGE_REPLY_MD5` | `md5` |
| `BRIDGE_REPLY_SIZE` | `size` |

### 设备与 OEM 标识

| 常量 | 值 |
| --- | --- |
| `ENGINEER_MODE_PACKAGE` | `com.sprd.engineermode` |
| `ENGINEER_MODE_ACTIVITY` | `com.sprd.engineermode.EngineerModeActivity` |
| `ACCESSIBILITY_COMPONENT` | `app.tekit/app.tekit.EngineerModeActivationService` |
| `MDM_SERVICE_PACKAGE` | `com.iflytek.mdmservice` |
| `MDM_SERVICE_APP_INFO_AUTHORITY` | `com.iflytek.mdmservice.provider.AppInfoProvider` |
| `MDM_SERVICE_HELPER_AUTHORITY` | `com.iflytek.mdmservice.provider.PolicyHelperProvider` |
| `MDM_STORE_PACKAGE` | `com.iflytek.mdmstore` |
| `MDM_ADMIN_PACKAGE` | `com.iflytek.mdmadmin` |
| `IFly_LOGIN_AUTHORITY` | `com.iflytek.iflylogin.userdata` |
| `PACKAGE_INSTALLER_PACKAGE` | `com.android.packageinstaller` |
| `INSTALL_WHITELIST_KEY` | `install_whitelist` |
| `MANAGED_PROFILE_USER_KEY` | `tekit_managed_profile_user` |
| `AUTO_ACTIVATION_SUPPRESSION_KEY` | `tekit_auto_activation_suppressed_boot` |
| `AUTO_ACTIVATION_ENABLED_KEY` | `tekit_auto_activation_enabled` |

### 工作资料指针

`Settings.Global.tekit_managed_profile_user` 保存 Bootstrap 选定的工作资料用户 ID。值为 `1..99999` 范围内的 ASCII 十进制数字串，首位为 `1..9`，不含符号或空白。Android 端使用 `Endpoints.parseManagedProfileUserId` 解析。主机在 [部署复核](../../boot/README.md) 时按相同格式核对设备输出。

| 读取位置 | 缺失或格式无效时的行为 |
| --- | --- |
| [Bootstrap](bootstrap-helper.md#资料指针) | 缺失时创建资料。已写入但格式无效时停止部署。 |
| [Primary application](app.md#进程与角色) | [ManagedProfilePointer](../../app/src/main/kotlin/app/tekit/ManagedProfilePointer.kt) returns null. Startup cannot assemble Primary or acknowledge Bootstrap. An open Primary window shows the reinstall page when the pointer becomes unavailable or selects another user. |
| [Daemon startup](daemon.md#进程入口与启动) | A missing, unreadable or invalid pointer stops startup before the instance lock. The target must match the pointer and be a Managed Profile of Main User. |
| [Status sharing](bridge.md#profile-status-sharing) and Companion | Shared preferences are unavailable. Companion can revoke the existing grant and has no activation target. |
| [VPN channel](bridge.md#跨资料-vpn-会话) | The live session ends. Companion treats `vpnWanted` as unknown and retains the persisted grant. |
| [资料删除](removal.md) | 格式无效时拒绝删除。缺失时只允许确认资料已经不存在。 |

### Boot 网络标识

`NETWORK_HOST` 是 `api.changyan.com`，`NETWORK_PRIVATE_PORT` 是 `44752`。状态响应标识 `NETWORK_STATUS_NETWORK`、`NETWORK_STATUS_ROLE`、`NETWORK_STATUS_VERSION` 分别为 `tekit`、`boot`、`1`。Boot 网络 URL 和路由标识由 `Endpoints` 定义，状态与转发接口由 [mdm.md](mdm.md) 描述。

## Bootstrap 回执

Bootstrap creates a fresh [PrimaryStartupRequest](../../protocol/src/main/kotlin/app/tekit/protocol/PrimaryStartupRequest.kt) for each Settings launch. `EXTRA_PRIMARY_STARTUP_REQUEST` carries `<UUID v4>:<userId>:<versionCode>` with a canonical lowercase UUID, a work profile user ID in `1..99999` and a positive 32-bit version code. Settings considers the installer configuration only when the request matches its user and version. The in-memory receipt is valid for 30 seconds after publication. [Primary readiness](bootstrap-helper.md#primary-就绪)

请求方在目标资料向 `app.tekit.primary-startup` 调用 `receipt`，参数为原请求字符串。Provider 在用户解锁后可用，声明 `android.permission.DUMP` 并检查 Binder 调用 UID 为 `SHELL_UID`。当前资料与指针一致且请求匹配时返回 `Bundle`，其 `receipt` 值为原请求字符串。尚无匹配的有效回执时返回 `null`。Bootstrap 从提交启动任务到收到完整匹配的回执，期限为 30 秒。

收到指定资料的启动回执后，设备端输出 `tekit-adb: primary-ready user=<userId> versionCode=<versionCode>`，供主机核对指针及安装结果。设备端单独输出 `tekit-adb: daemon-assist <outcome>`，其中 `outcome` 为 `process-observed` 或 `failed`。`process-observed` 表示观察到同名进程，Daemon 会话状态由 [Bridge](bridge.md) 管理。

## 帧与错误

`WireJson` 使用 `classDiscriminator = "type"`、`encodeDefaults = true`、`explicitNulls = true`、`ignoreUnknownKeys = false` 和 `isLenient = false`。

~~~json
{"type":"response","id":0,"result":null}
{"type":"failure","id":0,"error":{"code":"bad_request","message":"..."}}
~~~

- `Frame` 有 `Response(id, result)` 和 `Failure(id, error)`。Daemon 发出的 `id` 为 0，解码接受任意 `Long`。
- 错误帧格式、未知 `type` 或调用方收到畸形结果时返回 `PROTOCOL`。参数畸形返回 `BAD_REQUEST`。未知字段、未知枚举值和缺少必填字段会使解码失败，声明默认值的字段可缺省。
- `Handlers` 只转换一次错误。保留 `RpcException` 的错误码，向上抛出 `CancellationException`，其他异常由 `onUnexpected` 写入 Daemon 的 `lastError` 后封装为 `INTERNAL`。错误消息包含方法名和异常描述。`Throwable.describe()` 最多拼接四层原因消息，`RpcException` 省略类名。

`RpcError` 包含 `code` 和 `message`。

| 枚举 | 线上值 | `mayHaveExecuted` | `transient` |
| --- | --- | --- | --- |
| `UNAVAILABLE` | `unavailable` | false | true |
| `BAD_REQUEST` | `bad_request` | false | false |
| `UNKNOWN_METHOD` | `unknown_method` | false | false |
| `NOT_FOUND` | `not_found` | false | false |
| `PERMISSION_DENIED` | `permission_denied` | false | false |
| `PROTOCOL` | `protocol` | false | false |
| `TIMEOUT` | `timeout` | true | true |
| `DISCONNECTED` | `disconnected` | true | true |
| `IO_ERROR` | `io_error` | true | false |
| `INTERNAL` | `internal` | true | false |


App 按 `mayHaveExecuted` 判定能否清理安装 claim。请求可能已执行时保留 claim，明确拒绝时结束该请求。`transient` 标识可恢复失败。

## 通用方法

`Methods` 定义方法名和序列化器。普通方法使用 `call`，单描述符使用 `callWithFile`，多 APK 描述符使用 `callWithFiles` 且 base 在 splits 前。文件方法使用相同的 JSON 参数格式。目录指 OEM `APP_INFO` Provider，用户 0 操作由 `MainScope` 管理。

`MutatingMethods` 所列方法最多等待 5 秒取得独占，超时或 Daemon 正在启动、停止时返回 `UNAVAILABLE`。表中“否”的方法直接按其会话规则调度。

| 方法 | 参数 | 结果 | 传输 | 作用域 | 独占 | 会话 |
| --- | --- | --- | --- | --- | --- | --- |
| `system.hello` | `Unit` | `HelloResult` | `call` | Daemon | 否 | 两者 |
| `system.status` | `Unit` | `DaemonStatus` | `call` | Daemon | 否 | 两者 |
| `system.permissions` | `Unit` | `PermissionSnapshot` | `call` | 用户 0 | 否 | Primary |
| `system.policy` | `DevicePolicy` | `Unit` | `call` | 用户 0 | 是 | Primary |
| `system.repair` | `Unit` | `PermissionSnapshot` | `call` | 用户 0 | 是 | Primary |
| `system.startActivity` | `StartActivityParams` | `Unit` | `call` | 目标 Profile | 是 | Primary |
| `system.reboot` | `Unit` | `Unit` | `call` | 设备 | 是 | Primary |
| `system.stop` | `Unit` | `Unit` | `call` | 用户 0 设置和 Daemon | 是 | Primary |
| `system.restart` | `Unit` | `Unit` | `call` | Daemon | 是 | Primary |
| `display.baseline` | `DisplayBaselineParams` | `DisplayBaseline` | `call` | 用户 0 | 否 | Primary |
| `display.try` | `DisplayDensityParams` | `DisplayTrial` | `call` | 用户 0 | 是 | Primary |
| `display.confirm` | `Unit` | `Unit` | `call` | 用户 0 | 是 | Primary |
| `display.cancel` | `Unit` | `Unit` | `call` | 用户 0 | 是 | Primary |
| `ifly.login` | `Unit` | `IflyLoginState` | `call` | OEM 登录 Provider | 否 | Primary |
| `mdm.apps` | `Unit` | `MdmApps` | `call` | 目录和用户 0 包服务 | 否 | Primary |
| `mdm.rowWrite` | `MdmRow` | `Unit` | `call` | 目录 | 是 | Primary |
| `mdm.rowDelete` | `PackageParams` | `Unit` | `call` | 目录 | 是 | Primary |
| `mdm.install` | `MdmInstallParams` | `MdmInstalled` | `callWithFiles` | 用户 0 包服务 | 是 | Primary |
| `mdm.uninstall` | `PackageParams` | `Unit` | `call` | 用户 0 包服务 | 是 | Primary |
| `mdm.appListPlan` | `Unit` | `AppListPlan` | `callWithFile` | 目录 | 否 | Primary |
| `mdm.appListApply` | `AppListApply` | `AppListSyncResult` | `callWithFile` | 目录 | 是 | Primary |
| `update.install` | `UpdateInstallParams` | `UpdateStatus` | `callWithFile` | 两个用户的包服务 | 是 | Primary |
| `companion.setup` | `Unit` | `CompanionSetupResult` | `call` | 用户 0 | 是 | Primary |
| `companion.remove` | `Unit` | `CompanionRemoveResult` | `call` | 用户 0 | 是 | Primary |
| `managedProfile.delete` | `Unit` | `ManagedProfileDeleteResult` | `call` | 目标 Profile 和用户 0 设置 | 是 | Primary |
| `dock.open` | `Unit` | `Unit` | `call` | 目标 Profile | 否 | Companion 专属 |
| `tasks.recent` | `Unit` | `RecentTasks` | `call` | 目标 Profile | 否 | Primary |
| `tasks.start` | `TaskParams` | `Unit` | `call` | 目标 Profile | 否 | Primary |
| `tasks.remove` | `TaskParams` | `Unit` | `call` | 目标 Profile | 否 | Primary |
| `usage.foreground` | `ForegroundSwitchesParams` | `ForegroundSwitches` | `call` | 目标 Profile | 否 | Primary |

### 安装、恢复和窗口操作

- `update.install` 总是安装或更新 Primary，并按调用开始时的安装状态决定是否更新 Companion。请求版本至少等于现存位置的已安装版本。Companion 存在时，Daemon 负责安装、self row、目录刷新和 Primary 安装，并从更新后的 Primary APK 安排重启。Companion 缺失时仅更新 Primary、刷新目录和安排重启。成功返回 `UpdateStatus`，其中 `phase = INSTALLED`。见 [installation.md](installation.md)。
- `companion.setup` 由 Primary 发起并全程持有独占。Daemon 调度整个安装配置过程，返回 `CompanionSetupResult`。空失败列表表示安装和配置已完成。失败时保留已完成的安装和目录更新，恢复逻辑见 [daemon.md](daemon.md)。
- `companion.setup`、`companion.remove`、`managedProfile.delete` 各自定义结果和失败类型。每个结果包含 `failures`，失败项包含 `error: RpcError`。移除和删除的空失败列表表示目标缺位且清理完成。Android 删除资料时能在回复前结束调用方。见 [daemon.md](daemon.md) 和 [removal.md](removal.md)。
- `dock.open` 是 Companion 专属的固定窗口调用。Daemon 在目标 Profile 打开 `app.tekit/app.tekit.DockActivity`。`system.startActivity` 由 Primary 提交组件名并独占执行，作用域同样为目标 Profile。

### 数据结构

| DTO | 字段 |
| --- | --- |
| `HelloResult` | `daemonVersionCode: Int`, `pid: Int`, `uid: Int`, `state: DaemonState` |
| `DaemonStatus` | `pid`, `uid`, `state`, `daemonVersionCode`, `appUid`, `appConnected`, `cgroupDetached`, `lastError: String?` |
| `DaemonState` | `STARTING`, `SERVING`, `EXCLUSIVE`, `STOPPING` |
| `DevicePolicy` | `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `autoActivation`, `alwaysRunApps: List<String>` |
| `PermissionSnapshot` | `accessibility`, `vpnAppOp`, `alwaysOnVpn`, `lockdown` |
| `IflyLoginState` | `userId`, `schoolId`, `classId`, `grantType` （字符串，`userId` 非空且不等于 `"0"` 时 `loggedIn` 为真） |
| `UpdatePhase` | `IDLE`, `INSTALLING`, `INSTALLED`, `COMPLETE`, `FAILED` |
| `UpdateStatus` | `phase`, `targetVersionCode`, `detail: String?` |
| `CompanionSetupResult` | `failures: List<CompanionSetupFailure>` |
| `CompanionSetupFailure` | `error: RpcError` |


VPN 意图由 `AppState.vpnWanted` 持久化，经 [跨资料 VPN 会话](bridge.md#跨资料-vpn-会话) 发布。`DevicePolicy.autoActivation` 由 Ensure 写入用户 0 的 `Settings.Global` 镜像键，值为 `1` 或 `0`，由 Companion 读取。`AppState` 是 Primary 持有的产品记录，RPC 传输的是 `DevicePolicy` 与各操作的 DTO。见 [state.md](state.md)。

`MdmRow` 包含 `appId: Long`、`name`、`iconUrl: String?`、`packageName`、`downloadUrl`、`type: Int`、`size: Long`、`versionCode: Int`、`versionName`、`signature`、`md5` 和 `rating: Float`。安装和目录数据结构见 [mdm.md](mdm.md) 和 [installation.md](installation.md)。

`ForegroundSwitches(until, switches)` 最多包含 2000 个切换记录。`RecentTask` 包含 `taskId`、`packageName`、`baseActivity?`、`topActivity?`、`label?`、`lastActiveAt` 和 `running`。

## 会话与版本

Daemon 以 Binder 调用 UID 匹配已发布的会话，UID 唯一匹配时取得对应角色。同时匹配或均未匹配时返回 `PERMISSION_DENIED`。通用调用在首次 Primary 连接前最多等待 20 秒。Companion 会话在 Primary 发布后开始建立。空方法名返回 `BAD_REQUEST`，通过权限检查但未注册的方法返回 `UNKNOWN_METHOD`。

Primary 可调用表中除 Companion 专属项外的全部方法。Companion 的通用方法限于 `system.hello`、`system.status` 和 `dock.open`，文件调用返回 `PERMISSION_DENIED`。类型化接口各自校验会话，见 [bridge.md](bridge.md)。

| 版本或标识 | 来源 | 使用位置 |
| --- | --- | --- |
| App and Daemon version | `tekitCode` and `tekitName` in the [Gradle version catalog](../../gradle/libs.versions.toml) | The [App](../../app/build.gradle.kts) and [Daemon](../../daemon/build.gradle.kts) read their own compiled version codes during attachment. `DaemonVersion` supplies the code for `system.hello` and `system.status`. |
| Rewriter 证书 | `develop/release/cert/iflytek.pem` 编入 `:vpn` 的 `BuildConfig.DEFAULT_REWRITER_PEM` | 设备 Rewriter，打包见 [release.md](release.md) |

App 与 Daemon 在 Bridge attach 发布绑定前分别校验对端的 `versionCode`。`system.hello` 和 `system.status` 报告 Daemon 启动 APK 的编译版本码，App 比较两者与自身 `BuildConfig.VERSION_CODE`，一致时才推送策略并读取权限。

## 升级与代码入口

- App、Daemon、安装辅助进程及 AIDL 随同一个 APK 发布。调整字段、错误码、方法、事务或 Bridge 键时，需要同步更新相关端。版本检查以 APK 的 `versionCode` 为准。
- 编解码选项、帧格式和错误码属于协议契约。新增 DTO 字段时考虑默认值和未知字段拒绝规则。调用方使用错误枚举及其标记。
- 新方法需要对应的序列化器和处理器。需要独占或接收描述符的方法分别加入 `MutatingMethods` 或 `FileHandlers`。更新 Companion 权限时分别核对通用白名单、专属方法和类型化角色规则。
- 装包时统一 App 和 Daemon 的版本字段。Rewriter 路由的 JSON 和限制见 [rewriter-runtime.md](rewriter-runtime.md)。

| 路径 | 职责 |
| --- | --- |
| [Endpoints.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Endpoints.kt)、[DaemonLaunch.kt](../../protocol/src/main/kotlin/app/tekit/protocol/DaemonLaunch.kt) | 跨进程标识、Daemon 启动命令 |
| [Methods.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Methods.kt)、[Models.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Models.kt) | 方法及数据模型 |
| [Frames.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Frames.kt)、[Errors.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Errors.kt)、[Rpc.kt](../../protocol/src/main/kotlin/app/tekit/protocol/Rpc.kt) | 帧编码、错误码及调用处理 |
| [MutatingMethods.kt](../../daemon/src/main/kotlin/app/tekit/daemon/MutatingMethods.kt)、[CompanionMethods.kt](../../daemon/src/main/kotlin/app/tekit/daemon/CompanionMethods.kt)、[SessionAccess.kt](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) | 独占分类及会话权限 |
