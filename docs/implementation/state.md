# 状态与持久化

Primary owns the product record, [`AppState`](../../app/src/main/kotlin/app/tekit/state/AppState.kt), in the Managed Profile. `PrimaryState` serializes writes. `PrimaryRuntime` publishes the latest state through [`PrimarySnapshot`](../../app/src/main/kotlin/app/tekit/primary/PrimarySnapshot.kt). Daemon rebuilds device policy from its session and `system.policy`. Companion reads the Main User Activation mirror from system settings and Primary's two saved preferences through [status sharing](bridge.md#profile-status-sharing).

## 记录与恢复

`app-state.json` 位于 Primary 的 device-protected `files/`，备份在同目录下的 `backup/`。产品运行时和记录存储由通过角色检查的 Primary 主进程创建。Primary 在加载前读取 `exists()` 判定安装器配置能否应用。首次创建记录时，`loadOrSeed` 在发布快照前持久化 `PENDING`。已存在的记录按版本解码。完整进程入口见 [App 实现](app.md)。

[`AppStateStore`](../../app/src/main/kotlin/app/tekit/state/AppStateStore.kt) 串行读取、创建和修改记录。`loadOrSeed` 仅在记录文件缺失时写入初始值。更新要求现有记录可读取和解码。读取或解码失败时报告错误并保留源文件。产品写入、本地 VPN 意图发布和 Daemon 策略推送均要求进程启动时成功加载记录。有完整迁移链的记录在替换前保存原件到 `backup/app-state.json.v<sourceVersion>`。保存先写 `<file>.tmp` 并 `fsync`，再用 `ATOMIC_MOVE` 和 `REPLACE_EXISTING` 替换目标，失败清理临时文件。

## 产品记录 schema 3

| 字段 | 类型 | 默认值与业务含义 |
| --- | --- | --- |
| `version` | `Int` | `3`，编码时与 `CURRENT_VERSION` 一致 |
| `config` | `AppConfig` | 用户配置，派生 `DevicePolicy` |
| `companionSetupIntent` | `CompanionSetupIntent` | `DONE`，首次创建记录时写 `PENDING` |
| `vpnWanted` | `Boolean` | `true`，Primary 网络页保存的 VPN 开关意图 |
| `managedApps` | `List<String>` | `[]`，域外文件安装已确认成功的包 |
| `mdmScope` | `List<String>` | `[]`，域外目录登记操作跟踪的包 |
| `installClaims` | `List<InstallClaim>` | `[]`，域外文件安装结果待确认的包 |
| `appListBlocklist` | `List<String>` | `[]`，应用列表变更的排除项 |
| `display` | `DisplayState` | 基准、目标和试调均为空 |
| `update` | `UpdateState` | `IDLE`，目标版本与起始时间为 `0`，目标 MD5 为 `""`，`detail` 为 `null` |
| `logFilter` | `LogFilter` | 来源为 `LOGCAT` 和 `DMESG`，级别集合和关键字列表为空 |

`AppConfig` 的默认值如下。

| 字段 | 默认值 |
| --- | --- |
| `blockTelemetry`、`useLocalPolicy`、`autoActivation` | `true` |
| `usbDebugging`、`allowDocumentsUi`、`allowBluetooth`、`findProcess` | `false` |
| `alwaysRunApps` | `[]` |
| `localPolicy` | `teaManage`、`userStrategy`、`devStrategy`、`wobSite`、`appSite` 均为 `true` |
| `logCollect` | `enabled=false`、`bootTrigger=false`、`keywords=[]`、`presets=[]`、`windows={}`、`bufferMegabytes=64` |

`logCollect.windows` 按触发器名称保存 `LogWindow`。默认窗口为 `before=1000`、`after=500`，`before=null` 表示整个系统缓冲区，有限的 `before` 上限为 `10000`。`LogFilter.levels` 支持 `VERBOSE`、`DEBUG`、`INFO`、`WARN`、`ERROR`、`FATAL`，空级别集合和空关键字列表分别表示不施加该项筛选。

Session handshake and configuration updates serialize submission of the latest saved policy. `AppConfig.toDevicePolicy()` maps `usbDebugging`, `allowDocumentsUi`, `allowBluetooth`, `autoActivation` and `alwaysRunApps`. The app uses the telemetry, local policy, process lookup and log collection settings. Daemon's Main User Ensure writes the automatic Activation mirror in `Settings.Global`. Companion requires both a mirror value of `1` and a fresh authorized read of `config.autoActivation` equal to `true`.

<a id="shared-preference-record"></a>

## 已共享偏好的读取

Primary's status sharing Provider and its read-only Binder use `AppStateStore.readSharedPreferences()` to read `config.autoActivation` and `vpnWanted` from the same persisted `app-state.json` on each read. `AppStateCodec.decodeSharedPreferences()` requires the current schema, a decodable product record and two explicit JSON booleans.

A missing or unreadable file, an invalid record format or version or a missing or invalid preference yields an empty result. The reader opens only the committed product record. Initialization, migration and writes belong to the product runtime in Primary's main process. Companion persists the authorized URI and reads through it for foreground display and automatic Activation. If the fresh read returns no preferences, Companion skips the automatic attempt. VPN forwarding uses the intent from the separate cross-profile VPN session.

## 业务写入边界

