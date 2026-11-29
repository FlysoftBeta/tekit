# App

App 是 Jetpack Compose 单 Activity 应用，minSdk 28，targetSdk 37。App 是运行期状态的 source of truth：配置、tekit 安装的 App 清单、V7 请求记录、mihomo profile 都在 App 的 device-protected storage。

## 入口与启动

- 没有 launcher 图标；`MainActivity` 只保留 APK `ACTION_VIEW`。
- `AssistantActivity` 注册 `android.intent.action.ASSIST`。
- App 声明 `directBootAware`；`BootReceiver` 收到 `BOOT_COMPLETED` 后**等用户解锁**（`UserManager.isUserUnlocked`，未解锁则等 `ACTION_USER_UNLOCKED`）再执行 `StartupCoordinator`：按权限状态启动 VPN；自动激活 daemon 还要等锁屏解除（`KeyguardManager.isKeyguardLocked`，锁屏显示时等 `ACTION_USER_PRESENT`），因为无凭据设备开机即解锁用户，滑动锁屏仍会盖住工程模式页面。
- `TekitVpnService` 也是 directBootAware，但任何激活/VPN/权限流程都不在解锁前执行。

## 权限与运行状态

冷启动时四项权限不满足就强制显示权限页，不能进入主界面：

1. 无障碍服务 `app.tekit/app.tekit.EngineerModeActivationService` 已启用；
2. AppOps `ACTIVATE_VPN` 为 allow；
3. Always-on VPN 包是 `app.tekit`；
4. Always-on VPN lockdown 已开启。

进入主界面后不再因为权限变化被踢回权限页；首页“运行状态”卡片显示：

- **工作中**：四项权限满足、Daemon 已连接、rootd 存在、VPN 为 Starting/Running。
- **状态异常**：其余情况。

正常时卡片不可点击；异常时点击进入“运行状态修复”页。该页包含四项权限检查、Daemon 状态、VPN 状态与重试、环境与激活入口，不只处理权限问题。权限页和修复页的权限项仍提供标准系统设置按钮；进入权限流程时调用 `systemd.repairPermissions`，仍不满足的项显示状态。

权限守卫由 teksystemd 每 10 秒轮询补齐，同时把 `vpn` 加进 SystemUI 的 `Settings.Secure` `icon_blacklist` 以隐藏状态栏 VPN 图标（设置不存在时先补上 SystemUI 默认的 `rotate,headset`；这一项不属于四项权限，不进权限页）；App 被 force-stop 后无障碍服务会被系统移除，轮询在下一次检查时恢复（≤10 秒）。guard 不使用 `registerReceiver`：teksystemd 的 system Context 不是经 AMS 注册的应用进程，Android 9 上注册接收器会抛 `SecurityException`。

所有权限写入都由 teksystemd 完成（system UID + hidden API），App 不直接写 Settings。

## 导航

- 竖屏：底部 `NavigationBar`，两栏：首页 / 应用。
- 横屏：Material3 `NavigationRail` 固定在最左边，内容区在右侧。
- 系统栏透明（edge-to-edge）：内容按系统栏 inset 留白，`NavigationBar` / `NavigationRail` 的容器背景延伸到状态栏与系统导航栏下方。
- 全屏详情：设置 / 环境 / 运行状态修复。横屏时详情显示在内容区，导航栏保留；竖屏时详情占满内容区。
- 首页：运行状态卡片、应用摘要。
- 应用页：混合显示应用目录、本地 APK 和 tekit 已安装应用；右上角 `+` 用自写 FilePicker 选本地 APK，⚙ 进入设置；页内有“更新应用列表”按钮与刷新状态行。

主界面不提供 VPN、always-on、系统更新等内部状态的编辑入口。

## 应用列表

应用页的行是以下集合的并集，**不扫描系统里其他已安装应用**：

- 应用目录（`AppConfig.catalogs`，每项是以 `/` 结尾的服务器根地址，可为空；按 packageName 取最高 versionCode）。
- 本地导入 APK（device-protected `files/local-catalog`，文件名是 APK MD5）。
- App 自己维护的 tekit 安装清单（`AppState.managedApps`，包名列表）。

已安装状态、名称、图标和版本只对 `managedApps` 里的包查询 PackageManager。非托管包即使系统里已安装，也不作为已安装行显示。

每行显示名称、包名、已安装版本、可用版本；动作：

| 状态 | 按钮 |
| --- | --- |
| 非托管、有可用来源 | 安装 |
| 已由 tekit 安装，可用 versionCode 更高 | 更新、卸载 |
| 已由 tekit 安装，没有更高可用版本 | 卸载 |

更新是可选的独立按钮，不会强制更新；卸载随时可用。可用版本取应用目录和本地 APK 中同包名的最高 versionCode，与来源无关。

`managedApps` 会在每次列表刷新、`ON_RESUME`、安装/卸载完成后按 PackageManager 校正：`NameNotFoundException` 的包从清单中删除并持久化，其他入口卸载造成的 hanging 条目不会保留。正在安装/更新/卸载的包跳过校正。

安装/更新：

1. 下载或复制 APK 到 App 私有目录，校验 size/md5；
2. `systemd.mdmUpsert` 写两个 MDM 数据库；
3. 复制到 `/sdcard/Android/data/app.tekit/files/tekit/<md5>.apk`，调 `systemd.mdmInstall`；
4. teksystemd 复制到 `/sdcard/Download/tekit.apk`，向 `MdmSilentInstallReceiver` 发广播；
5. `PackageManager` 确认版本后删除两个 APK；
6. 广播 `MdmRefeshServiceData`；
7. `managedApps` 加入该包。

