# App 实现

Primary 在 Managed Profile 中持有产品状态并提供主要界面。Companion 在 Main User 中接入 Daemon、负责自动激活，并按本侧管理权限提供 Assistant 入口、VPN 转发和已授权偏好的只读查看。界面入口见 [UX](ui.md)，存储契约见 [状态](state.md)，IPC 见 [Bridge](bridge.md)。

## 进程与角色

[`TekitApplication.onCreate`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt) assembles one runtime in the app's main process. [`RoleResolver`](../../app/src/main/kotlin/app/tekit/RuntimeRole.kt) selects Companion for Android user 0. Primary requires a match with the [work profile pointer](protocol.md#工作资料指针), membership of both the current user and user 0 in the profile group, and work profile management authority.

The application stores the selected runtime before starting it, so callbacks can retrieve it during startup. The runtime supplies the process role. With no runtime, the application reports `UNSUPPORTED`. The status sharing process checks the calling context and management authority independently.

| 落点与管理检查 | 角色 | 进程装配 |
| --- | --- | --- |
| Selected Managed Profile of Main User with verified management authority | Primary (`PRIMARY`) | `PrimaryRuntime`, `PrimaryVpnStartup`, `DockController`, cross-profile VPN session and `CORE` mode |
| Main User | Companion (`COMPANION`) | `CompanionRuntime` 和自动激活。主用户管理检查通过时装配跨资料 VPN 会话、`FORWARDER` 模式及 `CompanionVpnStartup` |
| 非 Main User 且指针、资料归属或管理检查失败 | `UNSUPPORTED` | VPN 为 `DISABLED`，启动器提供只读重装状态页 |

[`PrimaryRuntime`](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) starts Primary's cache cleanup, VPN session, product record and Dock. It uses device-protected storage and starts log capture after unlock. [`CompanionRuntime`](../../app/src/main/kotlin/app/tekit/companion/CompanionRuntime.kt) starts the activation controller and sets up VPN forwarding when local authority is available. It uses `DaemonRegistry` and `DaemonClient` to request the fixed Primary Dock. [`BridgeProvider`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt) accepts the Daemon Binder connection.

Primary 的产品操作位于 [应用管理](../../app/src/main/kotlin/app/tekit/primary/apps)、[MDM 目录与网络](../../app/src/main/kotlin/app/tekit/primary/mdm)和[自更新](../../app/src/main/kotlin/app/tekit/primary/update)。Companion 持有[自动激活](../../app/src/main/kotlin/app/tekit/companion/activation)。两侧使用 [IPC 客户端](../../app/src/main/kotlin/app/tekit/ipc)和[本地 VPN 策略](../../app/src/main/kotlin/app/tekit/vpn)。

### 管理组件声明

[Manifest](../../app/src/main/AndroidManifest.xml) 声明 `app.tekit.primary.PrimaryAdminReceiver` 为需要 `android.permission.BIND_DEVICE_ADMIN` 的 Device Admin receiver，并绑定到 `:primary_admin` 独立进程。该组件使用 [空的管理策略列表](../../app/src/main/res/xml/primary_admin.xml)。接收器进程在主进程检查处返回。Android 部署时的管理员注册见 [Bootstrap Helper](bootstrap-helper.md)。

[`ManagementAuthority`](../../app/src/main/kotlin/app/tekit/ManagementAuthority.kt) 的 `primaryAllowed` 核对工作资料指针和当前用户，并要求 tekit 是 Managed Profile 的 Profile Owner、指定接收器处于激活状态且可读取本侧 Always-on VPN 策略。`mainUserVpnAllowed` 要求 tekit 是本侧的 Device Owner 或 Profile Owner，并满足相同的接收器与策略读取条件。Android 10 及更新版本也检查 Lockdown 策略是否可读。VPN 尚未配置时也可通过检查。进程启动时使用工作资料检查决定 Primary 角色，使用主用户检查决定 Companion 的 VPN 装配。产品入口在窗口使用期间检查本侧权限。跨资料 VPN 授权在获取持久 URI 读权限和提交资料记录前分别检查本侧权限。授权操作未提交时，释放该次操作新取得的持久 URI 读权限。

