# 移除

Primary 的维护页提供两个破坏性操作，各自确认并报告结果。移除主侧 Companion 面向 Main User。删除 Managed Profile 面向 Daemon 正在服务的资料。

```mermaid
flowchart LR
  ui["Primary 维护页"] --> main["确认移除主侧 Companion"]
  ui --> profile["确认删除 Managed Profile"]
  main --> intent["Primary 将 Companion 设为仅手动设置"]
  intent --> check["Daemon 检查 Always-on VPN 提供者"]
  check --> restore["Daemon 恢复主侧设置并移除登记"]
  restore --> remove["卸载 Companion 并确认包缺位"]
  profile --> preflight["Daemon 检查目标和删除能力"]
  preflight --> delete["请求 Android 删除并确认资料缺位"]
  delete --> stop["清理目标标记及 Activation 镜像，退出 Daemon"]
```

> 构想 → Intent：让用户明确选择移除 Main User 的 Companion 或删除 Managed Profile，并得到所选操作的结果。

## 移除主侧 Companion

Primary 将 Companion 设为仅手动设置后请求 Daemon 移除。用户可显式重新设置 Companion。若 tekit 是 Main User 的 Always-on VPN 提供者，需通过 Android 清除该策略后重试。通过检查后，Daemon 恢复相关 Main User 设置，清理 tekit 的登记并卸载 Companion。

包管理器确认缺位且清理成功后，Primary 报告移除完成。清理或卸载失败时，Daemon 尝试恢复登记及策略维护。结果未确认时可核对系统状态后重试。Managed Profile、受管理应用及其目录记录、Daemon 继续可用。

## 删除 Managed Profile

Daemon 检查目标并请求 Android 按系统限制执行删除。确认资料缺位后，清理匹配的标记与 Activation 镜像并退出。删除带走 Primary 及其产品记录，Android 可以在回复送达前结束 Primary。Main User 中的 Companion、其自身目录记录和安装白名单保留，VPN 转发会随跨资料会话失效而停止。

Primary 存活时，维护页展示失败和未确认结果，用户可核对系统状态后重试。两项操作均依赖活跃的 Primary 与 Daemon 连接。连接不可用时，维护页指向通过系统设置卸载 Main User 中的 Companion。通过维护页执行两项操作时，先移除主侧 Companion，再删除 Managed Profile。

设置意图见 [Companion 设置](companion.md)，资料生命周期见 [Managed Profile](profile.md)，操作结果见 [移除实现](../implementation/removal.md)。
