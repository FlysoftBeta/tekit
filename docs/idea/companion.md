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

During a temporary protection window, Daemon registers tekit in the catalogue, installs it in Main User if needed and applies Primary's policy. Daemon verifies the package, accessibility service, Assistant entry and Activation mirror. Once setup is complete, automatic Activation follows its trigger conditions. Assistant navigation and VPN forwarding also require Main User management authority. Android manages Always-on VPN, Lockdown and VPN permission.

临时修改前，Daemon 记录恢复所需的设备值。开启新窗口前必须完成现有操作日志的恢复。操作结束时，Daemon 负责恢复临时设置并重新启动适用的主侧策略维护。恢复失败时保留日志供重试，已完成的安装和目录登记保留。设置失败使 Primary 的意图保持 `PENDING`。

相关职责见 [首次安装](first-install.md) 与 [架构](../architecture/README.md)。设置完成后的主侧功能见 [Activation](activation.md) 和 [VPN](vpn.md)。

## Connect Companion

On Primary's Network page, tap “连接 Companion” to let Companion read the saved automatic Activation and VPN preferences and establish the session for Main User VPN forwarding and connection owner lookup. The VPN switch keeps its saved value. Access to each channel can be revoked independently. [Network UI](../implementation/ui.md#network-ui)

<a id="查看域内保存的偏好"></a>

## View saved preferences from Main User

> **Intent** Let users check Primary's saved automatic Activation and VPN preferences in Companion, including when Daemon is offline.

Use “开始共享” on Primary's status sharing page to share preferences and open the read-only view in Companion. “连接 Companion” on Primary's Network page also shares the preferences. Either side can revoke the status sharing grant. When the work profile is unavailable, Companion shows that it cannot read the preferences.

Primary owns both preferences. An automatic Activation attempt requires an enabled Main User mirror and a fresh authorized read of the saved automatic Activation preference set to on. Companion uses the same status sharing grant even when the page is closed. Revoking status sharing blocks automatic attempts. VPN operation depends on Android policy, both VPN services and the separate VPN channel grant. [Status sharing UI](../implementation/ui.md#profile-status-sharing-ui)
