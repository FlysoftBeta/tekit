# 移除

Primary 的维护页提供两个破坏性操作，各自确认并报告结果。移除主侧 Companion 面向 Main User。删除 Managed Profile 面向 Daemon 正在服务的资料。

```mermaid
flowchart LR
  ui["Primary 维护页"] --> main["确认移除主侧 Companion"]
  ui --> profile["确认删除 Managed Profile"]
  main --> intent["Primary 记录 REMOVED"]
  intent --> check["Daemon 检查 Always-on VPN 提供者"]
  check --> restore["Daemon 恢复主侧设置并移除登记"]
  restore --> remove["回包后卸载 Companion"]
  profile --> preflight["Daemon 检查目标和删除能力"]
  preflight --> delete["回包后删除并确认资料消失"]
  delete --> stop["清理目标标记及 Activation 镜像，退出 Daemon"]
```

> 构想 → Intent：让用户明确选择移除 Main User 的 Companion 或删除 Managed Profile，并得到所选操作的结果。

## 移除主侧 Companion

Primary 先持久化 `REMOVED`，然后请求 Daemon。该意图在失败或结果不确定时也保留。用户可显式重新设置 Companion。若 tekit 是 Main User 的 Always-on VPN 提供者，需通过 Android 清除 VPN 策略后重试。通过检查后，Daemon 停止主侧策略维护，恢复相关 Main User 设置，并清理辅助策略记录、安装白名单、自身目录记录和 Activation 镜像。回复后卸载 Main User 中的 Companion。

回包前失败时，Daemon 返回失败项，并尝试在适用会话内恢复登记及策略维护。回包后卸载失败记入 Daemon 状态和日志，在适用会话内恢复登记。Companion 已不存在可视为卸载成功。Managed Profile、受管理应用及其目录记录、Daemon 继续可用。

## 删除 Managed Profile

Daemon 检查目标并在成功回复后安排删除。确认资料缺失后，清理匹配的标记与 Activation 镜像并退出。目标已经不存在时同样收尾。删除带走 Primary 及其产品记录。Main User 中的 Companion、其自身目录记录和安装白名单保留，VPN 转发会随跨资料会话失效而停止。

回包前失败由维护页展示，回包后失败由 Daemon 记录，用户可以在仍在线时查看状态。两项操作均依赖活跃的 Primary 与 Daemon 连接。连接不可用时，维护页指向通过系统设置卸载 Main User 中的 Companion。通过维护页执行两项操作时，先移除主侧 Companion，再删除 Managed Profile。

设置意图见 [Companion 设置](companion.md)，资料生命周期见 [Managed Profile](profile.md)，操作结果见 [移除实现](../implementation/removal.md)。
