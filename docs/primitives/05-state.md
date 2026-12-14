# 5. 设备状态

这些状态会被 MDM 重置或被系统改回去，所以不是设一次：定时读、缺什么补什么，每条都幂等。
tekit 里写这些状态的是 `tekit-daemon` 的 `EnsureEngine`：`system.policy` / `system.repair` 立即跑一轮，
之后每 10 秒跑一轮；App 只拥有“用户想要什么”的意图，不直接写系统设置。VPN 的三项状态只在
`DevicePolicy.vpnEnabled=true` 时由 Ensure 维持；关闭时 Ensure 不写，改由 App 触发的
`vpn.restore` op 一次性清理，不进入 10 秒循环。

## 5.1 状态与键

| 状态 | 机制 | 值 |
| --- | --- | --- |
| 无障碍服务 | `Settings.Secure.enabled_accessibility_services` + `accessibility_enabled` | 组件用 `:` 连接；后者 `1` |
| ACTIVATE_VPN | AppOps `android:activate_vpn` | 开启时自己 `MODE_ALLOWED`、MDM `MODE_IGNORED`；关闭 restore 为 `MODE_DEFAULT` |
| Always-on VPN | `Settings.Secure.always_on_vpn_app` / `always_on_vpn_lockdown` | 开启时包名 / `1`；关闭 restore 为 `null` / `null` |
| 状态栏 VPN 图标 | `Settings.Secure.icon_blacklist` | 逗号列表，加/去 `vpn`；默认 `rotate,headset` |
| 助手 | `Settings.Secure.assistant` | 组件名 |
| 系统文件管理器 | `IPackageManager.setApplicationEnabledSetting` | `ENABLED` / `DEFAULT` |
| VPN 确认框 | `IPackageManager.setComponentEnabledSetting(com.android.vpndialogs/.ConfirmDialog)` | 开启时 `DISABLED`；关闭 restore 为 `DEFAULT` |
| ADB | `Settings.Global.adb_enabled` + helper 策略（[02](02-mdmservice.md)） | `1` / `0`；策略 `{3:1,19:1}` |
| 蓝牙 | helper 策略（[02](02-mdmservice.md)） | `{2:1}` |
| 常驻应用 | `Settings.Global.persistent_app_white_list` | 逗号列表 |
| 安装白名单 | `Settings.Global.install_whitelist` | 分号包起来，`;a;b;`（[03](03-install.md)） |

`Settings` 的读写走 [01](01-provider.md) 的 settings provider（`GET_secure` / `PUT_secure` / `GET_global` /
`PUT_global`，参数只有 `_user` 与 `value`）；写 `null` 即“未设置”。

`tekit-daemon`（uid 1000）用 calling package `android`。`tekit-adb`（uid 2000）在 bootstrap 里写
无障碍和安装白名单时用 `com.android.shell`，不能用 `android`。

## 5.2 多值 Secure 设置

无障碍是冒号分隔的列表，只能读-改-写，不能覆盖别人的条目：

```kotlin
// secureString / putSecureString / putGlobal / getGlobal 即 01 的 settings provider 封装
const val SERVICES = "enabled_accessibility_services"
const val ENABLED = "accessibility_enabled"
val component = "app.tekit/app.tekit.EngineerModeActivationService"

fun services(): List<String> = secureString(SERVICES).orEmpty()
    .split(':').map { it.trim() }.filter { it.isNotEmpty() }

fun add() {
    val current = services()
    if (component in current) return
    putSecureString(SERVICES, (current + component).joinToString(":"))
    putSecureString(ENABLED, "1")
}

fun remove() {
    val current = services()
    if (component !in current) return
    val remaining = current - component
    putSecureString(SERVICES, remaining.joinToString(":"))
    if (remaining.isEmpty()) putSecureString(ENABLED, "0")
}
```

同理 `icon_blacklist` 是逗号列表，加/去 `vpn` 时保留原条目；写 `icon_blacklist` 会整体替换系统默认值
（默认 `rotate,headset`），所以未设置时要按默认值起算。

## 5.3 AppOps：隐藏的 `setMode` 两个形状

```kotlin
fun setAppOpsMode(pkg: String, uid: Int, operation: String, mode: Int) {
    val manager = context.getSystemService(AppOpsManager::class.java)
    runCatching {
        // 新版：按 op 名字
        AppOpsManager::class.java.methods.first { m ->
            m.name == "setMode" && m.parameterTypes.contentEquals(arrayOf(
                String::class.java, Int::class.javaPrimitiveType,
                String::class.java, Int::class.javaPrimitiveType,
            ))
        }.invoke(manager, operation, uid, pkg, mode)
        return
    }
    // 老版：先换成 int op
    val op = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java)
        .invoke(null, operation) as Int
    AppOpsManager::class.java.methods.first { m ->
        m.name == "setMode" && m.parameterTypes.contentEquals(arrayOf(
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            String::class.java, Int::class.javaPrimitiveType,
        ))
    }.invoke(manager, op, uid, pkg, mode)
}
```

