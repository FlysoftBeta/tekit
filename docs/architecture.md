# 系统架构

tekit 是一个 Android 设备管理与玩机工具箱：Jetpack Compose App、一个 Kotlin 系统守护进程、一个静态 C root 守护进程、一个 shell 侧 bootstrap 助手和若干 setuid 帮助进程，以及 host 侧部署工具。设备基线是 Android 9（minSdk 28），SELinux 为 Permissive，能力边界只来自 UID/DAC 与 Capability。

## 进程

`tek*d` 按权限级别划分；`teksystemd` 的职责按 entrypoint 划分。

| 组件 | 运行位置 | 身份 | 职责 |
| --- | --- | --- | --- |
| App | Android，应用 UID | 普通应用 | Compose UI、tekit 托管应用列表、网络页（metacubexd/GeckoView、mihomo 配置编辑与内核重载，PROCESS-NAME 的连接所属应用查询）、VPN/MITM 网络模块与进程内 passthrough、桌面隐藏响应重写、权限页与状态页、自更新入口、应用安装/卸载与 MDM 应用目录 scope/启动 reconcile、整体卸载入口 |
| `teksystemd` | `app_process`，uid 1000 | 由工程模式 shell 启动，启动后迁出工程模式 App 的进程 cgroup | 系统侧决策中心：所有 Android 权限操作、App 桥、OEM 登录态读取、部署（tekboot）、运行期（tekdaemon）、MDM 编排、应用列表落库、自更新、整体卸载（`systemd.teardown`）、按 App 请求退出（`systemd.stop`） |
| `teksystemd` entry: `tekboot` | 同上 | 同上 | 部署期：网络校验、写 MDM、触发安装、启动 App、等待交接 |
| `teksystemd` entry: `tekdaemon` | 同上 | 同上 | 运行期：无状态决策（状态在 App）、权限守卫、MDM/列表/更新服务 |
| `tekrootd` | 静态 C，uid 0 | 由 teksystemd 经 `cmd_skt` 拉起，启动后迁出命令服务的进程 cgroup 并 `setsid()` 脱离其会话 | 唯一 root 锚点：有控制者时驻留，失去控制者（含启动后尚无控制者）60s 后退出，控制 socket（只接受 uid 1000 的 teksystemd）、fork 子进程；**只做文件/DAC 工作** |
| `tekadbd` | `app_process`，uid 2000 | installer 用 `adb shell` 启动 | bootstrap 专用：用 Accessibility API（UiAutomation）驱动工程模式 UI，把 `sh <release>/teksystemd boot` 送进 Adb Shell |
| `tekfiled` | 静态 C，uid 2000 | tekrootd fork | `/data/local/tmp/tekit` 下的文件操作（teksystemd 无权直接写） |
| `tekmdmstored` | `tekrootd` 自身 fork+setuid，mdmstore UID | 同一静态二进制 `--priv 1 <uid>` | `mdm_store.db`：`APP_INFO`、`HIDE_APP_DB`（C 侧入口保留，teksystemd 不调用） |
| `tekmdmserviced` | `tekrootd` 自身 fork+setuid，mdmservice UID | 同一静态二进制 `--priv 2 <uid>` | `mdm_db`：`APP_INFO`（C 侧入口保留，teksystemd 不调用） |
| boot installer | host Node.js | — | 部署：推文件与部署记录种子、启动 tekadbd、按 deployId 轮询状态 |
| boot network | host Node.js | — | bootstrap 期间的 MDM mock/reject、Tekit 私有接口（无状态） |
| VPN/MITM（appnetwork） | App 进程 | — | 整机 VPN；MDM mock/reject；`getHidingApps` 响应重写；MITM 上游优先经 bootnetwork passthrough；App 自己请求的进程内 passthrough 端口；本地 Tekit 私有 status |

`tekmdmstored` / `tekmdmserviced` 是协议里的角色名；两者由 `tekrootd` fork 后 exec 同一静态二进制，
没有单独修改进程名，`ps` 中显示为 `tekrootd`。teksystemd 当前不调用这两个入口。

teksystemd 与 tekrootd 都从别人的进程派生：teksystemd 由工程模式 App（sharedUserId=system）的 Adb Shell 执行，tekrootd 由 init 服务 `cmd_services` 执行。Android 按进程 cgroup（`uid_<uid>/pid_<pid>`）整组杀进程：AMS force-stop 一个包时杀它进程的整组，init 停止服务时杀服务的整组，cached app freezer 也按组冻结；`setsid()` 不改变 cgroup。所以两者启动时各自读 `/proc/self/cgroup` 与 `/proc/self/mountinfo`，对每个末级为 `pid_<n>` 的层级（cgroup v2 的 `/sys/fs/cgroup/…`，v1 的 `/acct`、`/dev/memcg` 等），在同一 `uid_<uid>` 目录下建以自己进程名命名的组（`teksystemd`、`tekrootd`）并把自己的 pid 写进它的 `cgroup.procs`。这些目录属主是 system，uid 1000 与 root 都可写，普通应用 UID 不行。迁移失败只记日志（`teksystemd` / `tekrootd` tag）并继续运行，此时进程会随原组被杀或冻结。teksystemd 派生的进程（自更新拉起的新 teksystemd、tekrootd 的 helper 子进程）直接继承迁出后的组。

