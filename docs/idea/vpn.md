# VPN

Primary 提供统一的 VPN UX，持有开关、配置、规则、重写器和核心。Companion 在 Main User 建立转发入口，让同一个核心处理两侧流量。

```mermaid
flowchart LR
  primary["Primary 的 VPN 开关"] --> policy["Daemon 应用 Main User 策略"]
  policy --> forwarder["Companion 转发入口"]
  forwarder --> lease["Daemon 持有 Main User TUN 与标识"]
  lease --> core["Primary 的核心接入第二路流量"]
  primary --> core
  core --> owner["经 Daemon 查询 Main User 的连接归属"]
  owner --> forwarder
```

> 构想 → Intent：由 Primary 统一配置 VPN，通过 Daemon 让 Main User 接入同一核心并查询自己的连接归属。

## 启用、转发与停用

开启时，Primary 启动核心并提交 VPN 策略。Daemon 在 Companion 已安装时维护 Main User 的 VPN 条件与始终开启 VPN 选择。Companion 按该选择与授权状态工作，且依赖 Daemon 在线。没有 Companion 时，核心可继续处理 Managed Profile 的流量。

Companion 为 Main User 建立 TUN，将描述符及标识交给 Daemon。核心取得副本，把它作为第二个入口。相同标识代表同一次转发，新标识使核心切换到新的入口。Main User 的连接归属由 Companion 查询，经 Daemon 回到核心。会话缺失、查询失败或超时时归属为未知。

Companion 在 Daemon 断开后停止转发。核心可暂时持有已有描述符副本，直到通道报告入口已失效。关闭开关时先恢复 Main User 的 VPN 设置，恢复成功后才停止核心。恢复失败会报告失败项，并保留开启状态以便重试。

## Companion 的设置窗口

安装或修复 Companion 时，Daemon 使用一次有恢复日志的临时保护窗口。日志记录临时改动所需的恢复数据，回收窗口时清除。该窗口的生命周期由 [Companion 设置](companion.md) 管理。

两侧职责见 [架构](../architecture/README.md)，运行与通道约定见 [VPN 运行实现](../implementation/vpn-runtime.md) 和 [桥接实现](../implementation/bridge.md)。
