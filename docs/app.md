# App

App 是 Jetpack Compose 单 Activity 应用，minSdk 28，targetSdk 37。App 是运行期状态的 source of truth：配置、订阅集合、V7 请求记录、mihomo profile 都在 App 的 device-protected storage。

## 入口与启动

- 没有 launcher 图标；`MainActivity` 只保留 APK `ACTION_VIEW`。
- `AssistantActivity` 注册 `android.intent.action.ASSIST`。
- App 声明 `directBootAware`；`BootReceiver` 收到 `BOOT_COMPLETED` 后**等用户解锁**（`UserManager.isUserUnlocked`，未解锁则等 `ACTION_USER_UNLOCKED`）再执行 `StartupCoordinator`：自动激活 daemon、按权限状态启动 VPN。
- `TekitVpnService` 也是 directBootAware，但任何激活/VPN/权限流程都不在解锁前执行。

## 权限页

进入主界面前强制显示 `PermissionGate`，四项全部满足才能继续：

1. 无障碍服务 `app.tekit/app.tekit.EngineerModeActivationService` 已启用；
2. AppOps `ACTIVATE_VPN` 为 allow；
3. Always-on VPN 包是 `app.tekit`；
4. Always-on VPN lockdown 已开启。

进入权限页时调用 `systemd.repairPermissions` 让 daemon 尝试修复；仍不满足的项显示状态与标准系统设置按钮（无障碍设置、VPN 设置/`VpnService.prepare`）。daemon 未连接时用 App 本地检查做展示回退。`ON_RESUME` 重新检查。

所有权限写入都由 teksystemd 完成（system UID + hidden API），App 不直接写 Settings。

## 导航

底部两栏：首页 / 应用。全屏详情：设置 / 环境 / 助手。

- 首页：Daemon 状态（连接/UID/rootd）、应用摘要。
- 应用页：右上角 `+` 导入本地 APK，⚙ 进入设置；页内有“更新应用列表”按钮与刷新状态行。
- 主界面不提供 VPN、always-on、系统更新等内部状态的编辑入口。

## 应用列表

数据源（**不读 MDM 数据库**）：

- App 自己维护的订阅集合（device-protected `files/subscriptions.json`，version=1）。
- PackageManager 已安装集合（用于判断包是否存在、已安装版本、名称/图标）。
- catalogs（可为空，按 packageName 取最高 versionCode 作为可用版本）。
- 本地导入的 APK。

每行显示名称、包名、已安装版本、可用版本、来源；按钮：

| 状态 | 按钮 |
| --- | --- |
| 未订阅且可用 | 接入 |
| 已订阅、已安装、installed < available | 更新 |
| 已订阅且已安装 | 卸载 |
| 已订阅但未安装 | 接入（恢复） |
| 仅已安装、没有可用来源 | 无操作（只展示） |

接入/更新：

1. `systemd.mdmUpsert` 写两个 MDM 数据库；
2. App 下载或复制 APK，校验 size/md5，写入 `files/apps/<md5>.apk`；
3. 复制到 `/sdcard/Android/data/app.tekit/files/tekit/<md5>.apk`，调 `systemd.mdmInstall`；
4. teksystemd 复制到 `/sdcard/Download/tekit.apk`，向 `MdmSilentInstallReceiver` 发广播；
5. `PackageManager` 确认版本后删除两个 APK；
6. 广播 `MdmRefeshServiceData`；
7. 订阅集合加入该包。

卸载：

1. `systemd.mdmRemove` 从两个库删除记录；
2. `systemd.uninstall` 由 teksystemd 通过 PackageManager 删除包；
3. 广播 `MdmRefeshServiceData`；
4. 订阅集合移除该包。

## 更新应用列表

按钮（不是开关）：

1. App 读取 appnetwork 记录的最近一条 V7 form body；没有记录时提示先让 OEM 应用发起一次列表请求。
2. 探测 bootnetwork（证书固定 TLS `GET https://api.changyan.com:44752/<uuid>/status`）：
   - 有合法响应且 `role=boot`：通过 `wss://.../passthrough` 把请求原样转发，取回真实源站响应；
   - 无有效数据：视为 bootnetwork 不存在，直接请求源站。
3. 解析 `list`/`dataList`，归一化成 `AppListPayload`，空/重复包名丢弃并计数。
4. gzip 后分块上传（`systemd.appListBegin/Chunk/Commit`），显示同步/新增/更新/删除/两库行数与丢弃数。

## 设置

- 5 个 mock 开关（teaManage / userStrategy / devStrategy / wobSite / appSite），写入 `AppConfig.mocks`。
- “从文件更新”：选择 `tar.zst`，App 内解包校验后分块上传给 teksystemd。
- 环境/激活入口、assistant 入口。

## 配置

- `AppConfig`：`catalogs`、`mocks`。
- 持久化在 device-protected storage 的 `files/device.json`，是唯一 source of truth。
- 本地没有配置时，从 `systemd.deployConfig` 取 `DeployInput.appConfig` 采纳一次并持久化；之后不再被覆盖。bootstrap 完成后 deploy 段被清除，`deployConfig` 返回 NOT_FOUND 属正常。
- 下载地址与 MITM 证书编译进包，不是配置项。

## 激活

`EngineerModeActivation` 与 tekadbd 共用 `android/activation` 的 `EngineerModeAutomator`：

- 节点来源：App 的 AccessibilityService（`rootInActiveWindow` / `GLOBAL_ACTION_HOME`）；tekadbd 用 UiAutomation。
- 流程：打开工程模式 Activity → DEBUG&LOG → Adb Shell → 输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`（回读校验、失败重试）→ START → Home。
- 失败步骤与错误显示在环境页。

## 自更新

1. 用户选择 `tar.zst`；App 用 zstd + tar 解包，只接受 `tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`。
2. 校验 version.json（严格）与 versionCode 大于已安装版本。
3. `systemd.updateBegin` → 四个文件 256KiB 分块 `systemd.updateWrite` → `systemd.updateCommit`。
4. 轮询 `systemd.updateStatus`：preparing / switching / restarting / installing_app / complete / failed / rolled_back。
5. daemon 先切换并重启，再安装新的 APK；App 安装失败由 daemon 回滚到 `previous/`。

## 错误显示

- RPC 错误使用 `ErrorCode` 与 `message`。
- Server HTTP 错误显示 status、URL 和响应摘要。
- 应用/设置/更新失败在对应控件内显示，不使用全局阻塞对话框。
