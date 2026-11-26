# 系统架构

tekit 是一个 Android 设备管理与玩机工具箱，由 Android App、两个 Kotlin daemon、静态 C 提权链、整机 VPN/MITM 以及 host 侧部署工具组成。构建产物只有一个 Android APK 和一个 boot 侧 Node.js 发布包；catalog 是独立的应用源，不参与 tekit 版本定义。

## 组件

| 组件 | 运行位置 | 职责 |
| --- | --- | --- |
| App | Android，uid 10000+ | Compose UI、设备配置、catalog 聚合、VPN 生命周期、本地 APK 导入、APK 安装入口 |
| `eng`（UI 中称 Daemon） | Android `app_process`，uid 1000/2000/0 | 决策与生命周期中心；MDM 数据库写入；bootstrap；向 App 提供固定 RPC |
| `adb` | Android `app_process`，shell uid | 通过 adb 启动的辅助 daemon；eng 的备用链路 |
| `cmdsrv` | Android 静态 C，root | 由 eng 经工程模式 `cmd_skt` 拉起；控制端鉴权；fork `cmdsrvpriv` |
| `cmdsrvpriv` | Android 静态 C，目标包 UID | 单包作用域；读写该包的 MDM SQLite |
| VPN/MITM | App 进程 | VpnService + mihomo + MITM；接管整机流量、过滤 MDM 云端接口、提供 APK 下载 |
| catalog | host/后台 Node.js | 独立的第三方应用源；manifest 与 APK URL |
| boot installer | host Node.js | 部署 tekit 版本：APK、daemon、bootstrap、uiautomator、状态 |
| boot network | 外部服务 | bootstrap 期间的 MDM 云端接口 mock/reject；不属于 tekit 发布包 |

```text
App ──Binder── eng ──cmd_skt── cmdsrv ──fork/exec── cmdsrvpriv(store)
  │                         │                         └─ cmdsrvpriv(service)
  ├─ VpnService ── mihomo ── MITM
  └─ catalog HTTP ── manifest / APK
```

## 版本与发布物

一个 tekit 版本由以下内容共同定义：

```text
apk/tekit.apk
boot/catalog/       (独立应用源服务，见 catalog.md；不打包 tekit APK)
boot/network/
boot/installer/
data/config.examples/
```

catalog 只是建议的服务器，不属于 tekit 版本。tekit APK 也不由 catalog 提供；installer 只使用发布包里的 `apk/tekit.apk`。发布包结构见 [引导安装](bootstrap.md)。

## 部署目录

所有设备端部署文件统一在：

```text
/data/local/tmp/tekit/
  tekit.apk          bootstrap 期间 app_process 加载，COMPLETE 后删除
  cmdsrv             静态 C daemon，长期保留
  bootstrap.json     installer 写入的部署配置，长期保留
  bootstrap.sh       bootstrap 启动脚本，COMPLETE 后删除
  activate.sh        App 激活脚本，长期保留
  state.json         唯一部署状态
  ui.jar             installer 的 uiautomator helper，COMPLETE 后删除
  ui.xml             uiautomator 临时文件，COMPLETE 后删除
```

不再使用 `/data/local/tmp/tekit-*` 散落文件。cleanup 只在 `COMPLETE` 后执行；失败时保留现场供 installer 重跑。

## 状态所有权

### 部署状态

`state.json` 是 installer 与 eng 之间唯一的部署状态：

```json
{
  "phase": "starting | mdm_written | app_installed | complete | failed",
  "detail": null,
  "updatedAt": 0,
  "installer": { "rebootedAt": null },
  "whitelistedThisBoot": false
}
```

- eng 写 `phase/detail/updatedAt`。
- installer 在重启后、eng 尚未启动时写 `installer.rebootedAt`。
- eng 在 App 已安装且 `installer.rebootedAt` 存在后写 `whitelistedThisBoot=true`。
- 判断是否需要重启看 `whitelistedThisBoot`，不再看独立标记文件。
- 写入采用临时文件 + rename；读取失败时下一次轮询重试。

### App 配置

`AppConfig` 由 App 持有，source of truth 在 App：

```json
{
  "catalogs": ["https://catalog.example/api/v1/manifest"],
  "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
  "mitm": { "certs": [{ "hostPattern": "*.changyan.com", "pem": "..." }] }
}
```

