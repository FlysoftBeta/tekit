# Companion 移除与 Managed Profile 删除

`companion.remove` 清理 Companion (Main User) 及其 Main User 注册与设置。`managedProfile.delete` 删除 Daemon 服务的 Managed Profile，系统随资料删除 Primary (Managed Profile) 及其数据。两项操作分别处理各自的状态，依赖 Primary 会话、有效的 Daemon 目标和独占 RPC 调度。

| RPC | 返回类型 | 空失败列表的含义 |
| --- | --- | --- |
| `companion.remove` | `CompanionRemoveResult(failures)` | Main User 清理成功，包管理器确认 Companion 缺位 |
| `managedProfile.delete` | `ManagedProfileDeleteResult(failures)` | 用户服务确认目标缺位，Main User 标记和镜像清理成功 |

失败项形如 `{error: RpcError}`。两项操作均由 Daemon 决定内部顺序，调用端消费对应结果。独占规则和 DTO 见 [protocol.md](protocol.md)，VPN 策略见 [vpn-runtime.md](vpn-runtime.md)，资料标记来源见 [bootstrap-helper.md](bootstrap-helper.md)。

## `companion.remove`

操作使用固定的 `MainScope`。有效 Daemon 目标检查失败为 `BAD_REQUEST`，Primary 会话缺失为 `UNAVAILABLE`。

1. 预检 Main User 的 Always-on 提供者及 Main User 安装器和包服务。tekit 被选为 Always-on 时返回失败，用户通过 Android 清除对应策略后再重试。通过预检后停止 Main User 的 Ensure 循环，探测 Main User 的 `com.iflytek.mdmservice`。软件包服务读取失败记入失败列表。
2. 逐项恢复 Main User 状态。移除 tekit 无障碍组件，服务列表为空时将无障碍开关设为 0。随后清理 tekit 的助手组件，清除 `tekit_auto_activation_enabled` 镜像，将 DocumentsUI 恢复到默认启用状态，清理 tekit 持久运行条目并取消显示密度试用。每项恢复独立记录失败。
3. MDM 服务已安装时，移除两条 tekit helper-policy 记录并刷新目录。前序步骤均成功时，读取并清理 tekit 的安装白名单条目和 self row，再刷新目录。安装条目清理失败时保留 self row。MDM 服务缺位时，跳过本步骤的目录、策略及白名单工作。
4. 清理成功时再次检查 Always-on 提供者，再卸载 Main User 的 Companion。保留 Android 的 VPN 策略和锁定设置。包管理器卸载观察器等待最多 60 秒，随后查询 Main User 的安装标记，含被隐藏的包。尚未确认缺位时以 200 毫秒间隔最多追加 10 次检查。包查询确认缺位时即接受已经缺位、卸载回调超时等情形。
5. 清理或卸载阶段失败时，在独占调用内尝试恢复。包未确认缺位时恢复捕获的 tekit 自身目录行和白名单条目，再按安装状态恢复 Main User Ensure 循环。恢复错误随结果返回，失败写入日志和 `system.status.lastError`。

Daemon 继续服务其 Managed Profile。卸载回报成功却无法确认包缺位，或回读失败时，结果包含 `TIMEOUT`。系统拒绝卸载且包继续存在时，返回平台错误。

Maintenance calls `PrimaryCompanionSetup.remove` through `PrimaryRuntime.companionSetup`. Before the RPC, Primary persists `CompanionSetupIntent.MANUAL_ONLY` to disable automatic setup. This records the setup preference independently of the installed package state. A failed write or a setup job in progress blocks the removal request. Primary waits up to 90 seconds for a reply. On timeout, disconnect or an unreadable reply, the UI asks the user to verify the result in Android settings. Maintenance offers a removal retry and an explicit Companion setup action.

## `managedProfile.delete`

Daemon 先读取 Main User 的资料列表和 `Settings.Global.tekit_managed_profile_user`。读取失败直接返回对应错误。资料目标来自 Daemon 的启动目标，按下表决定动作。Profile Owner 不参与判断。

| 目标 | 决策 |
| --- | --- |
| ID 不在 `1..99999` | `REFUSE`，返回 `BAD_REQUEST` |
| 列表中没有该 ID | `CHECK_ABSENCE`，直接按 ID 确认是否缺位 |
| 该 ID 对应普通用户 | `REFUSE`，返回 `BAD_REQUEST` |
| 该 ID 对应 Managed Profile | `DELETE` |

删除目标必须与 `tekit_managed_profile_user` 指针一致。指针指向其他资料时，Daemon 拒绝请求并保留主用户设置。指针缺失时仅允许确认资料已不存在。

`DELETE` 按 ID 确认用户存在并探测平台删除能力，随后在原独占调用内请求 Android 删除目标。Android 的用户删除限制参与该操作。平台接受删除请求后，目标仍可能处于删除过程中。

两个分支按 ID 查询用户。资料列表可能省略删除中的用户，按 ID 查询能区分该状态和缺位。目标存在或者读失败时，以 500 毫秒为间隔最多追加 40 次确认。无法确认时返回错误并写入 `system.status.lastError`，Daemon 继续服务并保留资料标记与激活镜像。

确认缺位后，停止 Main User Ensure 循环，清除匹配的[工作资料指针](protocol.md#工作资料指针)和 `tekit_auto_activation_enabled` 镜像。随后 Daemon 在独占调用内进入停止状态，回复宽限期后退出。清理失败随结果返回并写入日志。Companion 留在 Main User，其 VPN 转发器随跨资料会话失效停用，见 [VPN 运行时](vpn-runtime.md)。需执行两项操作时，先移除 Companion，再删除资料。资料删除后，Companion 由平台卸载入口处理。

Android 删除资料时可直接结束 Primary，因而回复可能无法送达。Primary 存活时根据 RPC 结果或通信异常报告状态，并释放界面的操作锁。删除结果不明时提示到 Android 设置核对。

## 页面与升级约定

- `REMOVE_COMPANION` and `DELETE_MANAGED_PROFILE` each have their own warning, confirmation and failure details. Both require a ready Daemon session and an idle page. The confirmation belongs to the session generation that opened it. The page also explains how to uninstall Companion through Android settings if Daemon is offline.
- Main User Ensure 循环在设置清理前停止。Companion 移除失败时尝试恢复循环，Managed Profile 删除在确认目标缺位后清理标记和镜像。
- Each command uses the ready Daemon connection selected for that request. The UI takes its result directly from the call. Only an empty failure list confirms success. When the operation may have run but the reply cannot be verified, the UI asks the user to check Android settings before retrying. The UI releases its busy flag when the call ends. Keep the Primary deadline aligned with the uninstall observer and readback windows.
- Daemon 入口见 [CompanionRemoveHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/companion/CompanionRemoveHandlers.kt)、[ManagedProfileDeleteHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDeleteHandlers.kt)、[ManagedProfileDelete.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDelete.kt) 和 [ManagedProfileDeleteRules.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ManagedProfileDeleteRules.kt)。
- Primary and UI entry points are [PrimaryRuntime.kt](../../app/src/main/kotlin/app/tekit/primary/PrimaryRuntime.kt), [Uninstall.kt](../../app/src/main/kotlin/app/tekit/ui/Uninstall.kt), [MaintenanceScreen.kt](../../app/src/main/kotlin/app/tekit/ui/MaintenanceScreen.kt) and [TekitUiState.kt](../../app/src/main/kotlin/app/tekit/ui/TekitUiState.kt).
