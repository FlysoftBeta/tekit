# 实现索引

## 从进程入口追踪调用

| 起点 | 负责的契约 | 关联实现 |
| --- | --- | --- |
| Host → BootstrapMain | [设备部署、目标资料和安装结果](bootstrap-helper.md) | [Host 配置](../../boot/README.md) |
| App 启动 | [角色解析、进程初始化与管理权限](app.md) | [界面入口、应用页和网络页](ui.md) · [持久化与派生状态](state.md) |
| DaemonMain | [实例与用户范围](daemon.md) | [连接与释放](bridge.md) · [端点、消息与结果](protocol.md) |

## 按操作核对结果

- 安装或更新时，按[域内或域外目标与回执](installation.md)定位。域外安装另有 [OEM 目录状态](mdm.md)，包管理器和目录分别报告结果。
- 移除前查[操作范围与异步收尾](removal.md)，区分 Main User 中的应用和整个 Managed Profile。
- 排查网络时，在 [VPN 运行时](vpn-runtime.md) 确认每用户的 Android 策略、跨资料会话、TUN 和连接归属。请求处理见 [Rewriter](rewriter-runtime.md)。
- 核对 Companion 显示的域内偏好时，查[查询与授权](bridge.md#profile-status-sharing)、[产品记录读取](state.md#shared-preference-record)和[刷新与反馈](ui.md#profile-status-sharing-ui)。
- 在开发环境中查[构建与测试](build.md)。生成交付物及上传分别见[发布操作](release.md)。
