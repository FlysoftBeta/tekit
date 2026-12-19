# Companion 移除与 Managed Profile 删除

`companion.remove` 清理 Companion (Main User) 及其 Main User 注册与设置。`managedProfile.delete` 删除 Daemon 服务的 Managed Profile，系统随资料删除 Primary (Managed Profile) 及其数据。两项操作分别处理各自的状态，依赖 Primary 会话、有效的 Daemon 目标和独占 RPC 调度。

| RPC | 返回类型 | 空失败列表的含义 |
| --- | --- | --- |
| `companion.remove` | `CompanionRemoveResult(failures)` | 已完成回复前清理，Companion 卸载已调度 |
| `managedProfile.delete` | `ManagedProfileDeleteResult(failures)` | 资料删除已调度，或目标已缺位且清理成功 |

失败项形如 `{error: RpcError}`。两项操作均由 Daemon 决定内部顺序，调用端消费对应结果。独占规则和 DTO 见 [protocol.md](protocol.md)，VPN 策略见 [vpn-runtime.md](vpn-runtime.md)，资料标记来源见 [bootstrap-helper.md](bootstrap-helper.md)。

## `companion.remove`

操作使用固定的 `MainScope`。有效 Daemon 目标检查失败为 `BAD_REQUEST`，Primary 会话缺失为 `UNAVAILABLE`。

1. 预检 Main User 的 Always-on 提供者。tekit 被选为 Always-on 时返回失败，用户通过 Android 清除对应策略后再重试。通过预检后停止 Main User 的 Ensure 循环，探测 Main User 的 `com.iflytek.mdmservice`。软件包服务读取失败记入失败列表，按 MDM 服务缺位处理。
2. 逐项恢复 Main User 状态。移除 tekit 无障碍组件，服务列表为空时将无障碍开关设为 0。随后清理 tekit 的助手组件，清除 `tekit_auto_activation_enabled` 镜像，将 DocumentsUI 恢复到默认启用状态，清理 tekit 持久运行条目并取消显示密度试用。每项恢复独立记录失败。
3. MDM 服务已安装时，移除两条 tekit helper-policy 记录并刷新目录。前序步骤均成功时，清理 tekit 的安装白名单条目和 self row，再刷新目录。安装条目清理失败时保留 self row。MDM 服务缺位时，跳过本步骤的目录、策略及白名单工作。
4. 有失败或缺少 Main User 安装器时，运行恢复并返回对应失败项。恢复使用调用开始捕获的 Companion 会话尝试重建注册，随后重启 Main User Ensure 循环。
5. 清理成功时安排在回复后 1 秒卸载 Companion。卸载时再次检查 Always-on 提供者。`NOT_FOUND` 视为已卸载。回复后的卸载失败写入日志及 `system.status` 的 `lastError`，并在有捕获会话时尝试恢复注册。

Daemon 继续服务其 Managed Profile。已捕获 Companion 会话时，回复前失败中的恢复错误也加入失败列表。原有 RPC 错误码保留，其他异常包装为 `INTERNAL`。

`ProductRuntime.removeCompanion` 在 RPC 前持久化 `CompanionSetupIntent.REMOVED`。写入失败则停止请求，RPC 的所有结果都保留该意图。Maintenance 页面可重试移除，或显式重试 Companion 设置。该意图归 Primary 持有。

## `managedProfile.delete`

Daemon 先读取 Main User 的资料列表和 `Settings.Global.tekit_managed_profile_user`。读取失败直接返回对应错误。资料目标来自 Daemon 的启动目标，按下表决定动作。Profile Owner 不参与判断。

| 目标 | 决策 |
| --- | --- |
| ID 不在 `1..99999` | `REFUSE`，返回 `BAD_REQUEST` |
| 列表中没有该 ID | `ALREADY_ABSENT` |
| 该 ID 对应普通用户 | `REFUSE`，返回 `BAD_REQUEST` |
| 该 ID 对应 Managed Profile | `DELETE` |

`ALREADY_ABSENT` 在回复前停止 Main User Ensure 循环，清除匹配该目标的资料标记与自动激活镜像，返回清理失败并安排回复后关闭 Daemon。标记比较使用 `1..99999` 内整数值。标记缺失、无效或命名其他用户时直接跳过该字段。

`DELETE` 先探测平台删除能力，不可用时在回复中返回预检失败。可用时在回复后 1 秒发起删除。删除调用后读取资料列表，如目标仍存在，以 200 毫秒间隔最多追加 10 次确认。只要读回目标缺位即接受成功，即使平台删除调用报告失败。列表无法读取时采用已报告成功的删除结果。删除未确认时写入 `system.status`，Daemon 保持服务并保留清理状态。

确认删除后，停止 Main User Ensure 循环，尝试删除指向该资料的标记和 `tekit_auto_activation_enabled` 镜像，随后关闭 Daemon。回复后清理失败记入 `system.status`。Companion 留在 Main User，其 VPN 转发器随跨资料会话失效停用，见 [vpn-runtime.md](vpn-runtime.md)。需执行两项操作时，先移除 Companion，再删除资料。资料删除后，Companion 由平台卸载入口处理。

`ProductRuntime.deleteManagedProfile` 要求 Daemon 已连接，调用前停止日志收集器。RPC 返回空列表时维持页面忙碌状态，等待资料删除结束 Primary 进程。

## 页面与升级约定

- `REMOVE_COMPANION` 和 `DELETE_MANAGED_PROFILE` 各有确认对话框、运行提示和失败项列表。两项都要求 Daemon 已连接且页面空闲。Daemon 离线时页面提示从平台设置卸载 Companion。
- Main User Ensure 循环在设置清理前停止。Companion 移除的回复前错误恢复循环，Managed Profile 删除在确认目标缺位后清理标记和镜像。
- 资料确认窗口和 1 秒回复延时是操作时序的一部分。调整窗口时需同步删除确认语义。回复前错误由各自结果类型传递，回复后错误由 `system.status` 反馈。
- Daemon 入口见 [CompanionRemoveHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionRemoveHandlers.kt)、[ManagedProfileDeleteHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDeleteHandlers.kt)、[ManagedProfileDelete.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDelete.kt) 和 [ManagedProfileDeleteRules.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDeleteRules.kt)。
- Primary 入口和页面状态见 [ProductRuntime.kt](../../app/src/main/kotlin/app/tekit/ProductRuntime.kt)、[Uninstall.kt](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt)、[MaintenanceScreen.kt](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt) 和 [TekitUiState.kt](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt)。
