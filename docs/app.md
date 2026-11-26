# App

App 是 Jetpack Compose 单 Activity 应用，minSdk 28，targetSdk 37。App 是应用配置、VPN 与网络模块的 source of truth。

## 入口

- 没有 launcher 图标；`MainActivity` 只保留 APK `ACTION_VIEW`。
- `AssistantActivity` 注册 `android.intent.action.ASSIST`，由 teksystemd 设置为系统 assistant。
- 长按 Home 打开 assistant 抽屉：搜索、4 列应用图标、点击启动；第一项“tekit 控制台”打开 `MainActivity`。
- App 声明 `directBootAware`；`BootReceiver` 接收 `BOOT_COMPLETED` 后启动 `StartupCoordinator`，自动尝试激活 daemon 并启用 VPN。

## 权限页

进入主界面前强制显示 `PermissionGate`，四项全部满足才能继续：

1. 无障碍服务 `app.tekit/app.tekit.EngineerModeActivationService` 已启用；
2. AppOps `ACTIVATE_VPN` 为 allow；
3. Always-on VPN 包是 `app.tekit`；
4. Always-on VPN lockdown 已开启。

进入权限页时调用 `systemd.repairPermissions` 让 daemon 先尝试静默修复；仍不满足的项显示状态和标准系统设置按钮（无障碍设置、VPN 设置/`VpnService.prepare`）。daemon 未连接时使用 App 本地检查结果做展示回退。`ON_RESUME` 重新检查。

teksystemd 每 60 秒以及 App 被 force-stop 后重新写入这四项；无障碍恢复后系统会重新拉起 App 的无障碍进程。

## 导航

底部两栏：

```text
首页 / 应用
```

全屏详情：

```text
设置 / 环境 / 助手
```

- 首页状态卡：Daemon（连接/UID/rootd）、应用摘要；点击进入环境。
- 应用页：右上角 `+` 导入 APK，⚙ 进入设置；页面内有“更新应用列表”按钮与刷新状态行。
- 主界面不提供 VPN、always-on、lockdown、系统更新等内部状态的编辑入口。

## 应用

数据源并集：

- `ProductRepository.catalog(config)`：并行拉取所有 catalog manifest（可为空）。
- `LocalCatalog`：用户导入的本地 APK。
- `systemd.mdmApps`：mdmservice `APP_INFO` 的行，保证断网/无 catalog 时已托管应用仍可见。
- PackageManager 查询的已安装应用。

每行显示名称、包名、已安装版本、catalog 版本、来源；按钮三态“接入 / 更新 / 移除”。

接入/更新：

1. `systemd.mdmUpsert` 写两个 MDM 数据库；
2. App 下载或复制 APK，校验 size/md5，写入 `files/apps/<md5>.apk`，再复制到 `/data/local/tmp/tekit/apk/<md5>.apk`（0644）；
3. 绑定 `MdmSdkService` 调用 `IMdmInterface.silentInstall(path)`；
4. 广播 `MdmRefeshServiceData` 刷新白名单。

移除调用 `systemd.mdmRemove` 并广播刷新。

## 更新应用列表

应用页按钮（不是开关）：

1. App 读取设备网络模块记录的最近一条 V7 form body；没有记录时显示“先让 OEM 应用发起一次列表请求”。
2. 用该 body 直接 POST 源站，超时 20s；非 2xx、网络错误、响应里没有 `list`/`dataList` 都显示可读错误。
3. 响应条目归一化成 `AppListPayload`，写入 device-protected storage。
4. 调用 `systemd.appListSync`，展示同步计数（同步/新增/删除/两库行数）。

## 设置

只保留内部需要的项：

- 5 个 mock 开关（teaManage / userStrategy / devStrategy / wobSite / appSite），写入 `AppConfig.mocks`，设备网络模块按开关决定 mock 还是 passthrough。
- “从文件更新”：选择 `tar.zst` 更新包，App 在本地解包校验后分块上传给 teksystemd。
- 环境/激活入口、assistant 入口。

## 自更新

1. 用户选择 `tar.zst`；App 用 zstd + tar 解包，只接受 `tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`。
2. 校验 `version.json`（严格 JSON）与 versionCode 大于已安装版本。
3. `systemd.updateBegin` → 四个文件按 256KiB 分块 `systemd.updateWrite` → `systemd.updateCommit`。
4. 轮询 `systemd.updateStatus` 显示阶段：preparing / switching / restarting / installing_app / complete / failed / rolled_back。
5. daemon 先切换并重启，再安装新的 APK；失败自动回滚到 `previous/` 并重启旧版本。

## 环境

- Daemon 状态、UID、rootd 帮助进程。
- 无障碍激活步骤：打开工程模式、DEBUG&LOG、Adb Shell、写入并启动 `sh /data/local/tmp/tekit/current/teksystemd`、按 Home、等待 Binder。
- 失败步骤与错误显示在同一卡片。

## 代理与 VPN

- `TekitVpnService` 是整机 VPN：除 `app.tekit` 自身外所有应用进入 TUN；前台一条空白通知。
- 启动条件：MITM 证书存在、mihomo profile 可校验、VPN 权限已授予；catalogs 可以为空。
- mihomo 在 App 进程内运行；MITM 规则覆盖 MDM host、Tekit 私有 status、APK 下载路由。
- Always-on/lockdown 由 daemon 守卫写入，App 只读展示。

## 配置与存储

- `AppConfig`：`catalogs`、`download`、`mitm`、`mocks`。
- 持久化在 **device-protected storage** 的 `files/device.json`（VPN/网络模块在解锁前也要可读）；旧版本在 credential-encrypted storage 的配置在首次启动时迁移。
- bootstrap 首次采纳 `bootstrap.json` 里的 `appConfig`；已有本地配置时不会被覆盖。
- 默认 download 与 MITM 证书编译进 APK。

## 启动协调

`StartupCoordinator` 每个进程只运行一次（`MainActivity` 与 `BootReceiver` 都会触发）：

1. 已连接 daemon 则跳过；否则无障碍可用时自动激活。
2. 读取配置；VPN 权限已授予且环境满足时启动 VPN。
3. 两项互不等待，各只尝试一次；失败由首页状态卡与权限页反映。
4. daemon 连接后采纳 bootstrap 配置；bootstrap 处于 `app_installed` 时调用 `systemd.bootstrapComplete`。

## 错误显示

- RPC 错误使用 `ErrorCode` 与 `message`。
- Server HTTP 错误显示 status、URL 和响应摘要。
- 应用/设置/更新失败在对应控件内显示，不使用全局阻塞对话框。