读用公开的 `checkOpNoThrow(operation, uid, pkg) == MODE_ALLOWED`。`tekit-daemon` 的 manager 来自
system Context；`tekit-adb` 的 manager 来自 `com.android.shell` package Context，不能用
`android` 的 Context 写 AppOps。

## 5.4 组件 / 应用开关

`DISABLED` 停用、`DEFAULT` 还原成清单默认值（不是 `ENABLED`，别把本来停用的组件打开）。

`tekit-daemon` 不调用 `Context.getPackageManager()` 或 `ServiceManager.getService("package")`：
它的 SELinux 域没有 `package_service` 的 `find`。所有包查询和开关都走 App 通过 bridge 交来的
`IPackageManager`：

```kotlin
fun setComponent(component: String, state: Int) {
    val name = ComponentName.unflattenFromString(component) ?: return
    // API 34 起这个 binder 调用多了 callingPackage 参数
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        packageManager.setComponentEnabledSetting(name, state, 0, USER_ID, "android")
    } else {
        packageManager.setComponentEnabledSetting(name, state, 0, USER_ID)
    }
}
```

包不存在时 `getApplicationEnabledSetting` 抛 `IllegalArgumentException`，要当成 `NOT_FOUND` 跳过。

## 5.5 逗号列表：常驻应用

```kotlin
const val PERSISTENT = "persistent_app_white_list"   // Settings.Global，逗号分隔

fun listed(value: String?): List<String> =
    value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

/** 只补缺失项；已全在列表里返回 null（不必写）。 */
fun merge(current: String?, wanted: Collection<String>): String? {
    val names = listed(current)
    val missing = wanted.filter { it !in names }.distinct()
    return if (missing.isEmpty()) null else (names + missing).joinToString(",")
}

/** 只移自己加过的；列表里没有的忽略。 */
fun without(current: String, removed: Collection<String>): String? {
    val names = listed(current)
    val remaining = names.filter { it !in removed }
    return if (remaining.size == names.size) null else remaining.joinToString(",")
}
```

名单里的应用由 AMS 当作 persistent 进程：进程退出后立即重启，`force-stop` 和安装替换都不会结束它。

- 标记在创建进程记录时确定。改名单不影响运行中的进程；进程崩溃后重启，标记仍在。
- 替换 APK 后，AMS 用原来的 `ApplicationInfo` 重启进程，旧 APK 路径已删除，进程在
  `updateLocaleListFromAppContext` 空指针崩溃并反复重启，直到设备重启。会自更新的应用不要放进名单。
- 不重启设备去掉标记：先移出名单，再用 `IActivityManager.killUid(appId, userId, reason)` 丢弃记录。
  新记录按当前名单判断，但 APK 路径仍是原来的，所以应在替换 APK 之前做。
- 查询：`getRunningAppProcesses` 返回的隐藏字段 `flags` 含 `FLAG_PERSISTENT`（`1 shl 1`）。

读-改-写要串行（并发安装会互相覆盖）；`merge` 返回 null 表示无需写，不要写空串。`EnsureEngine` 的
所有设置写入共用一把锁，各 ensurer 只碰自己的 key。

## 5.6 异步生效

写 helper 策略后 MDM 是异步重算的，期间 `SettingsProvider` 仍拒绝 `adb_enabled=1`。
要“写 → 读回 → 不等就重试”，而不是写一次就当成功：

```kotlin
suspend fun setAdb(enabled: Boolean) {
    val value = if (enabled) "1" else "0"
    val deadline = System.currentTimeMillis() + 2_000
    while (true) {
        putGlobal("adb_enabled", value)
        if (getGlobal("adb_enabled") == value) return
        if (System.currentTimeMillis() >= deadline) return    // 下一轮再补
        delay(200)
    }
}
```

`EnsureEngine` 的下一轮（10 秒）会继续补；不要在单次调用里无限重试，也不要因为读回失败就回滚
helper 行。

## 5.7 谁负责什么

- App 持久化用户意图（`vpnWanted`、`usbDebugging`、`allowDocumentsUi`、`allowBluetooth`、
  `alwaysRunApps`）并通过 `system.policy` 推给 daemon；App 自己不改这些系统开关。
- `tekit-daemon` 的 Ensure 每轮只按当前 policy 写自己的 key；`system.permissions` 只报告四项门禁
  （无障碍、VPN AppOp、always-on VPN、lockdown）。
- `vpn.restore` op 只清 tekit 自己的条目：始终先清 lockdown 再清 app，AppOp 和确认框恢复
  `DEFAULT`；`teardown` 复用同一实现。
- `teardown` 只撤 tekit 自己写过的条目：恢复 `DEFAULT`/原值，别人的行不动。
