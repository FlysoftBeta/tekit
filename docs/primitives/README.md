# OEM / Android primitives

这组文档记录 tekit 依赖的 OEM 接口与 Android 系统机制：每个 primitive 能做什么、调用形态、必须踩的坑。
它**不是** tekit 的架构文档：进程划分、RPC 契约、状态文件、安装/更新与发布决策以
[architecture.md](../architecture.md)、[contracts.md](../contracts.md) 和
[bootstrap.md](../bootstrap.md) 为准；本目录只回答“这个 OEM/Android 能力怎么用”。

## 角色映射

primitive 正文使用 tekit 的角色名，对应关系如下：

| primitive 里的角色 | tekit 实现 |
| --- | --- |
| 守护进程 / system uid 进程 | `tekit-daemon`：uid 1000，`app_process --nice-name=tekit-daemon`，入口 `app.tekit.daemon.DaemonMain boot <userId>` / `daemon <userId>`，两个参数都必须给出 |
| 引导 / shell 侧助手 | `tekit-adb`：uid 2000，`app_process --nice-name=tekit-adb`，入口 `app.tekit.adb.BootstrapMain` |
| managed profile helper | `ProfileSetupMain`：uid 1000，bootstrap 时从已安装主 APK 以 `app_process` 运行一次 |
| App | `app.tekit`：App 自己的 uid，managed Primary 的 Compose UI、按用户保存的 `app-state.json`、bridge provider、Status 页的手动启动命令、主 Companion 的自动激活；Managed Primary 运行 core `TekitVpnService`/mihomo/rewriter，主 Companion 运行 forwarder |
| boot host | `boot/installer`、`boot/rewriter`、`tools/release/package.js`，只在构建机运行，不在设备上 |

App 进程的运行时角色（`PRIMARY` / `COMPANION` / `UNSUPPORTED`）由进程用户和公开 profile 列表派生，
不持久化：主用户进程是 `COMPANION`（无 UI），非主用户进程在 profile 列表不是恰好一项时是
`PRIMARY`（唯一 UI），只看到自身一个 profile 时是 `UNSUPPORTED`。首次 bootstrap 通过工程模式直连
命令启动 target=managed 的 daemon；`Status` 页的手动激活入口属于 Primary UI：它复制直启命令并打开
工程模式，由用户执行。

主用户 Companion 会自动激活 daemon：target 取 `Settings.Global.tekit_managed_profile_user`（只接受
1..99999；缺失、非法或读取失败不自动，也不回退 user 0），`sourceDir` 是 Companion 自己的已安装
APK。触发点是 App 启动后解锁、无障碍服务连接、`ACTION_USER_PRESENT` 和 daemon 死亡监听；要求
Companion 角色、`AppConfig.autoActivation` 开启、无障碍服务已连接、屏幕解锁、无 daemon、本
boot/package period 未尝试且本 boot 未被抑制。成功信号是 daemon 的 companion session attach，该
session 只在 primary session 建立后出现。`system.stop` 把当前 `Settings.Global.BOOT_COUNT` 写入
`Settings.Global.tekit_auto_activation_suppressed_boot`，本 boot 不再自动；下一 boot 恢复，手动直启
仍可用。没有 Companion 或无障碍服务时，仍走 Primary 的手动工程模式命令。Companion session 的
generic RPC 白名单是 `system.hello` 和 `system.status`；typed companion TUN 三个方法是该白名单的
显式 fd/token 例外，typed `resolveCompanionOwner` 是只允许 primary 且需要 companion session 的 owner
查询例外。它不推 policy、不读 permissions。Companion 是主用户里的 daemon-like role，不是独立
产品 App，也不拥有 VPN profile、规则、rewriter 或开关；这些归 Managed Primary。Companion 的
process-level `VpnProcessMode.forwarder` 为 true：它按主用户 always-on selection 建立主用户 TUN，
经 `CompanionTunChannel` 把 fd 与 token 交给 daemon；`offerCompanionTun` 的 token 在 fd 前，
take 的成功 frame result 是 `CompanionTunTake(token)`，daemon 对同 token 保留已持有的
fd/token、对不同的 token 替换；Managed Primary 的 core 用同一 mihomo core 增加第二个 TUN inbound，
并在 token 变化时替换第二个 TUN。`companion-tun` 的 owner 查询从 Managed core 的 public
`ConnectionOwners` 四参经 App 安装的 `CompanionOwnerBridge` 和 daemon 的 typed
`resolveCompanionOwner`，到 Companion App `BridgeProvider` 的 `resolveOwner`；provider 在 uid 1000
下用主用户 Context 的 `ConnectionOwners` 三参解析并返回 package，未安装 bridge 或 null 不回退
Managed 解析。每次查询是同步 provider open/call，不是表快照。双端状态合并/UI 未实现；真机
token 替换、daemon 重连、fd 生命周期与真机跨用户 provider/owner 路径未验证。
managed target 下主用户的 `system.policy`/`system.permissions`/`system.repair` 由 daemon 的
`mainEnsureEngine` 服务，由 managed Primary 通过 primary session 调用；managed target 下 primary
session 也可以调用 `vpn.restore`，它作用于主用户。`MainScopedMethods` 只包含 `teardown` 和
`update.install`；display 四个方法由 primary session 调用：target=main 选 target display，其他
target 选主用户 display（userId 0）；managed target 不触碰 target display 的基线。