The status sharing page, receiver and Provider run in `:status_sharing`. Primary's page requires the selected work profile, current membership of Main User's profile group, Profile Owner authority and an active tekit admin. Companion requires Device Owner or Profile Owner authority and an active admin in user 0. Status sharing checks that the local UID belongs only to tekit and that the source matches the selected profile before exchanging preferences. Grant cleanup can run even when the pointer changes. [Status sharing](bridge.md#profile-status-sharing)

## 产品运行时与业务操作

[`PrimaryRuntime`](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) assembles Primary's services and handles product commands. `snapshotFlow` publishes a `PrimarySnapshot` containing the saved state, Daemon generation and readiness, permissions, errors and operation results. `snapshot` reads the current value. Screens that only display data receive a snapshot. Dock observes the Bluetooth preference and receives a [task session](../../app/src/main/kotlin/app/tekit/primary/PrimaryDockTasks.kt) tied to one ready Daemon attachment.

- [`PrimaryState`](../../app/src/main/kotlin/app/tekit/primary/PrimaryState.kt) 串行加载、持久化和发布产品记录。首次发布完成后，`configLoaded` 才为真。启动回执和 VPN 策略检查都等待这一条件。启动时缺少记录的进程会创建记录，设置 `companionSetupIntent = PENDING`，并可在首次发布后应用一份有效的安装器 `appConfig`。
- `persistState` 写入产品记录并发布快照，写入失败时向调用方抛出异常。`updateConfig` 保存用户配置后更新日志配置并向 Daemon 推送派生设备策略，保存失败时发布 `lastError`。
- `startOemActivity` 在 Primary 会话不可用或服务端返回 `UNAVAILABLE` 时报告 `NEEDS_DAEMON`。`stopDaemon` 向当前接入请求 `system.stop`，收到回复后发布停止中状态。
- [`PrimaryDisplay`](../../app/src/main/kotlin/app/tekit/primary/PrimaryDisplay.kt) dispatches density trials through the Daemon session that supplied the baseline. [`DisplayTrials`](../../app/src/main/kotlin/app/tekit/primary/DisplayTrial.kt) serializes commands and tracks the current trial. If the settings window closes before it receives an acknowledged trial, Primary requests cancellation through the original session. An older window cannot cancel a newer trial.
- Primary uses Android APIs in its own profile for installation, launch and uninstall. Catalogue registration and deletion have separate entry points from Main User package installation and removal. `removeCompanion` and `deleteManagedProfile` return their own results directly to the requesting UI. See [installation](installation.md) and [removal](removal.md).
- [`PrimaryAppList`](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryAppList.kt) obtains OEM login details through `ifly.login`, prepares the system app list, submits reviewed changes and manages the blocklist. `PrimaryRuntime` publishes operation messages and errors in `PrimarySnapshot`. See [app list planning and submission](mdm.md#应用列表计划与提交).
- [`SelfUpdate`](../../app/src/main/kotlin/app/tekit/primary/update/SelfUpdate.kt) 负责 Primary 和已安装 Companion 的自更新。更新记录由 `PrimaryState` 持久化。Primary 加载记录和接入 Daemon 时触发[更新恢复](installation.md#tekit-安装更新)。

## Daemon 握手与 Companion 设置

1. [`DaemonRegistry`](../../app/src/main/kotlin/app/tekit/ipc/DaemonRegistry.kt) 管理 Binder 接入及死亡监听。[`PrimaryDaemonSession`](../../app/src/main/kotlin/app/tekit/primary/PrimaryDaemonSession.kt) 在当前接入上执行握手。接入替换时取消该轮握手及同代的状态刷新。
2. 握手读取 `system.hello` 和 `system.status`，分别将构建版本码与 App 版本比较。版本不符报告 `PROTOCOL`。接入竞争中的 `PERMISSION_DENIED` 或 `UNAVAILABLE` 按 200 ms 间隔最多重试三次。
3. Primary 在同次接入上用已持久化配置推送 `system.policy` 并读取 `system.permissions`。策略写入和握手的策略阶段串行执行，各次写入持锁后读取最新记录。只有四步均成功且该接入有效，Primary 才开放业务 RPC。

概览刷新在当前接入已就绪时调用 `system.status` 和 `system.permissions`，业务 RPC 继续使用同次接入。刷新结果仅用于对应的接入代次，读取失败时报告错误并保持该接入的就绪状态。接入正在连接或握手失败时，刷新等待或发起该次接入的握手。

握手就绪后，[`PrimaryCompanionSetup`](../../app/src/main/kotlin/app/tekit/primary/PrimaryCompanionSetup.kt) 在 `companionSetupIntent == PENDING` 且本进程尚未发起设置的条件下，异步在同次接入上请求 `companion.setup`。空失败列表仅在接入有效且记录为 `PENDING` 时写为 `DONE`。失败、回复不确定或进程结束保留 `PENDING`。移除入口先持久化 `MANUAL_ONLY`，再在设置任务空闲时发送 RPC。自更新保留该字段。

维护页可在 Binder 接入后对任一记录值显式发起设置。它保存 `PENDING` 并重置本进程触发标记，再由成功的握手发起设置 RPC。布尔返回值表示本轮已安排请求，设置结果由异步回复确定。

### 运行时权限维护

`repairPermissions` 在当前 Primary 会话就绪时调用 `system.repair`，将回复的权限读数发布到同次接入。[Daemon 处理器](../../daemon/src/main/kotlin/app/tekit/daemon/ensure/EnsureHandlers.kt) 确认 Main User 已安装 Companion 时立即执行一轮策略收敛，Companion 缺位时仅读取状态。日常收敛与主动修复共用 [`AccessibilityEnsurer`](../../daemon/src/main/kotlin/app/tekit/daemon/ensure/Ensurers.kt)，补齐 tekit 无障碍服务组件及启用标记。

工作资料的存储权限与安装来源授权缺失时，通过 [Bootstrap](bootstrap-helper.md#部署授权) 重新部署。管理身份由入口独立校验，失败时进入[只读重装状态页](ui.md#界面入口与角色)。

## 解锁、VPN 与激活

[`BootReceiver`](../../app/src/main/kotlin/app/tekit/BootReceiver.kt) 接收 `BOOT_COMPLETED`，由 App 进程入口装配对应角色的启动逻辑。[`PrimaryVpnStartup`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpnStartup.kt) 和 [`CompanionVpnStartup`](../../app/src/main/kotlin/app/tekit/companion/CompanionVpnStartup.kt) 均在解锁后监视本侧 VPN。两侧的 VPN 策略、启动和关闭可独立于 Daemon 会话运行。

- [`PrimaryVpn`](../../app/src/main/kotlin/app/tekit/primary/PrimaryVpn.kt) 在记录首次加载后发布 VPN 配置。记录中的配置、已管理应用或 `vpnWanted` 变动时重新发布。域外安装也可在待确认的安装集合变动后触发发布。开关等待记录加载，将保存的 `vpnWanted` 发给跨资料会话，再唤醒 `PrimaryVpnStartup`。保存意图与本侧策略协调串行执行。
- Core 等待配置加载，保存的 `vpnWanted` 为真时协调本侧 VPN 策略，并在策略就绪、mihomo 配置通过验证且服务未运行时启动。配置加载期间每 200 ms 检查，加载后每 5 秒或由意图变更唤醒。
- Forwarder 每 5 秒或由会话状态及意图变更唤醒。跨资料会话确认开启意图后协调 Main User 的 VPN 策略。服务使用跨资料会话向 Core 提供 TUN。断线时停止服务，收到已确认的关闭意图时还撤销本侧 tekit 的策略。两侧启动失败退避从 5 秒倍增至 60 秒，`Running` 和 `Starting` 均视为存活。

[`ProfileVpnPolicy`](../../app/src/main/kotlin/app/tekit/vpn/ProfileVpnPolicy.kt) uses management authority to configure Always-on VPN and Lockdown in the local Android user. Android grants VPN permission. The policy check distinguishes an existing Always-on VPN package, missing management authority, missing configuration and missing Android VPN permission. Disabling VPN attempts to withdraw only the local tekit policy. [VPN runtime](vpn-runtime.md) · [VPN channel authorization](bridge.md#跨资料-vpn-会话)

Companion's [`ActivationController`](../../app/src/main/kotlin/app/tekit/companion/activation/ActivationController.kt) checks automatic Activation on unlock, accessibility service connection, Daemon disconnect and launcher entry. It requires the service to be connected, the screen to be unlocked, a valid target, no boot suppression and a Main User mirror value of `1`. After confirming three seconds of continuous Daemon absence, the worker reads Primary's saved preference for the selected profile through [status sharing](bridge.md#profile-status-sharing). Companion skips the attempt if Daemon presence is uncertain, the read fails or `autoActivation` is off.

Companion records automatic attempts in device-protected SharedPreferences under `activation/attemptedPeriod`, using the boot count and APK update time as the period. The status page's manual entry is independent of the automatic preference checks and attempt marker. Connection events and logs report the result.

## 日志采集与读取

[`PrimaryLogs`](../../app/src/main/kotlin/app/tekit/primary/PrimaryLogs.kt) opens `/sdcard/tekit/logbuffer` after Primary unlocks, waiting up to 30 seconds for shared storage to mount. `AppConfig.logCollect.bufferMegabytes` sets the capacity and defaults to 64 MiB. `LogCaptureState` exposes `revision`, `collecting` and `lastError`. Content refreshes during active capture are at least 250 ms apart.

`LogCollector` 启用后管理一条 Daemon logcat 流，先处理标记或时间边界内的积压，事件期间可读取 dmesg 和 logcat 快照。Primary 会话就绪时开始采集，接入变更时关闭该代次的流。在就绪期间遇到流失败时，按 1 到 32 秒退避重开。`LogSession` 写入 `LogBuffer`，`LogViewBuilder` 按持久化的 `AppState.logFilter` 生成带事件锚点的视图。`LogContentProvider` (`app.tekit.logs`) 是私有 provider，向获得读授权的 `ACTION_VIEW` 提供单个事件的 `text/plain` 内容。缓冲路径和格式的升级需同步 Bootstrap 与发布产物。代码见 [日志目录](../../app/src/main/kotlin/app/tekit/logs)。
