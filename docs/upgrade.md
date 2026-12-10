# 升级与迁移契约

自更新时会有两个 release 的代码同时打交道：旧 teksystemd 校验并切换到新 release，新 teksystemd 读取旧版本写下的状态继续执行；回滚时方向反过来。新 App 安装完成之前，旧 App 也会轮询新 daemon。本文规定哪些东西跨版本不能变（冻结契约）、哪些可以变以及怎么变（版本化记录），还有更新状态机在每个崩溃点的行为。

`state/update.json` 是 version 1，没有迁移步骤；`state/deploy.json` 已到 version 4，带 1→2（从 `deploy.appConfig` 删除 `catalogs`）、2→3（加入 `booting` 阶段，只改版本号）、3→4（加入 `deployId`，旧记录取固定的 `upgraded-from-v3`；有 `deploy` 段时补 `deploy.release: null`）三步升级；App 的 `files/app-state.json` 已到 version 13，带 1→2（补 `appListBlocklist`）、2→3（补 `mdmScope`）、3→4（补 `config.usbDebugging`）、4→5（补 `displayBaseDensity`）、5→6（从 `config` 删除 `catalogs`，补 `config.autoActivation: true`）、6→7（补 `config.findProcess: false`）、7→8（补 `installClaims: []`）、8→9（`config.mocks` 增加每个被拦截接口的开关，只改版本号，缺失的开关解码为 `true`）、9→10（`config.mocks` 换算为 `config.blockTelemetry`、`config.useLocalPolicy`、`config.localPolicy`：遥测三项（`insertViolationRecord`、`uploadViolation`、`dcpUpload`）任一为 `true` 则 `blockTelemetry` 为 `true`；`teaManage`、`userStrategy`、`devStrategy`、`wobSite`、`appSite` 原样复制到 `localPolicy`，任一为 `true` 则 `useLocalPolicy` 为 `true`；缺失的开关按 `true`；删除 `mocks`；没有 `config` 时只改版本号）、10→11（`config` 补 `allowDocumentsUi: false`、`allowStatusBarExpand: false`、`allowBluetooth: false`、`alwaysRunApps: []`；没有 `config` 时只改版本号）、11→12（`config` 补 `logCollect`：`enabled: false`、`bootTrigger: false`、`keywords: []`、`postTriggerSeconds: 0`、`retentionDays: 7`；没有 `config` 时只改版本号）、12→13（从 `config` 删除 `allowStatusBarExpand`，`config.logCollect` 补 `presets: []`；没有 `config` 时只改版本号）十二步升级；dock 的 `files/dock/history.json` 已到 version 2，带 1→2（补 `pinned`，默认固定控制台）一步升级。规则见下文[版本化记录](#版本化记录)。

## 冻结契约

下面这些内容一经发布就不能改。要改只能加一个新名字与旧名字并存，不能修改原有的值。`android/protocol` 的 `UpgradeContractTest` 和 `android/daemon` 的 `RootdContractTest` 逐字锁定这些值，测试失败就说明这次改动会破坏从已发布版本升级（或回滚到它）。

记录类路径（`deploy.json`、`update.json`、`deploy-seed.json`、`backup/`）在 `/sdcard/tekit/state` 下，teksystemd（uid 1000）直接读写；rootd 的 `token` 与启动日志在 `/data/local/tmp/tekit/state`。

| 契约 | 内容 | 谁跨版本使用 |
| --- | --- | --- |
| 部署路径 | `/data/local/tmp/tekit/{current,staging,previous}/`、`current/{tekit.apk,tekrootd,teksystemd,version.json}`、`/data/local/tmp/tekit/state/token`；`/sdcard/tekit/state/{update.json,deploy.json,backup/}`；加法：`/data/local/tmp/tekit/incoming/`、`/sdcard/tekit/state/deploy-seed.json`（只有部署流程读写，旧 release 不会读它们） | 旧 daemon 写，新 daemon 读 |
| 更新包布局 | `tekit/current/` 下恰好四个文件 | 旧 App 解包，旧 daemon 校验 |
| `version.json` | `ReleaseManifest{versionCode, versionName, apkMd5, signature}`，不带 version 字段 | 旧 daemon 校验新包 |
| 启动入口 | `sh current/teksystemd daemon` 起运行期；`sh <release>/teksystemd boot` 起部署期（`<release>` 是 `current/` 或 `incoming/`，脚本从自己所在目录取 classpath）；工程模式输入的就是这条命令 | 每个 release 用自己的脚本启动，交接方只执行脚本 |
| teksystemd 实例锁 | 抽象 socket `teksystemd`；uid 1000 的对端写入单字节 `0x59` 时持锁进程让位退出（先最多等 30s 让运行中的工作结束）；只连接不写入是探测，持锁进程忽略；单字节 `0x41` 是 App 请求 attach（对端 uid 须等于 App 包 uid，否则忽略），属于加法，发布后同样冻结 | 新 release 的 `boot` 入口让旧 daemon 让位（覆盖部署） |
| `update.json` | `UpdateRecord` version 1：`{version, status:{phase, detail, versionCode, versionName, updatedAt}}`，`UpdatePhase` 的 9 个线上名 | 状态机交接（见下文） |
| 更新 RPC | `systemd.updateBegin/updateCommit/updateStatus` 的名字、参数、`UpdateStatus` 结果；bridge 回复帧 `{"type":"response"\|"failure",...}`；`ISystemdService` 的事务码（按声明顺序）：同步 `call` = 1、`openTaskSnapshot` = 2，只能在 AIDL 末尾追加新方法 | 新 App 装好前，旧 App 轮询新 daemon |
| tekrootd HELLO | `u8 type=1, u16 version, str token, u32 pid, u32 uid`；ERROR 帧 `u8 5, u32 id, u16 code, str message`；错误码 1 = UNAVAILABLE；抽象 socket `tekrootd`；`--token <hex>` 启动参数；`state/token` 的 32 位 hex | 新 daemon 连接旧 tekrootd（及回滚后的反向连接） |

上传文件的 `ISystemdService.updateWrite` 与读取日志的 `ISystemdService.logOpen` 只在同一 release 的 App 与 daemon 之间使用（App 只向正在运行的 daemon 上传），不属于冻结契约。

`ISystemdService.call` 是同步方法，它会占用 daemon 的 binder 线程直到方法结束。新 App 一律走 oneway 的 `callAsync`；daemon 仍保留 `call`，因为自更新期间旧 App 只认识它（旧 App 在新 App 装好前轮询新 daemon 的 `systemd.updateStatus` 等更新 RPC），它是冻结契约实际会走到的路径。`BridgeContractTest`（`android/app`）锁定 `call`、`openTaskSnapshot` 的事务码以及追加方法的顺序。

tekrootd 的其他内容（请求帧、op、helper 帧）可以随 `TK_PROTOCOL_VERSION` / `RootdProtocol.VERSION` 一起变：只有同一 release 的 teksystemd 与 tekrootd 之间才会使用它们。

## tekrootd 的让位规则

tekrootd 比 teksystemd 活得久，自更新后仍在运行的是旧 release 的 tekrootd；它在失去控制者 60s（`TK_NO_CONTROLLER_EXIT_MS`）后自行退出，所以交接中的新实例须在此时间内重连（自更新交接最多 20s 拿锁 + 3s 稳定，boot 入口等锁 45s）。`systemd.stop` 与整体卸载先 SHUTDOWN 再退出。规则如下：

- tekrootd 先校验 HELLO 的对端 uid（只接受 1000）、token、pid/uid，再看协议版本。
- 版本不同时，tekrootd 回 `UNAVAILABLE`（"exiting for the controller"）并退出，释放抽象 socket。
- teksystemd 把 `UNAVAILABLE` 当作 tekrootd 不在：重连超时后经 `cmd_skt` 拉起自己 release 目录里的 `tekrootd`（运行期是 `current/tekrootd`），token 不变。

新拉起的 tekrootd 发现抽象 socket 已被占用时，用 `SO_PEERCRED` 找到监听者；确认它是 root 的 `tekrootd` 后发 SIGTERM，3 秒内仍未释放就 SIGKILL，再最多等 2 秒重新 bind。teksystemd 只在连不上正在运行的 tekrootd 时才拉起（重连超时、tekrootd 卡死，或它以 `PERMISSION_DENIED` 拒绝当前 token，即 `state/token` 丢失后换了新 token），所以拉起即替换。占用 socket 的不是 tekrootd 时，新进程直接退出。

所以协议版本变化无需额外处理。版本相同时，新 release 在 App 装好后用 SHUTDOWN 让旧 tekrootd 退出，再从新的 `current/tekrootd` 拉起（`RootdLink.restart`），保证运行的二进制就是当前 release 的。

## 版本化记录

允许随 release 变化的持久化记录：

| 记录 | 格式 | 读取方 |
| --- | --- | --- |
| `/sdcard/tekit/state/deploy.json`、`/sdcard/tekit/state/deploy-seed.json` | `DeployRecord.FORMAT` | tekadbd、tekboot、tekdaemon（`StateRecord`）；种子由 installer 写、tekadbd 读 |
| App `files/app-state.json` | `AppState.FORMAT` | App 进程（`AppStateStore`） |
| App `files/dock/history.json`（credential-encrypted 存储） | `DockHistory.FORMAT` | App 进程（`DockHistoryStore`） |

`deploy.appConfig` 对 tekadbd 与 teksystemd 是不解析的 JSON 对象，只有 App 按 `AppConfig` 解码：`AppConfig` 的变化只改 `app-state.json` 的版本，不改 `DeployRecord`。

每条记录都是带顶层整数 `version` 的 JSON 对象，由 `protocol.RecordFormat` 统一解码：

- **version 等于当前版本**：严格解码，不认识的字段一律拒绝。
- **version 较旧**：按 `upgrades[n]`（第 n 版 → 第 n+1 版的 JSON 变换）逐级升级，再严格解码。读取方先把原文写到备份位置，再写回升级后的记录：`/sdcard/tekit/state/backup/<name>.v<n>`，App 侧是 `files/backup/app-state.json.v<n>` 与 `files/dock/backup/history.json.v<n>`。每次升级都覆盖同名备份，所以备份始终是"升级前那一刻"的内容。
- **version 较新**（只会发生在 `state/`：自更新回滚到了旧 release）：读取方用 `/sdcard/tekit/state/backup/<name>.v<当前版本>` 恢复。这份备份是新 release 升级前留下的，回滚后状态随之回到升级前。没有备份时报 `BAD_REQUEST`，不做猜测。App 不会遇到这种情况，因为 Android 不允许低版本覆盖安装高版本。
- **无法解码**：`deploy.json` 在写 `failed` 前把原文备份到 `/sdcard/tekit/state/backup/corrupt-<ts>/`；`app-state.json` 移到 `files/backup/app-state.json.corrupt-<ts>`，App 从空状态开始（配置需重新保存）；`dock/history.json` 移到 `files/dock/backup/history.json.corrupt-<ts>`，dock 从空历史开始。

改变一个版本化格式时，同一次提交里必须：

1. 把 `VERSION` 加 1，在 `FORMAT` 的 `upgrades` 里加上旧版本到新版本的那一步（参照 `RecordFormatTest` 的写法），并为它补一个以旧版原文为输入的测试；
2. 只增不删：已发布版本的升级步骤永远保留；
3. 更新本文和对应模块文档里的格式说明。

`update.json`、`version.json` 和 HELLO 属于冻结契约，不走这套流程。

## 更新状态机

每个阶段都在执行对应动作之前写入 `update.json`（临时文件 → fsync → rename → fsync 目录）。重启后的 daemon 对照"记录的阶段 + 当前 `current/version.json`"判断实际进度。`versionCode/versionName` 记录的是本次更新的目标 release。

| 阶段 | 正在做 | 重启后（`active` = 当前 `current/` 的 versionCode） |
| --- | --- | --- |
| `preparing` | App 上传到 `staging/current` | 清空 staging，记 `idle`；进程退出前的 exit hook、卸载与下一次 `updateBegin` 也会丢弃未完成的上传 |
| `switching` | 删 `previous`，`renameat2(RENAME_EXCHANGE)` 互换 `staging/current` 与 `current`，再把换出来的旧 release 从 `staging/current` 移到 `previous` | `active == 目标`：互换已完成，缺 `previous` 时补做移动，然后继续安装；否则互换没有发生：清空 staging，记 `failed` |
| `restarting` | `updateCommit` 先回复 App，再交接：旧进程释放实例锁、执行新 release 的 `current/teksystemd daemon`，新进程 20s 内拿到锁并持有 3s 后旧进程退出；否则旧进程拿回锁，把自己的 release 从 `previous` 换回 `current`，记 `rolled_back` | 同 `switching` |
| `installing_app` | 已安装版本不高于目标时先测量显示密度基准（失败只记日志），把 `app.tekit` 加入 `install_whitelist`，刷新 MDM 白名单并等 2s，再用 `PackageInstaller` 会话装包（installer=`com.android.packageinstaller`），读回 commit 结果并确认 PackageManager 版本不低于目标；然后写两个库的 self MDM 行（`NAME`/`ICON`/`SOURCE` 借用已有条目）、重拉 tekrootd，记 `complete` | 再执行一次：同版本会再重装一次（`INSTALL_REPLACE_EXISTING`），已安装更高版本时跳过安装 |
| `rolling_back` | 安装失败：互换 `previous` 与 `current`，失败的 release 留在 `previous`，再按上面的方式交接给恢复的 release；它没有启动时换回本进程的 release，记 `failed` | `active == 目标`：互换尚未发生，重做；否则记 `rolled_back` |
| `rolled_back` | 旧 release 运行中 | 当前 release 低于目标时，在记录后 10 分钟内，若 App 迟到地装上了目标版本且 `previous` 正是目标 release，就再互换一次切换回目标（`switching` → `restarting`），交接给目标 release 完成收尾；目标没有启动时换回，记 `failed` |
| `complete` / `failed` / `idle` | 终态 | 无 |

要点：

- `current/` 在任意时刻都是一个完整的 release：切换、回滚、切回都是单次 `RENAME_EXCHANGE`，没有"`current` 不存在"的中间态。
- 每次切换（提交、恢复、回滚、切回）都独占 teksystemd 实例（见 [系统架构](architecture.md#teksystemd-实例生命周期)）：`updateCommit` 最多等 5s 让运行中的写操作结束，等不到就返回 `UNAVAILABLE`，什么都不做；独占期间 App 的写操作返回 `UNAVAILABLE`。切换期间新部署的让位请求等不到切换结束（30s）时，实例跳过退出钩子直接退出，被打断的切换按 `update.json` 的崩溃恢复继续。
- 互换之后、交接之前，保存 `previous` 或写 `restarting` 失败时，把本进程的 release 换回 `current` 并记 `failed`：没有 `previous` 就无法在交接失败后回滚。
- `update.json` 在用户解锁后才读入。`Updater` 的内存状态是密封类型：`Loading`（未读入）、`Unreadable`（读失败）、`Loaded`（缓存磁盘记录的 `UpdateStatus`，`preparing` 时附带上传会话）；磁盘上的阶段是唯一真相，内存只缓存它。读入完成前 `updateStatus`/`updateBegin`/`updateWrite`/`updateCommit` 返回 `UNAVAILABLE`（暂时不可用，App 继续轮询），`systemd.status` 的 `update` 字段为 `null`；读失败时这些调用返回读取失败的错误码。读入后的状态发布与恢复在同一次持有互斥内完成，恢复期间到达的 `updateBegin`/`updateWrite`/`updateCommit` 等恢复结束；`updateStatus` 返回记录里的阶段。
- 部署切换 `current/` 与自更新用同一原语：installer 把新 release 推到 `incoming/`，新 release 自己的 tekboot 从 `incoming/` 启动、持有实例后经 tekrootd 对 `incoming/` 与 `current/` 做 `RENAME_EXCHANGE`，再交接给 `current/` 里的自己，所以部署也不会让 `current/` 处于半新半旧（见 [引导安装](bootstrap.md#原子化部署)）。设备上正在运行的 release 只让位，不参与部署，因此部署记录与部署流程不构成跨版本契约。
- 中断的切换在用户解锁后独占实例恢复。`boot` 入口先完成部署决策：全新部署（installer 新写的记录）清空 `staging/`、`previous/` 并把 `update.json` 记为 `idle`，之后才恢复。
- 互换（切换、回滚、切回）报出结果未知的错误码（`TIMEOUT`/`DISCONNECTED` 等）时，不清理 staging：先等 tekrootd 重新可连（它已处理完此前的请求），再比较 `current/version.json` 与目标 release 的整个 manifest；相同就按已互换继续，不同才按失败处理。
- 只要阶段写不进 `update.json`，就不执行对应动作，本次更新中止。
- 新 release 刷新 MDM 自身行或重拉 tekrootd 失败时，更新照样记 `complete`，失败原因写进 detail：此时新 APK 已经装好，不能再回滚。
- 更新包 versionCode 不低于当前 release 即接受（App 解包、`updateBegin`、`updateCommit` 三处校验），同版本即覆盖安装。同版本时 App 重装失败不回滚：已安装的 App 就是目标版本，更新记 `complete`，失败原因写进 detail。同版本下 `active == 目标` 区分不了互换前后，崩溃恢复一律按已互换处理，结果仍是 `current/` 与已安装 App 版本一致。
- 进行中的阶段（`switching`/`restarting`/`installing_app`/`rolling_back`）里调用 `systemd.updateBegin` 返回 `BAD_REQUEST`；其他时候 `updateBegin` 会丢弃未完成的上传会话。

## 需要真机验证

- `cmd_skt` 在运行期能否重新 arm 并拉起 tekrootd：`RootdLink.restart` 与让位规则都依赖这一点，模拟器上的 `FakeCmdSkt` 不能证明真机行为。
- 安装会话在超时后迟到完成的情况，会走上表里 `rolled_back` 切回目标的路径。
