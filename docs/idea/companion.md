# Companion 设置

Primary 请求 Daemon 安装 Main User 落点并配置主侧启动入口和 Activation。设置操作需要已连接的 Daemon 和已记录的 Primary 设备策略。Main User 中的 Companion 提供 Daemon 会话入口和 Activation。主侧 Android 管理检查通过后可使用 Assistant 跳转和 VPN 转发，检查失败时对应入口显示只读权限状态。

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

首次运行的 Primary 记录 `PENDING`，握手并提交策略后尝试设置。同一进程中的一次自动尝试失败时，维护页可显式重试。维护页也可以重建被移除的 Companion，或重新配置已安装的 Companion。设置成功后产品记录为 `DONE`。主侧移除请求会先记录 `MANUAL_ONLY`，用户可明确重新设置以回到 `PENDING`。

设置信息保存在 Primary，表示产品是否需要安排设置。Daemon 日常应用主侧策略时，以 Main User 中 Companion 的实际安装作为条件。已设置的 Companion 被外部移除后，通过维护页重新建立。

## 如何完成

Daemon 在一次临时保护窗口内登记 tekit 自身的目录记录、补齐 Main User 安装并应用 Primary 策略。关键核验包括软件包、无障碍服务、Assistant 入口配置和 Activation 镜像。设置完成可按触发条件验收自动激活。Assistant 跳转和 VPN 转发还要求 tekit 通过独立的 Main User 管理检查。域外 VPN 的 Always-on、Lockdown 和授权由 Android 管理，转发连接由用户在 Main User 确认。

临时修改前，Daemon 记录恢复所需的设备值。开启新窗口前必须完成现有操作日志的恢复。操作结束时，Daemon 负责恢复临时设置并重新启动适用的主侧策略维护。恢复失败时保留日志供重试，已完成的安装和目录登记保留。设置失败使 Primary 的意图保持 `PENDING`。

相关职责见 [首次安装](first-install.md) 与 [架构](../architecture/README.md)。设置完成后的主侧功能见 [Activation](activation.md) 和 [VPN](vpn.md)。

## 查看域内保存的偏好

> 构想 → Intent 让用户在域外核对 Primary 保存的自动激活和 VPN 开关偏好，包括 Daemon 离线时。

用户在 Primary 状态页发起状态共享，再在 Companion 确认接收。通过授权后，Companion 直接读取两个保存值，双方均可撤销。资料暂时不可读时显示不可用。偏好由 Primary 修改。

两个值反映用户在 Primary 保存的选择。自动激活是否会执行取决于 Main User 的激活镜像及启动条件，VPN 是否生效取决于 Android 策略、两侧服务和独立的跨资料 VPN 授权。界面见[状态共享](../implementation/ui.md#profile-status-sharing-ui)。