卸载：

1. `systemd.mdmRemove` 从两个库删除记录；
2. `systemd.uninstall` 由 teksystemd 通过 PackageManager 删除包；
3. 广播 `MdmRefeshServiceData`；
4. `managedApps` 移除该包。

## 应用目录

- 设置中的“应用目录”每行填一个服务器根地址，必须以 `/` 结尾。
- App 固定追加 `api/v1/manifest`，不识别完整 manifest 地址，也不做 URL 归一化。
- 地址只允许 http/https；读取失败时在应用页显示 server status、URL 和响应摘要。
- 应用目录不是独立页面，它的可用应用直接混在应用页列表中。

## 更新应用列表

按钮（不是开关）：

1. App 读取 appnetwork 记录的最近一条 V7 form body；没有记录时提示先让 OEM 应用发起一次列表请求。
2. 探测 bootnetwork（证书固定 TLS `GET https://api.changyan.com:44752/<uuid>/status`）：
   - 有合法响应且 `role=boot`：通过 `wss://.../passthrough` 把请求原样转发，取回真实源站响应；
   - 无有效数据：视为 bootnetwork 不存在，直接请求源站。
3. 解析 `list`/`dataList`，归一化成 `AppListPayload`，空/重复包名丢弃并计数。
4. gzip 后分块上传（`systemd.appListBegin/Chunk/Commit`），显示同步/新增/更新/删除/两库行数与丢弃数。

该按钮只更新 OEM 的应用列表数据库，不改变 App 的 `managedApps`。

## 设置

- 应用目录列表：服务器根地址（以 `/` 结尾），可增删。
- 5 个 mock 开关（teaManage / userStrategy / devStrategy / wobSite / appSite）。
- 应用目录和 mock 开关修改后自动保存到 `AppState.config`；应用目录不是以 `/` 结尾的服务器根地址时输入框标红，存在无效地址期间不写入配置。
- “从文件更新”：用自写 FilePicker 选择 `tar.zst`，App 内解包校验后分块上传给 teksystemd。
- 环境/激活入口、assistant 入口。

## 配置与状态

- 唯一状态文件：device-protected `files/app-state.json`，严格 JSON，version=1：
  ```json
  {
    "version": 1,
    "config": {
      "catalogs": ["http://192.168.1.2:8080/"],
      "mocks": {
        "teaManage": true,
        "userStrategy": true,
        "devStrategy": true,
        "wobSite": true,
        "appSite": true
      }
    },
    "managedApps": ["com.example.app"]
  }
  ```
- `config` 在 App 采纳 deploy 配置或修改设置前可以是 `null`。
- `ProductRuntime` 是唯一读写者；配置保存和 `managedApps` 更新通过同一个读-改-写流程，互不覆盖。
- 一个进程内的所有 `AppStateStore` 实例共用一把锁。格式升级、备份与无法解码时的处理见 [升级与迁移契约](upgrade.md)：旧版本升级前原文备份到 `files/backup/app-state.json.v<N>`；无法解码的文件移到 `files/backup/app-state.json.corrupt-<ts>`，App 从空状态开始。
- 本地没有配置时，从 `systemd.deployConfig` 取 `DeployInput.appConfig` 采纳一次并持久化；之后不再被覆盖。bootstrap 完成后 deploy 段被清除，`deployConfig` 返回 NOT_FOUND 属正常。
- 下载地址与 MITM 证书编译进包，不是配置项。

## 激活

`EngineerModeActivation` 与 tekadbd 共用 `android/activation` 的 `EngineerModeAutomator`：

- 节点来源：App 的 AccessibilityService（`rootInActiveWindow` / `GLOBAL_ACTION_HOME`）；tekadbd 用 UiAutomation。
- 流程：打开工程模式 Activity → DEBUG&LOG → Adb Shell → 输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`（回读校验、失败重试）→ START → Home。首个命令行的按钮显示 `END` 时先点它结束仍在运行的命令，再输入并点 `START`。
- 失败步骤与错误显示在环境页。

## 文件选择

所有用户选择文件的地方都用 App 自写的 `FilePickerDialog`（应用页导入 APK、设置页选择更新包），不依赖系统 DocumentsUI。目标机是 Android 9，使用运行时 `READ_EXTERNAL_STORAGE` 直接浏览 `/sdcard`，默认从 Download 开始；没有更高版本的存储访问分支。

## 自更新

1. 用户用 FilePicker 选择 `tar.zst`；App 用 zstd + tar 解包，只接受 `tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`，单个文件上限 512 MiB。
2. 校验 version.json（严格）与 versionCode 大于已安装版本。
3. `systemd.updateBegin` → 四个文件 256KiB 分块 `systemd.updateWrite` → `systemd.updateCommit`。
4. 轮询 `systemd.updateStatus`：preparing / switching / restarting / installing_app / complete / failed / rolling_back / rolled_back。
5. daemon 先切换并交给新 release，由新 release 安装新的 APK；App 安装失败时 daemon 把 `previous/` 互换回来。安装成功后 daemon 刷新 tekit 的 MDM 行并从新版本重新拉起 tekrootd。完整状态机见 [升级与迁移契约](upgrade.md)。
6. 上传或提交失败时 App 删除解包目录；daemon 在校验失败时清空 staging 并记 `failed`，下一次 `updateBegin` 丢弃残留会话，可直接重试。

## 错误显示

- RPC 错误使用 `ErrorCode` 与 `message`。
- Server HTTP 错误显示 status、URL 和响应摘要。
- 应用/设置/更新失败在对应控件内显示，不使用全局阻塞对话框。