daemon 的 Ensure engine 按该实例的目标用户选择（main 用 target-user engine，其他 target 用
`mainEnsureEngine`），与 App 的运行时角色无关；main-target-only 方法（teardown、`update.install`）
由 daemon target 决定；display 四个方法按 target 选择 display，不由 target 拒绝。`vpn.restore` 不在
其中，managed target 下由 primary session 调用并作用于主用户；display 的 baseline 规则见
[contracts](../contracts.md#main-user-target-scope)。Teardown/UpdateInstall 的 managed-target 主用户
scope、无 Companion 的主用户 VPN、双端 VPN 状态/UI、profile 自管理、旧 main 导入未实现；真机主用户
display 的密度修改未验证（managed App binder 的 OEM 权限、SELinux、回滚、双 display close），
JVM 测试不覆盖。
角色的解析与门控规则见 [architecture](../architecture.md#app-runtime-role)，自动激活条件见
[architecture](../architecture.md#startup-and-daemon-activation)，Companion session 授权见
[contracts](../contracts.md#session-authorization)，daemon 主用户作用域见
[contracts](../contracts.md#main-user-target-scope)。

正文里的“工程模式页面”/“工程模式进程”是 SPRD 的 `com.sprd.engineermode`（uid 1000 的 vendor 进程，
`sprd_engineermode_app` 域），不属于 tekit。

provider 的 calling package / attribution 随调用者变化：

- `tekit-daemon`（uid 1000）用框架包 `android`，settings provider 与 OEM provider 都接受它；
- `tekit-adb`（uid 2000）必须用 `com.android.shell`；`android` 属于 uid 1000，settings provider 会拒绝；
- App 用 `app.tekit`，只能访问自己 uid 有权访问的 provider。

设备上跨 uid 的脚本与完成标记都在 `/sdcard/tekit`：`tekit-adb` 写 `row.sh`、`profile.sh` 和
`system-packages.txt`；工程模式页面以 uid 1000 执行脚本，脚本写各自的状态、日志与结果文件，profile
helper 写 `profile.result`；App 持有 `logbuffer`。Status 页的手动启动 daemon、bootstrap 的 managed
daemon 启动和 Companion 自动激活都使用直启命令，不写共享脚本。`/data/local/tmp` 只放 bootstrap 推送的
APK 和 appConfig，不能当跨 uid 的交换目录。

## primitives

| 文件 | 能力 |
| --- | --- |
| [01-provider.md](01-provider.md) | 通过 `getContentProviderExternal` 打开并调用外部 ContentProvider（9/10/12+ 的各签名、settings、`openAssetFile`、错误映射） |
| [02-mdmservice.md](02-mdmservice.md) | 主用户的 `com.iflytek.mdmservice`：`APP_INFO` 列与 CRUD、`HELPER_POLICY` 行、应用列表写入规则 |
| [03-install.md](03-install.md) | 包安装：元数据、白名单、PackageInstaller session（bootstrap 的主用户/managed 安装、目标用户自更新与 managed profile 自安装）、回执与校验、卸载、uid/session 归属 |
| [04-api-server.md](04-api-server.md) | OEM MDM API：auth 头与表单签名、登录态、应用列表接口、有界解码 |
| [05-state.md](05-state.md) | 设备状态：settings、AppOps、组件开关、列表格式、异步生效、自动激活 marker/suppression 键 |
| [06-engineer-mode.md](06-engineer-mode.md) | SPRD 工程模式：页面是 argv runner、遮罩、`EngineerModeAutomator`、UiAutomation、完成信号、Companion 自动激活 |
| [07-hidden-api.md](07-hidden-api.md) | hidden API 桩与反射；用户/managed profile；显示密度 |
| [08-rules.md](08-rules.md) | Rewriter 路由：本地策略覆盖、固定响应、隐藏应用改写 |
| [09-system-context.md](09-system-context.md) | 无 ProcessRecord 的 system Context：创建、`am start`、能力与限制 |
| [10-bridge.md](10-bridge.md) | Binder 桥：App 导出 provider，`tekit-daemon` 反向 attach、profile owner 与连接 owner 查询，主用户 Companion bridge 与 generic session，typed companion TUN fd/token 通道与 primary-only owner 查询，VPN core/forwarder 的 fd 使用，AIDL 形状与 fd 规则 |
| [11-rewriter.md](11-rewriter.md) | Rewriter 与证书：CONNECT/透明、SNI 选证书、ALPN、上游、OkHttp fork、连接来源；4 参 owner resolver、inbound 名、owner 路由与 bridge 查询 |
| [12-acl.md](12-acl.md) | `sprd_engineermode_app` 的 SELinux 边界、bootstrap/手动/Companion 自动激活链路、CLI、跨域通信、VPN role 与 main-scoped 权限边界 |

## 附带资产

- `acl/policy-c6`、`acl/policy-c8`：两份 vendor 层参考策略，配合 [12-acl.md](12-acl.md#128-核对) 的
  `sesearch`/`seinfo` 命令使用。它们是二进制策略文件，原样拷贝。
- `rules/*.json`：rewriter 的本地策略覆盖与固定响应参考体。五个策略体（`teamanage`、`user`、`dev`、
  `wob`、`appsite`）与仓库 `mock/` 下的同名文件逐字节一致；`mdm-ok.json`、`dcp-ok.json`、
  `csmp-ok.json` 是固定成功响应，设备侧在 `Rules.kt`、主机侧在 `routes.js` 中是常量，`mock/`
  没有对应文件。
- rewriter 证书**不在文档目录里**：`iflytek.pem` 是带私钥的运营/构建秘密，位于
  `develop/release/cert/iflytek.pem`，构建时嵌入 APK，并以 `cert/iflytek.pem` 随发布包分发。

## 组织约定

1. 只写 primitive：接口/文件格式、列与键映射、调用形态、边界处理；tekit 的业务状态机与 UI 不写进这里。
2. 推不出来的事实要写全：provider 的 URI/键/列、请求签名、响应字段、安装会话流程。
3. 代码片段最小、自包含，直接对应当前 tekit 实现；路径和进程名使用 tekit 的名字。
4. 有坑就给能直接抄的完整小实现，例如 `/proc/net` 解析、隐藏列表改写、UiAutomation 连接。
5. 文案描述现状；相对链接必须可解析，代码围栏成对；`rules/*.json` 的策略体与 `mock/` 源文件
   逐字节一致，固定响应与代码里的常量一致。
