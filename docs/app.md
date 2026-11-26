# App

App 是 Jetpack Compose 单 Activity 应用，minSdk 28，targetSdk 37。它是设备配置、catalog、VPN 与本地 APK 的 source of truth。

## 入口

- 没有 launcher 图标；`MainActivity` 只保留 APK `ACTION_VIEW`。
- `AssistantActivity` 注册 `android.intent.action.ASSIST`，由 eng 通过 root cmdsrv 设为系统 assistant。
- 长按 Home 打开 assistant 抽屉：搜索、4 列应用图标、点击启动；第一项“tekit 控制台”打开 `MainActivity`。
- 外部打开 APK 仍由 `MainActivity` 接收并导入本地 catalog。

## 导航

底部三栏：

```text
首页 / 应用 / 代理
```

全屏详情：

```text
设置 / 环境 / mihomo
```

- 首页状态卡点击进入代理或环境。
- 应用右上角 `+` 从文件选择器导入 APK。
- 应用右上角 ⚙ 进入设置。
- `ACTION_VIEW` 的 `application/vnd.android.package-archive` 导入本地 catalog 后跳到应用页。

## 首页

状态卡使用突出背景色：

- **Daemon**：未连接 / 已连接 / 异常（含 UID、失败节点 detail）。
- **VPN**：未配置 / 检查中 / 运行中 / Failed。
- **系统更新**：开 / 关。
- 卡片下方是应用摘要（目录数量、已接入数量）。

Daemon 行进入环境，VPN 行进入代理，系统更新行进入设置。

## 应用

数据源：

- `ProductRepository.catalog(config)`：并行拉取所有 catalog manifest，按 packageName 取最高 versionCode。
- `LocalCatalog`：`files/local-catalog/<md5>.apk`，通过 PackageManager 解析包名、版本、label、icon、签名。
- PackageManager 查询已安装版本。
- `eng.mdmPackages` 查询 MDM 接管集合。

每行显示：

- 名称、包名、已安装版本、catalog 版本、来源；
- 已安装应用名称优先用 PackageManager 的 label；未安装的 catalog 应用使用 catalog 从 APK `resources.arsc` 解析的 `android:label`，解析失败才回退包名；
- 三态按钮：接入 / 更新 / 移除；
- 本地 APK 缺签名时仍显示，但接入/更新禁用并提示。

接入/更新时 App 自己下载 APK，复制到 `/data/local/tmp/tekit/apk/<md5>.apk`，通过绑定的 `MdmSdkService.IMdmInterface.silentInstall(path)` 交给 MDM 安装；完成后发送 `MdmRefeshServiceData` 广播刷新白名单。不使用 `am`、不依赖 `RemoteDownloadService`。

导入本地 APK：

1. 读取 URI；
2. 计算 MD5，复制到 `files/local-catalog/<md5>.apk`；
3. `getPackageArchiveInfo` 解析；
4. 加入本地 catalog；
5. 接入时复制到 `files/apps/<md5>.apk`，生成 MDM 记录。

App 自身 `app.tekit` 不显示。

## 代理

- VPN 状态与启动/停止。
- VPN 权限（`VpnService.prepare`）。
- 启动前置条件：
  - `AppConfig.catalogs` 非空；
  - `AppConfig.mitm.certs` 非空；
  - mihomo profile 可校验。
- 缺失项逐条显示。
- Always-on VPN / Block connections 只读 `Settings.Secure`，未开启时打开系统 VPN 设置。
- mihomo YAML 编辑入口。

VPN 权限是独立条件，不算配置完成。VPN 启动失败不会自动重试。

## 设置

- catalog URL 列表：添加、编辑、删除，http(s) 校验，保存到 `AppConfig`。
- 允许系统应用更新：需要 Daemon 已连接且 VPN Running，5 分钟后自动关闭。

catalog 保存走 `ProductRuntime.updateConfig(AppConfig)`；本地配置存在后不会被 bootstrap 重新覆盖。

## 环境

- Daemon 状态与 UID。
- AccessibilityService 激活步骤：打开工程模式、DEBUG&LOG、Adb Shell、写入 `activate.sh`、START、按 Home、等待 Binder。
- 手动启动脚本 `/data/local/tmp/tekit/activate.sh` 可复制。
- 失败步骤与错误显示在同一卡片。

## mihomo

- `ProfileStore` 保存 `files/mihomo/profile.yaml`。
- 保存前用 `MihomoCore.validate` 校验。
- VPN 运行中保存会重载 mihomo 内核。
- 有未保存修改时返回需要确认。

## 配置

`AppConfig`：

```json
{
  "catalogs": ["https://catalog.example/api/v1/manifest"],
  "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
  "mitm": { "certs": [{ "hostPattern": "*.changyan.com", "pem": "..." }] }
}
```

- 持久化在 `files/device.json`。
- bootstrap 首次采纳 `appConfig`；已有本地配置时不覆盖。
- 默认 download 和 MITM 证书编译进 APK。
- 设置页只修改 catalogs；download/mitm 由部署默认值提供。

## 启动协调

`StartupCoordinator` 每个进程只运行一次：

1. 已有 Daemon 连接则跳过激活；否则 Accessibility 已启用时启动工程模式激活。
2. 读取配置；配置完整且 VPN 权限已授予时尝试启动 VPN。
3. 两项互不等待，各只尝试一次；失败由首页卡片显示。
4. VPN Running 后 `ProductRuntime` 完成 bootstrap。

## VPN 保活

- `TekitVpnService` 前台服务，`START_STICKY`。
- 整个 App 只有一条空白通知：`IMPORTANCE_MIN`，无标题、正文、按钮、声音。
- 停止由 App UI 控制，通知不提供操作。
- 整机 VPN，仅 `app.tekit` disallow，避免 mihomo/MITM 回环。

## 导入失败

- `ACTION_VIEW` 的 `getType`、`openInputStream`、`getPackageArchiveInfo`、签名/图标读取都在边界捕获异常。
- 损坏 APK、无权限 URI、无签名 APK 转为可读错误或“缺签名”状态，不崩溃。
- 导入先写临时文件，校验 MD5 后原子改名。

## 错误显示

- RPC 错误使用 `ErrorCode` 与 `message`。
- Server HTTP 错误显示 status、URL 和 response body 摘要。
- 应用/设置/PROXY 的失败在对应控件内显示，不使用全局阻塞对话框。
