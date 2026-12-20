# VPN

Primary 持有 VPN 开关、配置、规则、重写器和核心。Companion 在 Main User 建立转发入口，让同一个核心处理域内和域外流量。两侧分别由 Android 管理自己的 VPN 保护。

```mermaid
flowchart LR
  connect["Connect Companion in Primary"] --> session
  connect --> sharing["Share saved automatic Activation and VPN preferences"]
  intent["Primary VPN switch"] --> inner["Managed Profile Always-on VPN and Lockdown"]
  intent --> session["VPN channel of the cross-profile bridge"]
  session --> outer["Main User Always-on VPN and Lockdown"]
  inner --> core["Primary core"]
  outer --> forwarder["Companion forwarding"]
  forwarder -->|TUN lease| core
  core -->|Main User connection owner lookup| forwarder
```

> **Intent** Connect Companion for preference reads and VPN forwarding in one action. Manage both Android users' VPNs with one switch, process their traffic in Primary's core and look up each connection's owner in its own user.

## 开启与连接

Primary saves the VPN switch. Each side uses its own Android management authority to configure Always-on VPN and Lockdown, and Android grants VPN permission. If Android already uses another Always-on VPN package, that choice takes precedence. Tap “连接 Companion” on Primary's Network page to connect Main User forwarding and connection owner lookup and to share the saved automatic Activation and VPN preferences. The saved switch controls VPN startup. The Managed Profile core can process its own traffic independently. [Companion connection](companion.md#connect-companion)

Companion 为 Main User 建立 TUN 并经跨资料会话交付描述符副本，由核心确认挂载。域外连接归属在 Main User 查询，缺少有效会话或查询不到时显示未知。

## 关闭与断开

关闭开关后，两侧按所获知的关闭意图清理各自的 tekit VPN 策略和服务。跨资料会话失效时，域外转发停止，域内核心卸下第二路入口。域外的已配置策略由 Android 管理，会话断开时 Lockdown 可能继续限制网络。

Companion 的安装与登记见 [Companion 设置](companion.md)。运行与通道约定见 [VPN 运行时](../implementation/vpn-runtime.md) 和 [桥接实现](../implementation/bridge.md)。