- **Companion 设置**。`PENDING` 等待 Primary 握手发起设置，空失败列表将它写为 `DONE`，失败或结果不明保留 `PENDING`。用户确认移除时先写 `MANUAL_ONLY` 再请求 Daemon，表示 Companion 只能手动设置。维护页显式重试接受每个枚举值并写回 `PENDING`。`DONE` 对应设置已完成，外部移除后的恢复由维护入口显式发起。自更新保留意图，握手细节见 [App 实现](app.md)。
- **VPN**。Primary 加载记录时发布 `vpnWanted`，网络开关保存成功后更新发布值，并触发本地 VPN 策略收敛。通过主用户管理检查的 Companion 装配 `CrossProfileVpnSession`，经跨资料 Binder 会话读取 Primary 的 `vpnWanted`。Companion 结合会话状态和 Main User 的 Android VPN 策略决定本地转发服务是否运行。参见 [VPN 运行时](vpn-runtime.md)。
- **Display density**. Primary records the baseline, target density and `DisplayTrialState(density, startedAt)` before `display.try`. Confirmation keeps the target and clears the trial. Successful cancellation clears both the target and the trial. If an apply or cancellation result is uncertain, Primary retains the record. Daemon owns the ten-second rollback timer and rolls back an open trial on exit.
- **安装与目录**。域外登记写入 `mdmScope`，删除目录成功后移出范围。域外文件安装请求发送前保存 `InstallClaim(packageName, versionCode, claimedAt)`。安装成功写入 `managedApps` 并清除本次申请。明确未执行时恢复请求前的申请，可能已执行时保留待确认记录。目录回读中包名与实际安装版本均匹配的申请归入 `managedApps`，其余申请保持待确认。域外卸载完成后清除该包的安装记录和申请。域外列表及清单同步的保留集合使用这三项记录中的包名，安装事实由 Main User 回读。应用列表排除项入库前去空白、去空项、去重并排序。
- **更新**。`UpdateState(phase, targetVersionCode, targetMd5, startedAt, detail)` 在 `update.install` 前写入。`UpdateRecovery` 按 Primary 的已安装版本结算，已生效时将 `INSTALLED` 或 `FAILED` 结算为 `COMPLETE`。`INSTALLING` 的结算宽限期是 `SelfUpdate.TOTAL_TIMEOUT_MS + 60 s`。参见 [安装更新](installation.md)。
- **日志**。日志页保存 `logFilter`，日志内容在单独的共享缓冲。参见 [App 日志](app.md)。

## 编解码与升级

[`AppStateCodec`](../../app/src/main/kotlin/app/tekit/state/AppStateCodec.kt) 使用严格 JSON，`encodeDefaults=true`、`explicitNulls=true`、`ignoreUnknownKeys=false`、`isLenient=false`。输入必须是含数值型整型 `version` 的对象。格式错误、未知字段、高于当前版本、迁移缺档、迁移结果版本错误以及缺少必需字段时抛出 `IllegalArgumentException`。带 Kotlin 默认值的缺省字段取默认值。编码只接受 `CURRENT_VERSION`。

- 当前接受 schema `3`，迁移表为空。迁移表按源版本索引，每步生成下一个相邻版本，直到达到 `CURRENT_VERSION`。
- 枚举只接受当前定义的值，未知值触发解码错误。

Bootstrap passes the installer payload to Primary as unwrapped standard Base64. [`InstallerAppConfig`](../../app/src/main/kotlin/app/tekit/state/InstallerAppConfig.kt) decodes the bytes as UTF-8 and validates the JSON against `AppConfig`. Primary logs and ignores invalid input. After the initial load, Primary accepts the payload only if the process started without a product record and has saved neither installer settings nor user edits. A valid payload replaces the entire `config` object. Omitted fields take their defaults and the rest of the product record stays intact.

Primary 成功保存并发布配置后才标记为已应用，并触发策略推送和日志配置刷新。保存失败时保留已发布的记录，当前请求无法取得[启动回执](bootstrap-helper.md#primary-就绪)。同一进程可接收新请求重试。Activity 传递时机见 [UX](ui.md)。

## Daemon 派生状态

| 状态 | 生命周期 |
| --- | --- |
| `targetUserId`、`mode` | 启动参数确定，目标校验为 Managed Profile，实例期间固定 |
| `session`、`companionSession` | 来自各自的 Bridge attach，由对应 Binder 死亡清除 |
| `packages`、`installer` | 绑定 Primary 会话，随该会话清除 |
| `mainScope` | 固定主用户资源，Primary attach 后建立 Ensure 引擎 |
| `mainScope.ensureEngine.policy` | 最近一次 `system.policy` 的设备策略。收到策略且主用户 `app.tekit` 存在时允许 Ensure 写入 |
| `mainScope.baseline` | Companion attach 或首次 `display.baseline(measure=true)` 时测量 |
| `cgroupDetached`、`lastError` | 启动时的进程组操作结果与最近的异常失败，经 `system.status` 发布 |
| `companionTun` | 一个 TUN 描述符及其令牌，生命周期见 [Bridge](bridge.md) |
| 设置 Companion、移除 Companion、删除 Managed Profile 的报告 | 每次调用各自生成。移除与删除的确认失败可写入 `lastError` |

Daemon 重启重新建立会话、策略和显示基准。需要跨重启保留的产品意图由 Primary 存档并经显式接口传递。`Settings.Global.tekit_companion_setup_journal` 是独立的主用户操作恢复记录，由下一次 `companion.setup` 在开始新操作前恢复。对应实现见 [`DaemonRuntime.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonRuntime.kt)、[`MainScope.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/MainScope.kt)、[`CompanionSetupRecovery.kt`](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionSetupRecovery.kt)。
