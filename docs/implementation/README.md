# 实现索引

## 从进程入口追踪调用

| 起点 | 负责的契约 | 关联实现 |
| --- | --- | --- |
| Host → BootstrapMain | [设备部署、目标资料和安装结果](bootstrap-helper.md) | [Host 配置](../../boot/README.md) |
| App 启动 | [角色解析与进程初始化](app.md) | [Dock 和设置页](ui.md) · [持久化与派生状态](state.md) |
| DaemonMain | [实例与用户范围](daemon.md) | [连接与释放](bridge.md) · [端点、消息与结果](protocol.md) |

## 按操作核对结果

- 安装或更新时，先查[安装目标与回执](installation.md)，再查 [OEM 目录状态](mdm.md)。包管理器和目录分别报告结果。
- 移除前查[操作范围与异步收尾](removal.md)，区分 Main User 中的应用和整个 Managed Profile。
- 排查网络时，先在 [VPN 运行时](vpn-runtime.md) 确认 TUN 和连接归属，再查 [Rewriter 的请求处理](rewriter-runtime.md)。
- 在开发环境中查[构建与测试](build.md)。生成交付物及上传分别见[发布操作](release.md)。
