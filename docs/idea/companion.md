# Companion 设置

Primary 可以为 Main User 建置 Companion，让启动入口、Activation 和 VPN 转发获得所需的主侧配置。建立 Companion 需要已连接的 Daemon 和已记录的 Primary 设备策略。

```mermaid
flowchart LR
  pending["Primary 记录待设置"] --> connect["Daemon 接入并记录设备策略"]
  retry["维护页显式重试"] --> pending
  connect --> setup["Daemon 安装或重新登记 Companion"]
  setup --> proof["应用并核验 Main User 策略"]
  proof --> clean["完成临时保护窗口的恢复"]
  clean --> done["Primary 记录设置完成"]
```

> 构想 → Intent：把 Main User 的 Companion 安装、登记和关键策略核验合为一次可重试的操作。

## 何时设置

首次运行的 Primary 记录 `PENDING`，握手并提交策略后尝试设置。同一进程中的一次自动尝试失败时，维护页可显式重试。维护页也可以重建被移除的 Companion，或重新配置已安装的 Companion。成功后产品记录为 `DONE`。主侧移除请求会先记录 `REMOVED`，用户可明确重新设置以回到 `PENDING`。

设置信息保存在 Primary，表示产品是否需要安排设置。Daemon 日常应用主侧策略时，以 Main User 中 Companion 的实际安装作为条件。已设置的 Companion 被外部移除后，通过维护页重新建立。

## 如何完成

Daemon 在一次临时保护窗口内登记 tekit 自身的目录记录、安装缺失的 Companion 或确认已有安装，并应用 Primary 策略。关键核验包括软件包、无障碍服务、Assistant 入口和 Activation 镜像。安装窗口的恢复范围是 Private DNS 与相关服务状态。域外 VPN 的 Always-on、Lockdown 和授权由 Android 管理，转发连接由用户在 Main User 确认。

临时修改前，Daemon 记录恢复所需的设备值。开启新窗口前必须完成现有操作日志的恢复。操作结束时，Daemon 负责恢复临时设置并重新启动适用的主侧策略维护。恢复失败时保留日志供重试，已完成的安装和目录登记保留。设置失败使 Primary 的意图保持 `PENDING`。

相关职责见 [首次安装](first-install.md) 与 [架构](../architecture/README.md)。设置完成后的主侧功能见 [Activation](activation.md) 和 [VPN](vpn.md)。