- `catalogs` 缺失时 App 无法启动 VPN。
- `download` 缺失时使用编译默认值。
- `mitm` 缺失时使用编译进 App 的默认证书。
- bootstrap 期间 installer 把默认 `appConfig` 写入 `bootstrap.json`；App 首次连接 eng 时采纳并持久化到 `files/device.json`。
- App 已经有本地配置时，不会被 eng 重连覆盖；设置页修改 catalog 后以 App 为准。
- `BootstrapConfig` 中的 legacy `config` 字段只用于迁移旧 App，新版本不再使用。

### 运行时状态

- `EngConnection`：App 与 eng 的 Binder 连接、拓扑快照。
- `VpnController`：VPN 状态唯一所有者：`Stopped/Starting/Running/Failed`。
- `MdmUpdateWindow`：系统更新窗口的 App 侧镜像；eng 侧 `SystemUpdateWindow` 是权威计时器。
- `ProductRuntime`：App 配置采纳、bootstrap 完成、VPN 联动。

## daemon

### eng

eng 有两种启动语境：

1. **bootstrap**：installer 通过工程模式 shell 执行 `app_process /data/local/tmp/tekit/tekit.apk`。eng 读取 `bootstrap.json`，启动本地 APK HTTP 服务，写 MDM，等待 App 安装，最后由 App 触发 `bootstrapComplete`。
2. **普通 daemon**：App 激活脚本 `activate.sh` 启动。eng 不持有 App 配置；App 通过固定 RPC 使用 MDM 能力。

eng 启动时：

- 以 abstract socket `tekit-eng` 做单实例锁。
- 启动 adb daemon、App Binder 推送、cmd_srv 管理器。
- 连接 `cmd_skt` 前自己 `setprop persist.sys.cmdservice.enable enable` 一次，并在一秒 deadline 内等待 socket。
- 若存在 bootstrap 配置且未完成，执行 bootstrap；否则作为普通 daemon。

### cmdsrv / cmdsrvpriv

- cmdsrv 是静态 C 可执行文件，不依赖 ART、APK 或动态链接器。
- eng 通过 abstract 命令 socket `cmd_skt` 让工程模式以 root 执行 cmdsrv。
- cmdsrv 创建 abstract `tekit-cmdsrv` 控制 socket，只接受 uid 0/1000/2000 且 token 匹配的控制端。
- 每个 MDM 包最多一个 cmdsrvpriv；cmdsrvpriv setuid 到目标包 UID，只能访问该包数据库。
- priv 退出事件回传 eng，用于拓扑状态。

### adb

- 独立 Kotlin daemon，shell uid，由 installer 或 eng 启动。
- 通过 `ENG_SCRIPT_PATH` 的 filesystem socket 与 eng 建链，不作为 eng 的子进程。
- 能力仅限固定 RPC，不按启动模式分支。

## App 与 eng

App 与 eng 通过 `app.tekit.bridge` ContentProvider 建立 Binder：

- eng 只能向 root/system/shell UID 暴露 attach 入口，App 由 eng 主动推送 Binder。
- App 侧 `EngConnection` 维护连接和 topology 快照。
- 产品链路的固定 RPC：
  - `eng.bootstrapConfig/status/complete`
  - `eng.mdmUpsert/remove/packages`
  - `eng.setSystemUpdateWindow/getSystemUpdateWindow`
  - `eng.deviceInfo`
  - `eng.reboot`（内部使用）
- 历史能力 RPC（ping、拓扑、priv 文件、always-on VPN 等）仍存在于 daemon，但 App 不再使用；后续应收敛。

## App UI

单 Activity，三栏底部导航：

- **首页**：状态卡（Daemon、VPN、系统更新）+ 应用摘要。
- **应用**：聚合 catalog + 本地 APK；显示包名、已安装版本、catalog 版本、来源；按钮三态“接入 / 更新 / 移除”；右上角 `+` 导入 APK，⚙ 进入设置。接入后 App 自己下载 APK，通过 mdmservice 的 `IMdmInterface.silentInstall` 安装，并广播刷新白名单。
- **assistant 抽屉**：无 launcher 图标；system assistant 由 eng 通过 root cmdsrv 设置；长按 Home 打开抽屉，搜索/启动应用，并可进入 tekit 控制台。
- **代理**：VPN 权限、启动/停止、Always-on/Block connections、mihomo 编辑。
- **设置**：catalog URL 列表、允许系统更新。
- **环境**：Daemon 激活、手动启动指南。
- **mihomo**：YAML 编辑。
- APK `ACTION_VIEW` 导入本地 catalog 并跳到应用页。