```text
installer(adb) ──push/start── tekadbd(uid2000) ──accessibility── 工程模式 UI ──shell── tekboot(uid1000)
tekboot ──file/DAC── tekrootd(uid0) ──fork/setuid── tekfiled
App ──Binder── tekdaemon(uid1000) ──provider── mdmservice APP_INFO / ──file/DAC── 文件
App ──VpnService── mihomo ── MITM（mock/reject/隐藏响应重写；passthrough 经 bootnetwork） / 进程内 passthrough 端口
```

登录态由 teksystemd 从 OEM 登录 provider 现场读取（不缓存），用于更新系统应用；桌面隐藏不需要登录态。

## teksystemd 实例生命周期

一个 teksystemd 进程的存续由 `SystemdLifecycle` 单独掌管，状态是 `Serving` → `Draining(操作)` → `Exclusive(操作)` → `Serving`，或经 `Exiting`（退出已决定、拒绝新工作）进入 `Terminating`（退出序列已开始）：

- 会改动设备的 RPC（安装、卸载、MDM 写入、显示密度、列表应用、权限修复、更新上传、USB 调试、重启、确认部署）在执行期间持有**租约**；只读 RPC 不持有。
- 不能与这些工作重叠的操作**独占**实例：自更新提交与切换、启动后恢复自更新、`systemd.teardown`、`systemd.stop`、tekboot 部署、让位给新部署。独占先拒绝新租约，再等正在运行的租约结束；App 发起的独占最多等 5s，等不到就返回 `UNAVAILABLE`（消息写明正在做什么），什么也不做。实例被独占或正在退出时，租约请求同样返回 `UNAVAILABLE`。
- 进程只经一个入口退出：先依次运行退出钩子（停权限守卫、恢复未确认的显示密度试用、丢弃未完成的更新上传，每个最多 10s；钩子抛出任何 `Throwable` 都只记日志并跳过该钩子），再 `exitProcess`。入口幂等：第一个调用者进入 `Terminating` 并运行钩子，之后的调用者不再运行，只等进程退出。需要回复 App 的退出（`stop`、`teardown`）先进入 `Exiting`，1s 后再执行收尾与退出钩子，让回复先到达 App。
- 实例锁（抽象 socket `teksystemd`）由持锁进程 accept：uid 1000 的对端写入 `0x59` 是新部署的让位请求，实例最多等 30s 让正在运行的工作结束，然后无论是否等到都退出。等不到时若仍有独占操作在运行（自更新、teardown、tekboot 部署），退出钩子会与它并发，所以跳过钩子直接退出：独占操作自己管理它改动的设备状态，被中断的工作由它的恢复机制承接（自更新见 [升级与迁移契约](upgrade.md#更新状态机) 的 `update.json` 崩溃恢复，部署由 installer 重跑）；只剩租约时照常运行钩子，钩子与租约在各组件自己的互斥锁上串行；boot 入口最多等 45s 拿锁。App 进程（uid 等于 App 包当前 uid）写入 `0x41` 是 attach 请求：实例让 `AppBridge` 立即再 attach 一次；其他 uid 的 `0x41`、非 uid 1000 的 `0x59` 被忽略，既非 1000 也非 App uid 的连接不读取。只连接不写入的连接是探测，不改变持锁进程；App 用连接是否成功判断 daemon 是否在运行。
- 自更新交接：独占者停权限守卫、挂起 tekrootd 链路（tekrootd 一次只服务一个控制者），释放实例锁后启动下一个 release，等它在 20s 内拿到锁并持续持有 3s 才退出；否则重新拿锁、恢复链路与 App 桥、重启守卫，由自更新把 `current/` 互换回来（见 [升级与迁移契约](upgrade.md#更新状态机)）。重新拿锁时若已被别的实例拿走，本进程退出。

## 权限归属

- **Android Permission 相关工作全部在 teksystemd**：UID 1000 在 system_server 侧权限很大，使用 system Context + hidden API 完成：
  - 无障碍设置（`Settings.Secure`，通过 settings provider 的外部 `IContentProvider.call`）
  - AppOps `ACTIVATE_VPN`
  - always-on VPN 包与 lockdown（写 `Settings.Secure` 的 `always_on_vpn_app` / `always_on_vpn_lockdown`）
  - system assistant
  - 显示密度的重置、测量、试用与恢复（`IWindowManager`，系统页的缩放倍数）
  - 系统最近任务的读取、切换、移除与快照读取，UsageStats 前台切换的读取（dock 使用）
  - OEM 登录 provider 的现场读取（external `IContentProvider.openAssetFile`，不缓存）
  - USB 调试：写 `Settings.Global.adb_enabled`，并经 mdmservice 的 `PolicyHelperProvider` 维护 tekit 的 helper 设备策略（允许 USB 与 adb，见 [MDM](mdm.md#usb-调试adb)）
  - 日志收集：直接读 logcat 与 dmesg，见 [日志收集](#日志收集)
  - 装包（系统 UID 的 `PackageInstaller` 会话，目标包先进 `install_whitelist`）、广播（MDM 白名单刷新；App 自己不发 OEM 广播）、启动 App（`/system/bin/am start -W`）、重启设备
- **tekrootd 只做文件/DAC**：FILE 操作、fork/setuid 出 filed、SHUTDOWN；C 侧保留 MDM helper 入口，teksystemd 不调用。它不调用任何 Android 系统服务，也不执行 `settings/appops/am/reboot`。
- tekadbd 使用 shell UID 只做无障碍驱动与 `am start` 工程模式，不做权限写操作。

## 部署目录

```text
/data/local/tmp/tekit/
  current/           任意时刻都是完整的 release
    tekit.apk        daemon 的 classpath，也是安装会话的安装包
    tekrootd         静态 C root daemon
    teksystemd       boot|daemon 分发脚本
    version.json     ReleaseManifest（versionCode/versionName/apkMd5/signature）
  staging/           自更新落地区
  previous/          上一个版本；回滚用
  incoming/          installer 推到已有 release 设备上的新 release；它自己的 tekboot 与 current/ 交换后删除
  state/
    deploy-seed.json installer 推送的部署记录种子；tekadbd 持 tekdeploy 锁采纳为 deploy.json 后删除
    deploy.json      唯一部署记录：deployId（一次 installer 运行）+ deploy（installer 配置种子与期望的 release）+ status（部署阶段）
    update.json      自更新临时状态（跨重启继续/回滚）
    token            tekrootd 控制 token
    rootd-launch.log teksystemd 预写的拉起日志：标记被命令截掉后是最近一次拉起命令的输出（排障用，每次拉起覆盖）
    backup/          跨版本迁移前的原始状态备份
  logs/              teksystemd 自己维护的日志收集目录，不是配置也不是状态
    items/<id>/      一个日志条目：logcat.txt、dmesg.txt、meta.json
```

`state/` 只放部署状态、临时状态和通信凭据，**不保存配置**。teksystemd 与 tekadbd 直接写 `state/`（临时文件 → fsync → rename，记录文件 0644、目录 0777，不继承启动方的 umask）；installer 不写 `deploy.json` 与已有的 `current/`，只推种子与 `incoming/`（见 [引导安装](bootstrap.md#原子化部署)）。tekadbd 与 tekboot 是两个进程，对 `deploy.json` 的每次读-改-写都持有抽象 socket 锁 `tekdeploy`，只写自己 `deployId` 的记录，并且只从自己负责的阶段推进（见 [引导安装](bootstrap.md#阶段)）。`tekrootd` 启动时 `umask(022)`，tekfiled 写文件与 rename 后 fsync。配置由 installer 通过 `deploy.json` 的 `deploy` 段一次性交给 App；App 持久化到自己的 device-protected storage 之后成为唯一 source of truth，tekboot 在交接完成时把 `deploy` 段清空。

`teksystemd` 脚本（`tools/release/update-package.js` 生成）从自己所在的 release 目录启动，所以 `incoming/` 里的 release 也运行自己的代码：

```sh
#!/system/bin/sh
release=${0%/*}
main=app.tekit.daemon.daemon.TekdaemonMain
[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }
exec /system/bin/app_process -Djava.class.path="$release/tekit.apk" /system/bin --nice-name=teksystemd "$main" "$@"
```

daemon 从 classpath 得出自己的 release 目录（`Release.home`），拉起 tekrootd 与 tekadbd 键入的命令都用这个目录。

## bootstrap

见 [引导安装](bootstrap.md)。要点：installer 把 release 推到 `current/`（首次部署）或 `incoming/`、把记录种子推到 `state/` 后启动 `tekadbd`（从新 release 的 APK 运行，采纳种子）；tekadbd 用 UiAutomation 驱动工程模式 UI，把 `sh <release>/teksystemd boot` 送进 Adb Shell；从 `incoming/` 启动的 tekboot 认领记录、把 `incoming/` 与 `current/` 交换并交接给 `current/` 里的自己；tekboot 再做 bootnetwork 证书固定校验，再经 provider 写 mdmservice 的 self 行、把 self 加入 `install_whitelist` 并刷新 MDM 白名单、用 `PackageInstaller` 会话装 App、启动 App；App 采纳配置后调 `systemd.deployComplete` 收尾（`deploy.appConfig` 只有 App 解码，读不了时调 `systemd.deployFail`）。

## App 与 teksystemd

teksystemd 通过 App 的 `app.tekit.bridge` ContentProvider 把自己的 binder 交给 App（provider 只接受 uid 1000 的 attach，binder 只接受 App UID 的调用），App 经 `ISystemdService.callAsync(method, paramsJson, callback)` 传输 `protocol` 的 JSON RPC 帧：这是 oneway 调用，binder 线程立即返回，daemon 在自己的协程作用域里执行 `Handlers.dispatch`，完成后把同样的 response/failure 帧字符串交给 App 传来的 `ISystemdCallback.onFrame`。长 RPC（安装、teardown、重连 tekrootd）因此既不占 daemon 的 binder 线程，也不阻塞 App 的调用线程。调用方身份校验（只接受 App UID）在 oneway 入口的 binder 线程上执行，不通过时回调一个 `PERMISSION_DENIED` 帧。App 侧每个 attach 有一组等待回复的调用（`PendingReplies`）：daemon 实例的 binder 死亡时，等待中的调用以 `DISCONNECTED` 失败（可能已执行）；App 协程取消只是不再等结果，daemon 继续执行。同步的 `call` 只给尚未升级的旧 App 轮询新 daemon 用（见 [升级与迁移契约](upgrade.md)），新 App 不调用它。任务快照经同步的 `openTaskSnapshot`、日志文件经同步的 `logOpen` 以文件描述符返回（各只读一个文件，很短）；应用列表经 `appListPlan` / `appListApply` 以文件描述符（管道）传入，同样是 oneway 加回调，描述符由 daemon 侧执行协程在结束时关闭，每次调用都是自包含的单次 RPC，daemon 不保留跨调用状态。自更新的文件经 `updateWrite(paramsJson, file, callback)` 逐个以文件描述符传入，同样是 oneway 加回调。这些调用的错误用同样的帧。方法清单在 `protocol/Methods.kt`。

App 是运行期状态的 source of truth：配置、tekit 安装的 App 清单、MDM scope、mihomo profile 等都在 App 的 device-protected storage。配置、托管清单与 MDM scope 放在同一个 `files/app-state.json`，由 `ProductRuntime` 统一读写，写盘与发布内存状态在同一把锁内；VPN 服务经 `AppStateSource` 读 `ProductRuntime` 发布的状态，不自己读文件；格式按 [升级与迁移契约](upgrade.md) 版本化。托管应用的安装、卸载、启动 reconcile 与列表应用由 App 进程级的 `ManagedApps` 逐个执行，界面离开只是不再等结果，不会中断操作。teksystemd 仍不持久化运行期状态：安装前先由 App 把包名写进 scope，teksystemd 只按 App 传入的 scope/managedApps 做单包 applydelta 写入或启动 reconcile。OEM 登录态不落盘：teksystemd 每次按需现场读取 provider，App 只拉取使用。tekdaemon 不持久化状态（仅自更新临时状态与部署状态文件）。

## 日志收集

日志收集整个归 `teksystemd`（`core/log`），不经过 tekrootd：teksystemd（uid 1000）直接执行 `/system/bin/logcat` 与 `/system/bin/dmesg`，直接用 `java.io.File` 写 `logs/`（`tekit/` 目录 0777，与 `state/rootd-launch.log` 同理由 teksystemd 自己写）。`logs/` 不属于 `state/`，也不保存配置。

- **配置**：`LogCollectConfig`（`enabled`、`bootTrigger`、`keywords`、`presets`、`postTriggerSeconds`、`retentionDays`）是 `AppConfig.logCollect` 的一部分，随 `DevicePolicy` 经 `systemd.setPolicy` 推送。`LogCollector` 只在内存里保存最近一次配置：App 断开（含被强行停止）时持续记录照常运行，新的 daemon 实例由 App 重新推送。
- **采集**：`enabled` 开启后，先把日志缓冲区设为 32M（`logcat -b all -G`），失败依次退到 16M、8M、4M，并记录生效的大小；再起一个常驻的 `logcat -b all -v threadtime *:D`，逐行读取。`enabled` 关闭即销毁该进程并关闭未结束的条目。配置里的关键词、延长时长、保留天数随时生效，不重启采集。
- **触发**有四种：系统启动（采集开始时，需 `bootTrigger`）、关键词（logcat 某行包含任一关键词，不区分大小写）、预置项（`presets`，`LogKeywordPreset`）、立刻（`systemd.logTriggerNow`，采集未运行时返回 `UNAVAILABLE`）。预置项是 `KeywordMatcher.PRESET_PATTERNS` 里的正则，匹配系统服务自己写的 logcat 行：`FORCE_STOP` 是 ActivityManager 的 `Force stopping <包> …: from pid <n>`（`am force-stop` 与设置里的强行停止）；`CRASH` 是 AndroidRuntime 的 `FATAL EXCEPTION:` 与 libc 的 `Fatal signal <n>`；`APP_START` 是 ActivityManager 的 `Start proc <pid>:`（为 activity、service、broadcast、provider 拉起进程，即启动与唤醒）；`PACKAGE_CHANGE` 是 PackageManager 的 `installation completed for package:`、`Update package <包> code path from`，以及 ActivityManager 以 `pkg removed`、`deletePackageX`、`replace pkg` 结尾的 `Force stopping`。行格式以 android-36 模拟器的输出核对过；没有广播或包事件接收器。
- **条目**：触发时先把 `logcat -d -b all -v threadtime *:D`（回看）写入 `logcat.txt`、把 `dmesg` 写入 `dmesg.txt`，再写 `meta.json`（`LogItem`）。`postTriggerSeconds > 0` 时窗口保持打开，之后到来的 logcat 行**追加**到同一个 `logcat.txt`（回看已有的行按时间戳与最后一行去重，不重复追加）；窗口到期时重新取一次 dmesg、写 `closedAt` 并关闭。`postTriggerSeconds == 0` 只留快照，立即关闭。窗口打开期间再触发不会新开条目，而是把截止时间顺延一个窗口并给该条目加一个原因；同一时刻至多一个打开的条目。原因写成 `BOOT`、`MANUAL`、`KEYWORD:<关键词>` 或 `PRESET:<预置项>`；同一行同时命中时关键词优先。
- **所有者**：一个协程（`LogCollector`）独占采集状态（logcat 进程、打开的条目、配置），RPC、logcat 读取协程与窗口计时器都只向它发命令；logcat 进程只在它的停止路径销毁。`LogStore` 独占 `logs/items/`：条目 id 为 `<epochMs>-<seq>`，按时间排序；`systemd.logList` 返回最新在前，大小取文件当前长度；没有可读 `meta.json` 的目录跳过并记日志；上一个实例遗留的打开条目在启动时按日志文件的最后修改时间关闭。采集开始与每次关闭条目时清理早于保留天数的条目（至少保留 1 天）。
- **读取**：`systemd.logList`、`systemd.logDelete`、`systemd.logClear`、`systemd.logTriggerNow` 是普通 RPC（不持有租约）；`systemd.logClear` 经 `LogCollector` 先丢弃打开的条目（关闭文件、取消计时器），再删除全部条目，采集继续；文件内容经同步的 `ISystemdService.logOpen(paramsJson, out file[])` 以只读文件描述符返回，与 `openTaskSnapshot` 同形，条目 id 只接受 `<数字>-<数字>`。
- **生命周期**：自更新交接的 prepare 钩子停止采集（关闭打开的条目），recover 钩子按保留的配置恢复；退出钩子同样停止采集。

## 权限门禁与守卫

- 冷启动时权限页要求四项全绿才进入主界面：无障碍服务、AppOps `ACTIVATE_VPN`、always-on VPN 包、lockdown。
- 进入主界面后运行状态由状态页表达：运行状态卡为工作中 / 状态异常（权限缺失、Daemon 未连接、rootd 缺失、VPN Failed/Stopped）；异常时只为出问题的部分追加系统权限、激活 Daemon、VPN 卡片。
- teksystemd 的 `EnsureEngine`（`daemon/core/ensure/`）每 10 秒依次运行一组 `Ensurer`，各自读取设备状态并补齐缺失项：无障碍服务、AppOps `ACTIVATE_VPN`、always-on VPN 与 lockdown（这四项是权限门禁，`systemd.permissions` 的 `PermissionSnapshot` 只报告它们）、OEM mdmservice 的 AppOps `ACTIVATE_VPN` 置为 `ignore` 并在 `blockVpnConsent` 开启时禁用系统 VPN 授权对话框 `com.android.vpndialogs/.ConfirmDialog`（`VpnExclusiveEnsurer`，默认开启，保证只有 tekit 能激活 VPN）、`icon_blacklist` 里的 `vpn`（隐藏状态栏 VPN 图标）、`assistant`、USB 调试，以及三项设备能力：`DocumentsUiEnsurer`（`com.android.documentsui` 经 `IPackageManager.setApplicationEnabledSetting` 置为启用，关闭时恢复默认状态）、`BluetoothEnsurer`（与 USB 调试同一条路径，经 mdmservice 的 helper 策略维护一行 component 2 的设备策略覆盖：开启写入该行令合并策略允许蓝牙，关闭删除该行；tekit 不主动打开蓝牙，只允许）、`PersistentAppsEnsurer`（`Settings.Global` `persistent_app_white_list`，逗号分隔、无首尾分隔符，保证 `app.tekit` 与 `alwaysRunApps` 在列表中；与自己上一轮写入的集合对账，App 取消的条目会移除，自己没加过的条目不动；上一轮集合只在内存里，daemon 停止期间取消的条目留到卸载时清理）。App 在连接后与配置变化时调 `systemd.setPolicy` 推送 `DevicePolicy`（`usbDebugging`、`allowDocumentsUi`、`allowBluetooth`、`blockVpnConsent`、`alwaysRunApps`、`logCollect`），引擎立即执行一轮；App 推送策略前，跟随策略的 Ensurer 不被处理，只有 `PersistentAppsEnsurer` 不等待策略，从第一轮起就保证 `app.tekit` 在列表中。这三项不属于 `PermissionSnapshot`。每个写操作都持有同一把互斥锁，`stop()` 等待在途写入，停止后的引擎只报告；未解锁或 App 未安装时不做修复；单个 Ensurer 失败只记录，不影响其余。卸载时 `restore` 以相反顺序撤销各 Ensurer 保留的状态。App 被 force-stop 后无障碍服务会被系统移除，轮询在下一次检查时恢复（≤10 秒）。引擎不使用 `registerReceiver`：teksystemd 的 system Context 不是经 AMS 注册的应用进程，Android 9 上注册接收器会抛 `SecurityException`。
- directBootAware 组件在解锁前不执行激活/VPN/守卫流程。App 的两条后台轨道都在 `TekitApplication.onCreate`（任何后台入口创建进程都会经过它）武装，各自等 `ACTION_USER_UNLOCKED`：VPN 不受激活门禁，解锁后每次后台拉起都尝试 `startVpnIfReady`（前置不满足即空操作）；teksystemd 激活由 `ActivationMonitor` 事件驱动、仅在六门禁齐备时驱动一次，且本进程连过 daemon 后不自动重拉（见 [激活链路](assistant.md#app-侧自动激活策略)）。
- 用户进入主界面后不暴露 VPN/always-on 等内部状态的编辑入口。

## 应用列表与桌面

- 数据源：App 自己维护的 `managedApps` 包名清单；本地 APK 或 APK bundle（xapk/apks/apkm，“安装应用”或 `ACTION_VIEW`）选中后在确认对话框里选择 split 并安装，成功后进入清单。**不读 MDM 应用目录**，也不枚举其他已安装应用。
- PackageManager 只用于查询 `managedApps` 里的包是否仍存在、实际安装版本、名称和图标；不存在的条目在回到前台或清单变化时清理。
- “更新系统应用”按钮：App 向 teksystemd 现场拉取 OEM 登录态（`userInfo.id`、`classInfo[0]` 的 `schoolId/id`），用编译进来的 OEM SDK 凭据构造 `queryApplicationByConditionV7` 请求（业务 `sign`/`timeStamp` 表单字段 + `S-Auth-*` 验签头），POST 到进程内 passthrough 端口；该端口有 bootnetwork 时走其 WebSocket `passthrough` 取真实源站响应，没有 bootnetwork 时由 App 网络模块直连源站，bootnetwork 存在但转发失败时报错、不回退直连。响应归一化后 gzip 上传给 tekdaemon，tekdaemon 返回按包名的增量计划；用户在确认对话框里勾选要应用的条目（黑名单包的条目默认不勾选、排在最后）后，tekdaemon 按所选条目逐行写入 mdmservice 应用目录，保留 tekit 自己的条目与 `managedApps` 的条目，然后广播刷新。该操作不改变 App 的托管清单；没有可用登录态时提示无法查询。
- 行尾“卸载”：从 MDM 移除记录、调用 `systemd.uninstall`（teksystemd 用 PackageManager 删除包），成功后从 `managedApps` 移除。
- 桌面隐藏：tekit 安装的 App 和 tekit 自身不在 OEM 桌面显示。appnetwork 的 MITM 在 `POST /mdm/getHidingApps` 返回前重写响应：取 `level` 最大的 `AppHideModel`，把 `managedApps`、`PendingInstalls` 与 `app.tekit` 加入它的 `appHide`（`hidingFlag=1`、`appName=""`）。安装开始时先把包名放进进程内 `PendingInstalls`，`managedApps` 持久化后移除，所以 package-added 触发的请求也能命中新包。桌面隐藏不依赖 launcher 数据库，也不需要登录态。

## 整体卸载

系统页“卸载”打开的对话框按当前状态列出完整方案（不可编辑，不能执行的步骤置灰并写明原因），确认后执行：

- Daemon 已连接：`systemd.teardown` 依次卸载托管应用、清理 mdmservice 应用目录、移除 MDM 策略覆盖与 `install_whitelist` 条目、恢复 Android 设置（无障碍、always-on、VPN 图标、assistant、最小宽度、USB 调试、mdmservice 的 `ACTIVATE_VPN` app op 恢复默认、重新启用 VPN 授权对话框、文件应用恢复默认状态、删除蓝牙策略覆盖、从 `persistent_app_white_list` 去掉 tekit 与 `alwaysRunApps`），期间停掉权限守卫。前四步全部成功后，teksystemd 回复 App，再删除 `/data/local/tmp/tekit`（需要 rootd）、让 tekrootd 退出、卸载 `app.tekit` 并退出；有失败时保留数据与 App，恢复守卫，可重试。
- Daemon 未连接：只能手动卸载——依次对托管应用发 `ACTION_DELETE`，`app.tekit` 最后。

细节见 [App](app.md#卸载)。

## network 模块

- 私有接口固定为 `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/`：
  - `GET /status` → `{"network":"tekit","role":"boot"|"device","version":1}`
  - `WS /passthrough`（bootnetwork）：客户端帧 `{id,method,url,headers,bodyBase64}` → 原样请求源站 → `{id,status,headers,bodyBase64}`（`protocol.PassthroughRequest/Response`）。只转发到 `api.changyan.com`，其他 host 回 502。bootnetwork 无状态，只用于“绕过它的 mock 逻辑取真实数据”。
- bootnetwork 的每个路由在 `data/config/network.json` 的 `mocks` 里单独开关；关闭的路由不匹配，请求直接发往服务器。appnetwork 的开关是语义化的：`protocol.MockEndpoint` 按 `MockGroup` 分类，`TELEMETRY`（违规记录、dcp 上传）由 `AppConfig.blockTelemetry` 决定，`LOCAL_POLICY`（teaManage、userStrategy、devStrategy、wobSite、appSite）由 `useLocalPolicy` 与 `localPolicy` 的同名子开关决定，`HIDING`（三个 `getHidingApps` 重写）与 `REJECT`（应用列表查询）始终开启，`LOCAL_ADMIN`（`sendMessageV3`、`checkCodeV3`）是瞬时状态，由 `vpn` 模块的 `LocalAdminController` 持有：系统页的“打开本机管理”激活后拦截并返回成功，`checkCodeV3` 被首次响应或 5 分钟到期时关闭，其余时间透传（`checkCodeV3` 的路由处理器经 `onLocalAdminCheck` 通知控制器）。激活后 App 经 `systemd.startActivity` 启动 OEM 管理端 `LoginActivity`。开关在系统页的“高级系统设置”，`BuiltinMitm.routes` 每次请求重读。
- bootnetwork 的路由：4 个 MDM 空成功、dcp 上传空成功、teamanage/user/dev/wob/appsite 五个固定 mock（`application/json;charset=utf-8`）；`queryApplicationByConditionV7` 回 403 且不记录任何内容。
- appnetwork（App MITM）提供同样的路由、三个 `getHidingApps` 重写与同路径 `status`（role=device，不可关闭）。
- appnetwork 的隐藏响应是 `Rewrite` 路由：`api.changyan.com` 的 `/mdm/getHidingApps`，以及 `xktptapi.changyan.com` 的 `/mdm/getHidingApps` 和 `/smdm/getHidingApps`。先经 MITM 的上游取原响应（`api.changyan.com` 可走 relay 或直连，xktptapi 直连），再把 `managedApps + PendingInstalls + app.tekit` 注入 `level` 最大的 `appHide`；`data` 为空时新建 `level: 0` 的 `AppHideModel`。主 API 的条目带 `class`，xktptapi 的条目不带。支持 identity/gzip，其他编码原样通过。
- MITM 的 passthrough 上游：探测到 bootnetwork 时对 `api.changyan.com` 的透传请求经其 WebSocket `passthrough` 转发（失败回 502，不回退直连）；没有 bootnetwork 时直接请求源站。App 自己发出的 MDM API 请求走进程内专用 passthrough 端口，规则相同且不经过 MITM 路由/mock，因此 App 本地拦截不会被 bootnetwork 再处理一次。

## 自更新

- App 选择 `tar.zst`，在 App 内解包校验后把 `current/` 四个文件逐个以文件描述符交给 tekdaemon；tekdaemon 独占实例，做 staging 校验（APK md5，以及 PackageManager 解析出的包名、versionCode、签名证书 MD5，v1/v2/v3 签名均可），用 `RENAME_EXCHANGE` 一次互换 `staging/current` 与 `current`，回复 App `restarting`，再把实例交接给新 release 的 `current/teksystemd daemon`；新 release 没有拿到实例锁时换回旧 release 继续运行。
- 新 release 负责用 `PackageInstaller` 会话装新 APK、按新 `version.json` 重写 tekit 自己的 `APP_INFO` 行，并从新的 `current/tekrootd` 重新拉起 tekrootd；App 安装失败时把 `previous` 互换回来并交接给它。
- 状态机、每个崩溃点的恢复方式、跨版本冻结契约、版本化记录的升级/备份/回滚规则，见 [升级与迁移契约](upgrade.md)。

## 构建

```bash
node build.js android   # APK（不含 native 二进制）
node build.js boot      # network/installer Vite bundle
node build.js update    # tekit-update.tar.zst（设备更新包）
node build.js package   # tekit-update.tar.zst + host 包 tekit.tar.zst
node build.js all
```

- `tekrootd` 静态二进制只存在于 `android/daemon/build/native/<abi>/tekrootd`，由 `tools/release/update-package.js`
  与 APK 一起打进设备更新包的 `tekit/current/`。
- host 包只有内嵌的 `data/installer/update.tar.zst` 作为设备载荷，没有单独的 `apk/` 目录；
  它与独立发布的 `tekit-update.tar.zst` 是同一个文件。
- 发布物包含两个压缩包（`tekit.tar.zst`、`tekit-update.tar.zst`）；APK 作为更新包的一部分发布。
- release APK 开启 R8 压缩与优化，但不混淆（`-dontobfuscate`），保留类名便于读日志；`app.tekit.daemon.**`
  整体保留，因为 teksystemd/tekadbd 由 `app_process` 按类名启动，且实现了只在设备框架里存在的
  hidden-api 接口。规则在 `android/app/proguard-rules.pro`，其中的 `-dontwarn` 列表与
  `android/hidden-api` 的类一一对应。
- APK 内的 native 库与 dex 不压缩存放，两个压缩包用 zstd 19 级多线程（`tools/release/tar.js`）压缩。
- Gitee 单个附件上限 100 MB，`tools/release/package.js` 另把两个压缩包按 90 MiB 切成分卷，和
  `SHA256SUMS` 一起放在 `develop/release/out/volumes/`（`tekit-update.tar.zst.001`…、`tekit.tar.zst.001`…）。
  App 自更新直接逐卷读取；host 包分卷需先 `cat tekit.tar.zst.0* > tekit.tar.zst` 合并。

## 错误模型

所有进程共用 `protocol` 的 `ErrorCode`，每个码自带 `mayHaveExecuted`：`UNAVAILABLE`、`BAD_REQUEST`、`UNKNOWN_METHOD`、`NOT_FOUND`、`PERMISSION_DENIED`、`PROTOCOL` 表示未执行；`TIMEOUT`、`DISCONNECTED`、`IO_ERROR`、`INTERNAL` 表示可能已执行，消费方不能按“没发生”清理。

### 错误信息

RPC 帧只携带 `code` 与 `message`，异常的 cause 链不会过线，所以错误信息要在转换处写全。下面是建议做法：

- 边界转换时，消息最好写成“做什么、对什么”的上下文加原始描述：`"could not read $path: ${failure.describe()}"`。`protocol` 的 `Throwable.describe()` 给出类名、消息和 cause 链（`RpcException` 只取消息，避免重复类名）；单独的 `failure.message` 经常为空或缺少类名，不足以定位。
- 回退到 `null`/默认值时，尽量只针对预期的那一种失败（例如 `NOT_FOUND`、`ENOENT`）；其他失败照常抛出，至少记录日志。整段吞掉会把权限错误、文件损坏当成“没有”。
- `catch` 的宽度与要处理的异常对应：只处理 `RpcException` 的地方不 `catch (Exception)`。RPC `Handlers` 是例外，它兜住所有 `Throwable`（隐藏 API 可能抛 `LinkageError`），对非 `RpcException` 先记录完整堆栈再转成 `INTERNAL`。
- App 本地状态（`AppState`）的读写失败在 `ProductRuntime.update` 一处转换成 `IO_ERROR`/`PERMISSION_DENIED`，调用方只按 code 处理。
- 解析或改写外部载荷时，区分“不适用”和“形状不对”：MITM 的 `RouteAction.Rewrite` 返回 `null` 表示无需改写；源站应答无法按预期解析时抛 `UnexpectedOriginResponse`，`MitmServer` 记录后原样放行。代理生成的 400/502 正文带上 `describe()` 的结果。
- 诊断、汇总类输出（如 installer 的诊断报告）里某一段读取失败时，写出失败原因，不让这一段静默消失。
- UI 显示错误时用 `RpcError.message`；本地化前缀与原始消息拼接（如 `config_save_failed`），不替换掉原始消息。

`ErrorCode.transient`（`UNAVAILABLE`、`DISCONNECTED`、`TIMEOUT`）表示对端未就绪、忙或没有应答，同一请求稍后可能成功；只有幂等的请求才按它重试（App 连接后的配置采纳、USB 调试、显示基准、部署交接与 reconcile，teksystemd 的 tekrootd 重连）。

teksystemd 与 tekrootd 之间同一时刻只有一个请求在线（tekrootd 本身串行处理）。tekrootd 保证每个请求在 `TK_OPEN_HELPER_TIMEOUT_MS + TK_HELPER_TIMEOUT_MS`（`proto.h`，5s + 30s）内回复，teksystemd 对每个请求从发出起等 `RootdProtocol.REPLY_TIMEOUT_MS`（40s）；超时说明 tekrootd 卡死，链路关闭，请求以 `TIMEOUT` 失败。tekrootd 失去控制者后保留 `TK_NO_CONTROLLER_EXIT_MS`（`proto.h`，60s；`RootdProtocol.NO_CONTROLLER_EXIT_MS`）：这段时间内的重连直接接管，超时则按 SHUTDOWN 的路径退出（关闭 helper、释放抽象 socket）；该时长覆盖自更新交接（20s 拿锁 + 3s 稳定）与 tekboot 等锁（45s）。tekrootd 只在两个请求之间接受新的控制者，所以重连时 HELLO 最多等一个请求的时长（40s + 2s）才判定监听中的 tekrootd 已死并拉起替换者；socket 上没有监听者时立即拉起。调用方被取消时请求仍在 tekrootd 里执行，下一个请求先等它的回复再发出。重新连上 tekrootd 即说明它已处理完之前的所有请求，所以结果未知的文件操作（如自更新的目录互换）在重连后按文件系统实际状态判断。mdmservice 应用目录的逐行写入不是整批事务；单行失败按 provider 异常映射为 `PERMISSION_DENIED`/`UNAVAILABLE`/`INTERNAL`，按包名的增量写入使其幂等。

## 文档索引

- [App](app.md)：UI 导航（状态/应用/网络/系统）、权限页与状态页、应用列表/安装/卸载、整体卸载、自更新。
- [网络页](proxy.md)：metacubexd/GeckoView、mihomo 配置目录编辑、内核重载。
- [引导安装](bootstrap.md)：installer、tekadbd、tekboot、deploy.json。
- [MDM 接入与代理](mdm.md)：应用目录、增量写、列表刷新、network。
- [assistant](assistant.md)：assistant dock（最近任务、全部应用）、隐藏入口与激活可靠性。
- [OkHttp](okhttp.md)：vendored 源码、移除的证书 blocklist、升级步骤。
- [升级与迁移契约](upgrade.md)：自更新状态机、冻结契约、状态记录的版本迁移。

## 约束

- Android 9（SDK 28）是 minSdk 和目标兼容基线；隐藏 API 按 API 级别分支。
- 只依赖 UID/DAC 与 Capability；不写 SELinux 策略，也不依赖 SELinux 的放行或拦截。
- 部署文件只在 `/data/local/tmp/tekit/` 下；`state/` 只含部署状态、临时状态与通信凭据。
