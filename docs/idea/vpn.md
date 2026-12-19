# VPN

Primary 持有 VPN 开关、配置、规则、重写器和核心。Companion 在 Main User 建立转发入口，让同一个核心处理域内和域外流量。两侧分别由 Android 管理自己的 VPN 保护。

```mermaid
flowchart LR
  intent["Primary 的 VPN 开关"] --> inner["域内 Always-on VPN 与 Lockdown"]
  intent --> session["用户授权的跨资料会话"]
  session --> outer["域外 Always-on VPN 与 Lockdown"]
  inner --> core["Primary 核心"]
  outer --> forwarder["Companion 转发入口"]
  forwarder -->|TUN 租约| core
  core -->|查询域外连接归属| forwarder
```

> 构想 → Intent：统一管理两侧 VPN，将 Companion 的流量交给同一核心，并按用户查询连接归属。

## 开启与连接

开启意图由 Primary 保存。两侧满足 Android 管理员条件后，由对应管理员为 tekit 启用 Always-on VPN 和 Lockdown，Android 同时授予 VPN 授权。产品展示本地策略与运行状态。已有其他 Always-on VPN 时，该侧保留平台选择。域外转发需要用户在 Main User 确认跨资料连接。Managed Profile 的核心可独立处理域内流量。

Companion 为 Main User 建立 TUN 并经跨资料会话交付描述符副本，由核心确认挂载。域外连接归属在 Main User 查询，缺少有效会话或查询不到时显示未知。

## 关闭与断开

关闭开关后，两侧按所获知的关闭意图清理各自的 tekit VPN 策略和服务。跨资料会话失效时，域外转发停止，域内核心卸下第二路入口。域外的已配置策略由 Android 管理，会话断开时 Lockdown 可能继续限制网络。

Companion 的安装与登记见 [Companion 设置](companion.md)。运行与通道约定见 [VPN 运行时](../implementation/vpn-runtime.md) 和 [桥接实现](../implementation/bridge.md)。
