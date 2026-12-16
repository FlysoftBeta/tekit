# 5. 设备状态

这些状态会被 MDM 重置或被系统改回去，所以不是设一次：定时读、缺什么补什么，每条都幂等。
运行期由 `tekit-daemon` 的 Ensure 维持（触发、锁与默认策略见
[architecture.md#ensure](../architecture.md#ensure)）；App 只拥有用户意图，不直接写系统设置。
首次 bootstrap 中，`tekit-adb` 写全局安装白名单、managed App 与主 Companion 的
`android:activate_vpn` AppOp、主 Companion 的无障碍（managed App 在启动前获得 AppOp；shell 只授予
AppOp，不直接授予 `VpnService.prepare` consent）；uid 1000 profile helper 写 managed profile marker
（[bootstrap.md](../bootstrap.md#device-helper)）。
VPN 相关的三项状态（`VpnAppOp`、`AlwaysOnVpn`、`VpnConsent`）只在
`DevicePolicy.vpnEnabled=true` 时由 Ensure 维持；关闭后的清理是 App 触发的 `vpn.restore`
一次性 op，不进入 Ensure 循环。

## 5.1 状态与键

| 状态 | 机制 | 值 |
| --- | --- | --- |
| 无障碍服务 | `Settings.Secure.enabled_accessibility_services` + `accessibility_enabled` | 组件用 `:` 连接；后者 `1` |
| ACTIVATE_VPN | AppOps `android:activate_vpn` | 开启时 App `MODE_ALLOWED`、mdmservice `MODE_IGNORED`；restore 两者为 `MODE_DEFAULT` |
| Always-on VPN | `Settings.Secure.always_on_vpn_app` / `always_on_vpn_lockdown` | 开启时 `app.tekit` / `1`；restore 清为 `null` / `null`（仅当前是 tekit 时） |
| 状态栏 VPN 图标 | `Settings.Secure.icon_blacklist` | 逗号列表；Ensure 补 `vpn`，teardown 去掉；默认 `rotate,headset` |
| 助手 | `Settings.Secure.assistant` | `app.tekit/app.tekit.DockActivity` |
| 系统文件管理器 | `IPackageManager.setApplicationEnabledSetting` | `com.android.documentsui`；`ENABLED` / `DEFAULT` |
| VPN 确认框 | `IPackageManager.setComponentEnabledSetting(com.android.vpndialogs/.ConfirmDialog)` | 开启时 `DISABLED`；restore 为 `DEFAULT` |
| ADB | `Settings.Global.adb_enabled` + helper 策略（[02](02-mdmservice.md)） | `1` / `0`；策略 `{3:1,19:1}` |
| 蓝牙 | helper 策略（[02](02-mdmservice.md)） | `{2:1}` |
| 常驻应用 | `Settings.Global.persistent_app_white_list` | 逗号列表 |
| 安装白名单 | `Settings.Global.install_whitelist` | 分号包起来，`;a;b;`（[03](03-install.md)） |
| managed profile marker | `Settings.Global.tekit_managed_profile_user` | managed profile 的 user id；bootstrap profile helper 读写，host 的 `install` phase 校验，Companion 读取作为自动激活 daemon 的 target |
| 自动激活 stop 抑制 | `Settings.Global.tekit_auto_activation_suppressed_boot` | daemon `system.stop` 写入当前 `BOOT_COUNT`；Companion 与当前 `BOOT_COUNT` 比较，相等时本 boot 不自动激活 |
| boot count | `Settings.Global.boot_count` | 系统维护的 boot 计数；自动激活尝试周期与 stop 抑制比较读取 |

`Settings` 的读写走 [01](01-provider.md) 的 settings provider；daemon 用 `SettingsStore`，bootstrap
用 `ShellSettings`，profile helper 用 `SettingsStore`（主用户的 provider 句柄）。daemon 的
target-user Ensure engine 使用 daemon 目标用户的 settings provider；`mainEnsureEngine` 使用主用户
（user 0）的 provider。`Settings.Secure` 是每用户设置，`Settings.Global` 设备级。bootstrap 的
`ShellSettings` 固定主用户（user 0）；managed profile marker 是 `Settings.Global` 键，由 profile
helper 读写，host 在 `install` phase 用 `settings get global` 校验。写 `null` 即“未设置”。

`Settings.Global.tekit_auto_activation_suppressed_boot` 由 daemon 的 `system.stop` 在
`scheduleShutdown` 前写入当前 `BOOT_COUNT` 字符串；写入失败记录日志但仍 stop；`system.restart`
和 teardown 不写。Companion 自动激活读取当前 `BOOT_COUNT` 与该键：相等则本 boot 不自动；缺失、
非法、不同 boot 或读取失败不抑制。主动 stop 后同一 boot 不会自动重启，下一 boot 恢复；手动直启
仍可用。`tekit_managed_profile_user` 也是 Companion 自动激活的 target 来源，只接受 1..99999；
缺失、非法或读取失败不自动，也不回退 user 0。

## 5.2 多值 Secure 设置

无障碍是冒号分隔的列表，只能读-改-写，不能覆盖别人的条目。组件常量是
`Endpoints.ACCESSIBILITY_COMPONENT`（`app.tekit/app.tekit.EngineerModeActivationService`）。
`SettingsStore` 的 helper 共用一把锁；`ListCodec` 对每个条目做 trim、丢掉空项，值不变时返回
`null`，调用方不写：

```kotlin
// SettingsStore.kt
fun addAccessibilityComponent(component: String): String? = synchronized(lock) {
    val updated = ListCodec.add(secure(ACCESSIBILITY_SERVICES), component, ':')
        ?: return@synchronized null
    putSecure(ACCESSIBILITY_SERVICES, updated)
    putSecure(ACCESSIBILITY_ENABLED, "1")
    updated
}

fun removeAccessibilityComponent(component: String): String? = synchronized(lock) {
    val updated = ListCodec.remove(secure(ACCESSIBILITY_SERVICES), listOf(component), ':')
        ?: return@synchronized null
    putSecure(ACCESSIBILITY_SERVICES, updated)
    if (ListCodec.values(updated, ':').isEmpty()) {
        putSecure(ACCESSIBILITY_ENABLED, "0")
    }
    updated
}
```

`AccessibilityEnsurer` 在列表已有组件但 `accessibility_enabled` 不是 `1` 时仍会补写标志。
`icon_blacklist` 同理是逗号列表：未设置时按系统默认 `rotate,headset` 起算；写这个键会整体替换
系统默认值，所以 `addIconBlacklist` / `removeIconBlacklist` 先填入默认值再读-改-写。Ensure 只往
列表里补 `vpn`，teardown 才去掉。

## 5.3 AppOps：隐藏的 `setMode` 两个形状

```kotlin
// AppOps.kt（daemon）与 ShellAppOps.kt（bootstrap）用同样的两个签名
private val STRING_SET_MODE = arrayOf(
    String::class.java, Int::class.javaPrimitiveType!!,
    String::class.java, Int::class.javaPrimitiveType!!,
)
private val INT_SET_MODE = arrayOf(
    Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
    String::class.java, Int::class.javaPrimitiveType!!,
)

val stringOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
    candidate.name == "setMode" && candidate.parameterTypes.contentEquals(STRING_SET_MODE)
}
if (stringOverload != null) {
    stringOverload.invoke(manager, operation, uid, packageName, mode)
} else {
    // 旧版本没有 String op 重载：先 strOpToOp 换成 int
    val op = AppOpsManager::class.java
        .getMethod("strOpToOp", String::class.java)
        .invoke(null, operation) as? Int
        ?: throw RpcException(ErrorCode.INTERNAL, "no app op for $operation")
    val intOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
        candidate.name == "setMode" && candidate.parameterTypes.contentEquals(INT_SET_MODE)
    } ?: throw RpcException(ErrorCode.INTERNAL, "AppOpsManager has no usable setMode")
    intOverload.invoke(manager, op, uid, packageName, mode)
}
```

读用公开的 `checkOpNoThrow(operation, uid, pkg) == MODE_ALLOWED`。`tekit-daemon` 的 manager 来自
system Context；`tekit-adb` 的 manager 来自 `com.android.shell` package Context，不能用 `android`
的 Context 写 AppOps。bootstrap 用 `ShellAppOps.allowVpn` 把 managed App 和主 Companion 的
`android:activate_vpn` 设为 `MODE_ALLOWED`；managed App 的 AppOp 在启动 managed Primary 前授予。
shell 不授予 `VpnService.prepare` consent，App 检查 prepare consent intent。daemon 找不到重载时
抛 `RpcException(INTERNAL, ...)`，bootstrap 抛 `BootstrapFailure`。

## 5.4 组件 / 应用开关

`DISABLED` 停用、`DEFAULT` 还原成清单默认值（不是 `ENABLED`，别把本来停用的组件打开）。

`tekit-daemon` 不调用 `Context.getPackageManager()` 或 `ServiceManager.getService("package")`：
它的 SELinux 域没有 `package_service` 的 `find`。所有包查询和开关都走 App 通过 bridge 交来的
`IPackageManager`（[10](10-bridge.md)）；`Packages` 封装了应用级与组件级的读写。两种签名的 SDK
切换见 [07 §7.3](07-hidden-api.md#73-按-sdk-选签名)：应用级在所有支持版本都是 5 参（带
`callingPackage`），组件级从 Android 14 起多出 `callingPackage`。

包不存在时 binder 抛 `IllegalArgumentException`；`Packages` 把它映射成 `NOT_FOUND`，Ensure 侧按
`NOT_FOUND` 跳过（也捕获未映射的 `IllegalArgumentException`）。

## 5.5 逗号列表：常驻应用

`persistent_app_white_list` 是 `Settings.Global` 的逗号列表。`SettingsStore` 的
`mergePersistentApps` / `removePersistentApps` 走 `ListCodec` 的 merge/remove（trim、丢空项、
值不变返回 `null`）。`PersistentAppsEnsurer` 先算 `desired = policy.alwaysRunApps - app.tekit`，
再用当前键值、`desired` 和内存里的 `added` 调 `PersistentAppsPlan.compute`：

```kotlin
data class PersistentAppsPlan(val missing: List<String>, val stale: List<String>) {
    companion object {
        fun compute(
            current: String?,
            desired: Collection<String>,
            added: Set<String>,
        ): PersistentAppsPlan {
            val wanted = desired.map(String::trim).filter(String::isNotEmpty).distinct()
            val present = ListCodec.values(current, ',')
            return PersistentAppsPlan(
                missing = wanted.filter { it !in present },
                stale = (added.map(String::trim) + present.filter { it == Endpoints.APP_PACKAGE })
                    .filter(String::isNotEmpty)
                    .filter { it !in wanted }
                    .distinct(),
            )
        }
    }
}
```

`stale` 是本实例加过、但已不在 `desired` 的包，加上列表里无论谁加的 `app.tekit`。先移除
`stale`，再在 `missing` 非空时调用 `mergePersistentApps(desired)`；`added` 只在内存里，daemon
重启后从空集开始重算，合并是幂等的。

名单里的应用由 AMS 当作 persistent 进程：进程退出后立即重启，`force-stop` 和安装替换都不会结束它。

- 标记在创建进程记录时确定。改名单不影响运行中的进程；进程崩溃后重启，标记仍在。
- 替换 APK 后，AMS 用原来的 `ApplicationInfo` 重启进程，旧 APK 路径已删除，进程会反复崩溃重启，
  直到设备重启。会自更新的应用不要放进名单。
- 不重启设备去掉标记：先移出名单，再用 `IActivityManager.killUid(appId, userId, reason)` 丢弃记录；
  新记录按当前名单判断，但 APK 路径仍是原来的，所以应在替换 APK 之前做。
- 查询：`getRunningAppProcesses` 返回的隐藏字段 `flags` 含 `FLAG_PERSISTENT`（`1 shl 1`）。

读-改-写要串行（并发安装会互相覆盖）；`ListCodec` 返回 `null` 表示无需写，不要写空串。
`SettingsStore` 的读-改-写 helper 共用一把锁，`EnsureEngine` 的每一轮由 `passLock` 串行；各 ensurer
只碰自己的 key。

## 5.6 异步生效

写 helper 策略后 MDM 是异步重算的，期间 `SettingsProvider` 仍拒绝 `adb_enabled=1`。
要“写 → 读回 → 读回不匹配就重试”，不要写一次就当成功：

```kotlin
// SettingsStore.kt
fun setAdbEnabled(enabled: Boolean) {
    synchronized(lock) {
        val value = if (enabled) "1" else "0"
        if (global(ADB_ENABLED) == value) return
        val deadline = SystemClock.uptimeMillis() + 2_000
        while (true) {
            putGlobal(ADB_ENABLED, value)
            if (global(ADB_ENABLED) == value) return
            if (SystemClock.uptimeMillis() >= deadline) return
            SystemClock.sleep(200)
        }
    }
}
```

`EnsureEngine` 的下一轮会继续补；不要在单次调用里无限重试，也不要因为读回失败就回滚 helper 行。

## 5.7 谁负责什么

- App 只持久化用户意图。managed Primary 的 daemon 握手会在 `vpnPolicyLock` 内先通过
  `system.policy` 推送 `DevicePolicy`，再读 `system.permissions`；显式界面操作也推送 policy。
  main Companion 的握手只发 `system.hello`/`system.status`，不推 policy、不读 permissions。App
  本身不改这些系统开关。字段与状态文件见
  [contracts.md](../contracts.md#state-file-app-statejson-version-2)。
- `tekit-daemon` 的 Ensure 每轮按当前 policy 写自己的 key；policy 只来自 `system.policy`，它
  写出的 settings 不回读为 policy。target 为 main 时用 target-user engine（含 Assistant），
  primary attach 时启动，循环先按 default policy 运行到首条 `system.policy` 到达。target 非
  main 时用 `mainEnsureEngine`（主用户 settings/packages，使用 companion 的 App UID 或主用户
  `app.tekit` 的 UID，不含 Assistant，不写 target 用户的 settings）：primary attach 时创建，
  首条 `system.policy` 先应用推送的 policy 再启动周期循环，因此 default policy 不写主用户设置；
  首条 `system.policy` 到达前调用 `system.repair` 会按 default policy 运行。`system.permissions`
  只读，不启动循环，只报告四项门禁（无障碍、VPN AppOp、always-on VPN、lockdown）。Ensure 的
  职责表见 [architecture.md#ensure](../architecture.md#ensure)。
- `vpn.restore` 是独立的一次性 op：只清 tekit 的条目，清 always-on 时先写 lockdown 再写 app，且
  只在当前 always-on 仍是 `app.tekit` 时清；主 App 与 mdmservice 的 `activate_vpn` 恢复
  `MODE_DEFAULT`，确认框恢复 `DEFAULT`。`teardown` 的 `SYSTEM` 步骤复用同一实现
  （[architecture.md#teardown](../architecture.md#teardown)）。managed target 下 primary session
  可以调用它，daemon 用主用户的 `mainSettings`/`mainPackages` 和主 App UID 执行，清空主用户
  always-on 后 Companion 的 forwarder follow watch 停止 live forwarder。`MainScopedMethods` 只包含
  `teardown` 和 `update.install`；display 四个方法由 primary session 调用，display 选择与 baseline
  规则见 [contracts](../contracts.md#main-user-target-scope)。Companion session 的 generic 白名单
  只有 `system.hello` 和 `system.status`。真机主用户 display 的密度修改未验证，JVM 测试不覆盖。