App 启动时 `StartupCoordinator` 并行尝试 Daemon 激活和 VPN 启动，各只尝试一次；失败不阻塞，由首页状态卡反映。Daemon 激活点击 START 后自动按 Home 关闭工程模式 Activity。

VPN 启动条件：

- 已配置至少一个 catalog；
- 有 MITM 证书；
- mihomo profile 可校验；
- VPN 权限已授权是独立条件。

## VPN / MITM

- `TekitVpnService` 是整机 VPN：除 `app.tekit` 自身外所有应用进入 TUN；App 自身 disallow，避免 mihomo/MITM 回环。
- mihomo 在 App 进程内运行，接管 TUN fd；规则前置 MITM 域名，再执行用户 profile 规则，最后 `MATCH,DIRECT`。
- MITM 终结 TLS，按 host/path 路由表处理 MDM 接口；APK 下载由本地 `files/apps/<md5>.apk` 提供。
- Always-on VPN 和 Block connections 由用户在系统 VPN 设置中手动开启；App 只读 `Settings.Secure` 检查并引导。
- Android 会把 VPN 应用自身的 UID 排除出 lockdown 封锁；路由上仍通过 disallow 自身避免回环。
- VPN 是整机级：VPN 不在时 lockdown 会封锁其他应用网络；App 自身 UID 例外。
- 前台只有一条空白通知，用于保活；无标题、正文、按钮。

MITM endpoint、系统更新窗口与 APK 路由细节见 [MDM 接入与代理](mdm.md)。

## catalog 与 App 应用源

- catalog 是独立 Node.js 服务，提供 `GET /api/v1/manifest` 与 APK。
- manifest 中的应用字段包含 packageName、name、versionCode/versionName、size、md5、signature、iconUrl、apkUrl、source。
- App 可配置多个 catalog；按 packageName 聚合，取最高 versionCode，并显示来源。
- 本地 APK 导入后进入 App 私有本地 catalog；接入 MDM 时复制到 `files/apps/<md5>.apk`，MDM 下载 URL 使用 AppConfig 的 download 前缀。
- catalog 不参与 tekit 安装，也不拥有 tekit APK。

## 构建

```bash
node build.js android   # APK
node build.js boot      # catalog/network/installer Vite bundle + uiautomator jar
node build.js package   # develop/release/out/tekit.tar.zst
node build.js all
```

- APK 签名来自 `develop/release/keystore`。
- installer uiautomator helper 由 JDK + Android SDK 编译，并打进 installer bundle。
- 发布包不含证书私钥、keystore、源码。

## 错误模型

所有进程共用 `protocol` 的 `ErrorCode`。错误码表达“是否可能已执行”：

- `BAD_REQUEST`：参数/状态错误，未执行。
- `PERMISSION_DENIED`：权限不足，未执行。
- `UNAVAILABLE/DISCONNECTED/TIMEOUT`：链路不可用，结果未知。
- `IO_ERROR`：可能已执行，例如两库写入中途失败。
- `INTERNAL`：内部错误。

跨两个 MDM 数据库的写入不是原子的；第二个库失败时返回 `IO_ERROR` 并标明已完成部分。重试必须幂等。

## 文档索引

- [App](app.md)：三栏 UI、assistant 抽屉、catalog 聚合、本地 APK、设置与 VPN 门槛。
- [引导安装](bootstrap.md)：installer、bootstrap、state.json、白名单重启、uiautomator 文本校验。
- [MDM 接入与代理](mdm.md)：MDM 数据库、应用商店隐藏、自动下载、系统更新窗口、MITM、VPN。
- [catalog](catalog.md)：manifest、APK 源、数据与 API。
- [隐藏入口、自动安装与部署增强](assistant.md)：assistant、HIDE_APP_DB、REMOTE_APP_INFO、文本可靠性。

## 约束

- Android 9（SDK 28）是 minSdk 和目标兼容基线；隐藏 API 需要按 API 级别分支。
- 不使用 ROOT/ADB 工作模式抽象；能力由启动方式和真实系统权限决定。
- 不使用私有 `IVpnManager` 做 Always-on/lockdown 检查或设置。
- catalog 不拥有 tekit APK，installer 不依赖 catalog 才能安装 tekit。
- 部署文件只在 `/data/local/tmp/tekit/` 下；状态只在 `state.json`。
