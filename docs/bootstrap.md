# 引导安装与激活

boot installer 负责把 tekit 部署到设备：推送部署文件、启动 shell 侧的 `tekadbd`、由它驱动工程模式把 `teksystemd boot` 交给 uid 1000，之后 tekboot 完成网络校验、MDM 写库、白名单广播、应用安装与 App 交接。installer 不改写正在使用的部署：已有 release 的设备上，新 release 与部署记录种子都先放在独立位置，在持有相应锁的进程里才生效（见[原子化部署](#原子化部署)）。

## 发布输入

一个 tekit host 发布包包含：

```text
boot/network/index.cjs
boot/installer/index.cjs
data/installer/update.tar.zst
data/config.examples/{network,installer}.json
```

`data/installer/update.tar.zst` 就是设备自更新包 `tekit-update.tar.zst`，格式为顶层
`tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`。installer 的设备载荷只来自更新包，
`tekrootd`、`teksystemd` 与 APK 统一打包并由它分发。host 包内嵌的更新包与独立发布的
`tekit-update.tar.zst` 是同一个文件。更新包由 `node build.js update` 生成，`node build.js package`
负责把它放进 host 包。

## 配置

installer 只读 `data/config/installer.json`：

```json
{
  "appConfig": {
    "mocks": { "teaManage": true, "userStrategy": true, "devStrategy": true, "wobSite": true, "appSite": true }
  }
}
```

- installer 只要求文件顶层是 JSON 对象且含 `appConfig`；`appConfig` 原样写入 `deploy.json`，
  内容由设备侧 `protocol.AppConfig` 校验（`mocks`、`usbDebugging`、`autoActivation`、`findProcess` 都可省略，
  由 App 的默认值补齐）。

## installer 流程

1. 等待唯一在线 adb 设备，绑定 serial；读取设备信息与 ABI。
2. 解压 `<data>/installer/update.tar.zst` 并严格校验：
   - 顶层只有 `tekit/current/`，恰好四个普通文件；
   - `version.json`（ReleaseManifest）字段完整合法；
   - `md5(tekit.apk)` 等于 `version.json.apkMd5`；
   - `teksystemd` 是预期的 boot|daemon 启动脚本；
   - `tekrootd` 是 ELF64 静态可执行文件，其架构与设备 `ro.product.cpu.abi` 一致。
3. 读 `current/version.json` 的 `versionCode`，决定落点 `<release>`：没有 release、`version.json` 无法解析（不完整的 release）或 `versionCode` 小于 49（`FIRST_ATOMIC_DEPLOY_VERSION_CODE`，首个包含原子化部署的 release）时是 `current/`；`versionCode` 不小于 49 时是 `incoming/`（先 `rm -rf incoming`，再创建，0755）。同时创建 `/data/local/tmp/tekit/{staging,previous,state}`（0777）。若已有旧 `state/deploy.json`，先备份到 `state/backup/installer-<ts>/`。
4. 生成本次的 `deployId`（32 位 hex），推送（每个文件先 `rm -f`；`<release>` 是新目录或首次部署，没有别的进程在读它）：
   - `<release>/tekit.apk`（0644）
   - `<release>/tekrootd`（0755）
   - `<release>/teksystemd`（0755）
   - `<release>/version.json`（0644，最后推送：它标记一个完整的 release）
   - `state/token`（32 位 hex，0644）：只在设备上没有合法 token 时推送；已有的 token 不动（运行中的 tekrootd 与 teksystemd 用着它）
   - `state/deploy-seed.json`（0644，最后推送）：
     ```json
     { "version": 4,
       "deployId": "<32 位 hex>",
       "deploy": { "appConfig": { ... },
                   "release": { "versionCode": 0, "versionName": "", "apkMd5": "", "signature": "" } },
       "status": { "phase": "starting", "detail": "installer deployed", "updatedAt": 0 } }
     ```
     `deploy.release` 是更新包的 `version.json`；installer 不写 `state/deploy.json`。
5. 启动 tekadbd（用推送上来的 APK 作为 app_process classpath，即 `<release>/tekit.apk`：tekadbd 总是新 release 的代码）：
   ```text
   nohup app_process -Djava.class.path=<release>/tekit.apk \
       /system/bin --nice-name=tekadbd app.tekit.daemon.adbd.TekAdbdMain \
       </dev/null >/dev/null 2>&1 &
   ```
6. 每 1s 轮询 `state/deploy.json`，只认 `deployId` 等于本次的记录（tekadbd 采纳种子之前，里面是上一次部署的记录，被忽略）：`starting / launching / booting / network_checked / mdm_written / installing / app_installed` 继续；`complete` 成功退出；`failed` 带 detail 报错；总超时 1800s。记录还不是本次的或仍停在 `starting/launching` 时，每 10 次轮询检查 tekadbd 是否还在，已退出就报错并附设备现场（含未被采纳的 `deploy-seed.json`）。

## tekadbd（uid 2000，bootstrap 专用）

1. 采纳种子：持 `tekdeploy` 锁读 `state/deploy-seed.json`，把它写成 `state/deploy.json`（替换上一次部署的记录）并删除种子；记录已经是同一 `deployId` 时（上次采纳在删种子前崩溃）保持记录不变。没有种子时沿用现有记录。此后 tekadbd 的所有写入都带这个 `deployId`。
2. `UserManager.isUserUnlocked` 为 false 时等待解锁。
3. 阶段不是 `starting/launching`，或记录已不是本 `deployId` 的，就直接退出；否则把 status 改为 `launching`（持 `tekdeploy` 锁 read-modify-write，保留 `deploy` 段）。
4. `am start -W com.sprd.engineermode/.EngineerModeActivity`。
   - 通过反射获得 `android.app.UiAutomation`（系统 API）并 `connect()`：Android 9 使用
     `UiAutomation(Looper, IUiAutomationConnection)` + 本地 `UiAutomationConnection`（uid 2000 持有
     `RETRIEVE_WINDOW_CONTENT`）。然后与 App 激活共用的 `EngineerModeAutomator` 按工程模式实际结构完成：
     - 先确认 `DEBUG&LOG` tab 处于 `selected`，未选中就点它（Activity 可能恢复上次 tab）；
     - 点击 `Adb shell` 行（该行在无障碍树里不可点击，按 bounds 中心注入 `SOURCE_TOUCHSCREEN` 的 tap）；
     - 看到 `com.sprd.engineermode:id/adb_shell_cmd1` 后检查首个命令行的 `start_btn1`：显示 `END` 说明上一次的命令还在运行，先点它恢复为 `START`；再写入固定命令并回读；
     - 回读通过后点击 `start_btn1`（此时为 `START`），再按 Home。
   - 步骤推进以“下一页结构可见”为准（tab selected / `Adb shell` 行 / `adb_shell_cmd1` / `start_btn1`），
     不把 click/tap 的返回值当作成功。
5. 轮询 `state/deploy.json` 直到 phase 不再是 `launching`（tekboot 已写 `booting` 接管）、记录换成了别的 `deployId`（更新的部署接管）或超时；自动化失败或超时时，只在记录仍是本 `deployId` 且是 `launching` 时写 `failed`（同样持锁比较），然后退出。
   - 工程模式的行在无障碍树里通常不可点击（`Adb shell` 是 TextView 套在非 clickable 的容器里），所以没有可点击祖先时按节点 bounds 中心注入一次点击：tekadbd 用 `UiAutomation.injectInputEvent`，App 激活用 `AccessibilityService.dispatchGesture`。

## tekboot（uid 1000）

`teksystemd boot` 与普通 daemon 共用 core，只有启动决策不同。

两个入口共用抽象 socket 实例锁 `teksystemd`。持锁进程在这个 socket 上 accept：对端 uid 为 1000 且写入单字节 `0x59` 时让位：最多等 30s 让正在运行的工作结束，然后退出（见 [系统架构](architecture.md#teksystemd-实例生命周期)）。`boot` 入口拿不到锁时先发这个请求，再最多等 45s 拿锁，所以覆盖部署时仍在运行的 daemon（包括仍在部署的 tekboot）会让位给新的 tekboot；`daemon` 入口不发请求，只等 5s，已有实例在运行时直接退出。发布本机制之前的 release 不会响应请求，覆盖它时新的 tekboot 仍会拿不到锁退出，需要先重启设备。

阶段（`state/deploy.json` 的 `status.phase`）：

1. `starting`：installer 写入；等待解锁（若尚未解锁）。
2. `launching`：tekadbd 正在注入（由 tekadbd 写）。
3. `booting`：tekboot 解锁后接管记录（只从 `starting` 到 `app_installed` 之间的阶段接管）。随后确保 `tekrootd` 在线，再让 `current/` 持有 installer 推送的 release（见[原子化部署](#原子化部署)）。每次拉起前都重新 `setprop persist.sys.cmdservice.enable enable`（`cmd_skt` 命令通道是一次性的，关闭后必须重新 arm），向 `cmd_skt` 发送 `trap '' HUP; exec /data/local/tmp/tekit/current/tekrootd --token … </dev/null >state/rootd-launch.log 2>&1 & /system/bin/sleep 1`：`trap`/`exec` 是 shell 内建，`tekrootd` 从 exec 起就忽略 SIGHUP；命令最后让 shell 多活 1s，因为 `cmd_skt` 在 shell 返回后会回收命令的 pty 与进程组，裸 `&` 会让命令在 fork 的同一瞬间“结束”，启动慢的守护进程可能在 `setsid()` 之前被一起回收。`tekrootd` 启动后先迁出 `cmd_services` 的进程 cgroup（见 [系统架构](architecture.md#进程)），再 `setsid()` 脱离它的会话/进程组，然后 bind 抽象 socket（已被另一个 `tekrootd` 占用时替换它，见 [升级与迁移契约](upgrade.md#tekrootd-的让位规则)），启动与 bind 日志写 logcat tag `tekrootd`。teksystemd 拉起前先把 `rootd-launch.log` 写成带标记的文件（uid 1000，保证可读），命令的 `>` 会截掉标记。socket 上没有监听者时立即拉起；有监听者但 HELLO 没有应答时，先等一个请求的时长（42s，它可能正在执行请求）再拉起替换；单次拉起后最多等 10s 连接，整体预算 90s，未上线会再次拉起；连接失败时 `status.detail` 会说明日志是缺失、标记仍在（命令服务没执行这行）、为空（执行了但 `tekrootd` 没写出输出），还是带上日志尾部。tekrootd 上线后清掉上一次自更新留在 `staging/`、`previous/` 的内容，把 `update.json` 记为 `idle`：全新部署覆盖未完成的自更新，自更新状态机在部署结束后才开始恢复。
4. `network_checked`：做 bootnetwork 校验：
   `GET https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status`，TLS 用编译进 daemon 的证书（`develop/release/cert/iflytek.pem`）做固定校验，要求 `network=tekit`。失败即 `failed`（DNS/TLS 劫持没生效或对端是源站）。
5. `mdm_written`：self MDM 记录由 `current/version.json` + 固定常量 + 编译进 daemon 的下载地址推导；`NAME`/`ICON`/`SOURCE` 借用已有条目（随机一个包名非空的条目，两库同一个选择），`tekmdmstored`/`tekmdmserviced` 以增量 `sync`（ensureRow=self）写两个库，store 再原地隐藏 `app.tekit`（`HIDE_APP_DB` LEVEL=1/HIDING_FLAG=1）。
6. `installing`：测量显示密度基准（见 [App 设置](app.md#设置)，失败只记日志），把 `app.tekit` 加入 `install_whitelist`（`Settings.Global`），再广播 `MdmRefeshServiceData`（`isOnlyWhiteList=true`、`syncApplist=1`、`serviceSyncWhiteUrl=true`）并固定等待 2s，然后以系统 UID 开 `PackageInstaller` 会话（installer=`com.android.packageinstaller`），把 `current/tekit.apk` 作为只读 fd 写入会话并 commit，结果经本地 `IIntentSender` 读回、再确认 `PackageManager` 版本不低于目标，超时 10 分钟。
7. `app_installed`：用 system Context 启动 App；等 App 采纳配置后调 `systemd.deployComplete`。
8. `complete`：把 deploy 段清空；进程继续以运行态 daemon 存在（同一进程复用 core），App 通过 bridge 连接。

tekboot 从开始到 `app_installed` 一直独占实例（期间 App 的写操作返回 `UNAVAILABLE`）。每次推进都持 `tekdeploy` 锁确认记录仍是本进程读到的 `deployId`、且处在本进程上一次写入的阶段；记录已被重跑的 installer 的 tekadbd 换成了新的 `deployId` 时，本次部署失败退出（不写 `failed`），由新的 tekboot 接管。

失败时写 `failed` 并保留现场；installer 重跑幂等（MDM 按包名增量写，`install_whitelist` 幂等加入，刷新广播与安装会话可重复）。

tekboot 启动时只有记录已到 `app_installed` 或 `complete`、且已安装 App 的 versionCode 不低于 release 时才续跑：`complete` 直接清空 deploy 段，`app_installed` 只重做启动 App 与等待交接。记录是 `failed` 时不部署（installer 已报告失败，重跑 installer 才重新部署），进程以运行期 daemon 继续。其他阶段（包括 installer 新写的 `starting`）一律完整执行，已安装同版本或更高版本的 App 也会重新写库并重装，因此允许同版本部署。

## 原子化部署

`current/` 在任意时刻都是一个完整的 release（[升级与迁移契约](upgrade.md#更新状态机)），而旧 teksystemd 在推送期间仍在运行：它可能做自更新的 `RENAME_EXCHANGE`、经 `RootdLink.restart` 执行 `current/tekrootd`、在交接时执行 `current/teksystemd`，旧 tekboot 也可能在推进记录。所以 installer 只往不会被任何进程读取的位置推送，生效的一步由持有锁的进程完成：

| 对象 | installer 推送到 | 谁、持什么锁、怎样生效 |
| --- | --- | --- |
| 部署记录 | `state/deploy-seed.json` | tekadbd 持 `tekdeploy` 锁，把种子写成 `state/deploy.json` 并删除种子；写入前后记录都是完整文件（临时文件 → rename） |
| release | 设备 release 的 versionCode ≥ 49：`incoming/`；没有、不完整或更早的 release：直接 `current/` | tekboot 持 teksystemd 实例（实例锁与独占），经 tekrootd 把 `incoming/` 与 `current/` 做一次 `RENAME_EXCHANGE` |

- **直接写 `current/`** 用于首次部署（没有旧实例和旧记录），以及设备 release 的 versionCode 小于 49 的重新部署。`version.json` 最后推送，被中断的推送不会留下看起来完整的 release；`version.json` 缺失或无法解析时重跑仍直接写入。tekadbd 从 `current/tekit.apk` 启动；种子里的 `deploy.release` 与 `current/version.json` 相同，tekboot 只清理 `incoming/`，不会交换。
- **deployId**：种子里的 `deployId` 标识一次 installer 运行；tekadbd、tekboot、`DeployStore.fail` 的每次写入都在 `tekdeploy` 锁内比较记录里的 `deployId`，不符就不写（阶段集合只负责"只从自己负责的阶段推进"的语义）。`complete`（App 确认交接）在同一把锁内读出记录再写回，保留 `deployId`。installer 只认自己的 `deployId`，所以旧记录、旧 tekboot 的失败都不会被当成本次结果。
- **切换在 tekboot 里发生**：tekboot 拿到实例锁（旧实例已让位）并认领记录（`booting`）、tekrootd 在线之后，比较 `deploy.release` 与 `current/version.json`。不同时要求 `incoming/version.json` 等于 `deploy.release`，交换 `incoming/` 与 `current/`，删除换出来的旧 release（现在在 `incoming/`），再经实例交接启动新 release 的 `current/teksystemd boot`；新的 tekboot 看到 `current/` 已是目标 release，从已认领的记录继续。交换结果未知时按 `current/version.json` 判断（同自更新）。相同时只清理 `incoming/`。比较 manifest 使每一步都可重入：崩溃在交换之后、清理之前，重启后 `current/` 已是目标，不会换回。
- **为什么不在 tekadbd 里切换**：tekadbd（uid 2000）拿不到实例锁，旧实例仍可能同时切换 `current/`；Java 层没有 `RENAME_EXCHANGE`，两次 rename 之间 `current/` 不存在。**为什么 tekadbd 总是从新 release 的 APK 启动**：键入工程模式的命令固定是 `sh current/teksystemd boot`，在切换之前它运行的是旧 release；所以采纳部署记录的逻辑放在 tekadbd（新 APK）里，切换之后的步骤放在 tekboot 里，切换只用旧 release 里已有的 tekrootd 的 `FILE_EXCHANGE`。
- **直接写入的并发窗口**：`incoming/` 切换由设备上 release 的 tekboot 执行，所以只有包含本机制的 release（versionCode ≥ 49）走它；更早的 release 的 tekboot 不认识 `incoming/`，也读不了版本 4 的记录。覆盖它们时 installer 直接写 `current/`，推送期间这类设备上仍在运行的旧 daemon 不受保护（可能从 `current/` 启动或自更新切换），这个窗口只在重新部署旧设备时出现。`FIRST_ATOMIC_DEPLOY_VERSION_CODE`（`boot/installer/src/pipeline.js`）必须等于包含本机制的首个发布的 versionCode。

## App 激活（已安装后）

App 的 `EngineerModeActivation` 使用与 tekadbd 相同的 `android/activation` 逻辑，只是节点来源是 App 自己的 AccessibilityService：

- 检查无障碍已启用（未启用则权限页引导）。
- 打开工程模式 Activity。
- 点击 `DEBUG&LOG` → `Adb Shell`。
- 输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`，START，Home。
- 等待 teksystemd 通过 bridge 推送 Binder。

App 的后台轨道在 App 进程启动（含 `BOOT_COMPLETED`）时经 `TekitApplication.onCreate` 武装；**directBootAware 只保证组件可启动，流程必须等用户解锁**（未解锁时等待 `ACTION_USER_UNLOCKED` 再开始）。激活还要求锁屏已解除：锁屏显示时工程模式 Activity 会开在锁屏之后，`rootInActiveWindow` 是锁屏窗口，所以 `ActivationMonitor` 的门禁要求锁屏已解除（监听 `ACTION_USER_PRESENT`）再激活。

## 状态文件与回滚

`state/deploy.json`：见 architecture；格式变化与回滚时的恢复见 [升级与迁移契约](upgrade.md)。

- teksystemd 与 tekadbd 都直接写 `state/`（0777，临时文件 → fsync → rename，记录文件 0644），所以 tekrootd 上线之前的失败也能写进 `state/deploy.json`。两者的每次读-改-写都持抽象 socket 锁 `tekdeploy`，只写自己 `deployId` 的记录，并且只从自己负责的阶段写：tekadbd 只写 `starting`/`launching`，tekboot 接管后只从自己上一次写入的阶段推进。installer 不写 `state/deploy.json`。
- 失败处理：

  - 网络校验失败：检查设备 DNS 是否指向 boot network、证书是否匹配，修正后重跑 installer。
  - tekadbd 失败：`status.detail` 给出具体阶段（工程模式缺失、窗口未出现、输入回读失败等）。
  - tekboot 失败：写 `failed` 后进程退出并释放 `teksystemd` 锁，installer 可以直接重跑；bootstrap 进行中重跑时，新的 tekboot 请旧实例让位，旧实例最多等 30s 后退出。
  - 安装超时或 `PERMISSION_DENIED`：目标包未进 `install_whitelist`，或 OEM 对 installer=`com.android.packageinstaller` 的无提示安装放行与预期不符，保留现场排查后重试。
  - `deploy.json` 丢失/损坏：备份到 `state/backup/`，installer 重跑会重新写入（tekadbd 采纳新种子）。
  - `incoming/` 里有旧 release 残留且 shell 删不掉（属于 uid 1000/root）：installer 的 `rm -rf incoming` 会报错；tekboot 在每次部署里清理它，或手动用 root 清理。

## 排障

`state/deploy.json` 的 `status.detail` 是失败/当前步骤；teksystemd 的 JVM 日志在 logcat tag
`teksystemd`（启动阶段崩溃看 `AndroidRuntime`），根守护进程的启动/bind 日志与 helper 启动记录在 tag
`tekrootd`，`cmd_skt` 的返回输出在 tag `teksystemd-rootd`（控制 token 会脱敏）。

`state/rootd-launch.log` 由 teksystemd 在拉起前写成一个带标记的可读文件；拉起命令运行时用 `>` 截掉标记，
之后是命令的 stdout/stderr。拉起失败时 `status.detail` 区分三种状态：日志缺失、标记仍在（`cmd_skt` 没执行
这行）、文件为空（执行了但 `tekrootd` 没来得及写出任何输出）；有输出时带上尾部。installer 在部署停滞或失败时
会附带设备现场（deploy.json、相关进程、相关 logcat 尾部），不需要再手动开一次 logcat。
