# 实现索引

## 入口与职责

[`TekitApplication`](../../app/src/main/kotlin/app/tekit/TekitApplication.kt) 在 App 主进程中按 Android 用户和管理身份装配 Primary 或 Companion。UX 使用所在用户的运行时。[角色与管理权限](app.md#进程与角色)说明各入口的管理条件和独立进程的检查方式。

| 入口 | 代码落点 | 职责与契约 |
| --- | --- | --- |
| BootstrapMain · ADB shell | [Node.js 安装器](../../boot/README.md) → [BootstrapMain.kt](../../bootstrap/src/main/kotlin/app/tekit/adb/BootstrapMain.kt) | [选定工作资料、部署 Primary、等待页面回执](bootstrap-helper.md) |
| DaemonMain · system | [DaemonMain.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonMain.kt) | [实例交接与用户范围](daemon.md) · [会话](bridge.md) · [消息与结果](protocol.md) |
| Primary · Managed Profile | [PrimaryRuntime.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt) | [Product record and derived state](state.md) · [Commands and Companion setup](app.md#产品运行时与业务操作) · [VPN core](vpn-runtime.md) |
| Companion · Main User | [CompanionRuntime.kt](../../app/src/main/kotlin/app/tekit/companion/CompanionRuntime.kt) | [Activation and entry points](app.md) · [Shared preferences](bridge.md#profile-status-sharing) · [VPN forwarding](vpn-runtime.md) |
| UX · App | [MainActivity.kt](../../app/src/main/kotlin/app/tekit/MainActivity.kt) · [设置](../../app/src/main/kotlin/app/tekit/ui) · [Dock](../../app/src/main/kotlin/app/tekit/dock) | [用户操作、页面状态和系统确认](ui.md) |

## 按操作核对结果

- 安装或更新时，按[域内或域外目标与回执](installation.md)定位。域外安装另有 [OEM 目录状态](mdm.md)，包管理器和目录分别报告结果。
- 移除前查[操作范围与异步收尾](removal.md)，区分 Main User 中的应用和整个 Managed Profile。
- 排查网络时，在 [VPN 运行时](vpn-runtime.md) 确认每用户的 Android 策略、跨资料会话、TUN 和连接归属。请求处理见 [Rewriter](rewriter-runtime.md)。
- 核对 Companion 显示的域内偏好时，查[查询与授权](bridge.md#profile-status-sharing)、[产品记录读取](state.md#shared-preference-record)和[刷新与反馈](ui.md#profile-status-sharing-ui)。
- 在开发环境中查[构建与测试](build.md)。生成交付物及上传分别见[发布操作](release.md)。
