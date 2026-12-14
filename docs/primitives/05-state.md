# 5. 设备状态

这些状态会被 MDM 重置或被系统改回；写入后要读回确认，每次操作都幂等。

## 5.1 状态与键

| 状态 | 机制 | 值/格式 |
| --- | --- | --- |
| 无障碍服务 | `Settings.Secure.enabled_accessibility_services` + `accessibility_enabled` | 组件用 `:` 连接；后者 `1` |
| ACTIVATE_VPN | AppOps `android:activate_vpn` | per-UID AppOp；`MODE_ALLOWED` / `MODE_IGNORED` / `MODE_DEFAULT` |
| Always-on VPN | `Settings.Secure.always_on_vpn_app` / `always_on_vpn_lockdown` | 包名 / `1` 或 `0` |
| 状态栏 VPN 图标 | `Settings.Secure.icon_blacklist` | 逗号列表；默认 `rotate,headset`；写入替换默认值 |
| 助手 | `Settings.Secure.assistant` | 组件名；`DevicePolicy.assistantEnabled=false` 时写 `null` |
| 应用/组件开关 | `IPackageManager.setApplicationEnabledSetting` / `setComponentEnabledSetting` | `DISABLED` / `DEFAULT` / `ENABLED` |
| VPN 确认框 | `IPackageManager.setComponentEnabledSetting(com.android.vpndialogs/.ConfirmDialog)` | 停用组件可跳过确认框 |
| ADB | `Settings.Global.adb_enabled` + helper 策略（[02](02-mdmservice.md)） | `1` / `0` |
| 蓝牙 | helper 策略（[02](02-mdmservice.md)） | 见 [02](02-mdmservice.md) |
| 常驻应用 | `Settings.Global.persistent_app_white_list` | 逗号列表 |
| 安装白名单 | `Settings.Global.install_whitelist` | 分号包起来，`;a;b;`（[03](03-install.md)） |
| boot count | `Settings.Global.boot_count`（`BOOT_COUNT`） | 系统维护的 boot 计数 |

Settings 的读写走 [01](01-provider.md) 的 settings provider；`Settings.Secure` 是每用户设置，
`Settings.Global` 设备级。Secure 键按目标用户的 `_user` 读写；Global 键也通过 provider 的调用形状
访问。写 `null` 即“未设置”。

## 5.2 多值 Secure 设置

无障碍是冒号分隔的列表，只能读-改-写，不能覆盖别人的条目。列表要 trim、丢掉空项，值不变时不写：

```kotlin
fun addComponent(value: String?, component: String, separator: Char): String? {
    val current = value.orEmpty().split(separator).map(String::trim).filter(String::isNotEmpty)
    if (component in current) return null
    return (current + component).joinToString(separator.toString())
}
```

`accessibility_enabled` 为 `0`、但 `enabled_accessibility_services` 里已有组件时，仍需补写 `1`。
`icon_blacklist` 同样是逗号列表：未设置时按系统默认 `rotate,headset` 起算；写这个键会整体替换系统
默认值，所以读-改-写前先把默认值算进去。

## 5.3 AppOps：隐藏的 `setMode` 与 VPN 预授权

```kotlin
// 隐藏的 AppOpsManager.setMode 两个签名：String op 与 int op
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
        ?: throw IllegalStateException("no app op for $operation")
    val intOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
        candidate.name == "setMode" && candidate.parameterTypes.contentEquals(INT_SET_MODE)
    } ?: throw IllegalStateException("AppOpsManager has no usable setMode")
    intOverload.invoke(manager, op, uid, packageName, mode)
}
```

读用公开的 `checkOpNoThrow(operation, uid, pkg) == MODE_ALLOWED`。uid 1000 的 manager 来自 system
Context；uid 2000 的 manager 必须来自 `com.android.shell` 的 package Context，不能用 `android` 的
Context 写 AppOps。

`android:activate_vpn` 是 per-UID AppOp。`VpnService.prepare` 的预授权判断用
`Binder.getCallingUid()` 调 `AppOpsManager.noteOpNoThrow(OP_ACTIVATE_VPN, uid, packageName)`：只有
`MODE_ALLOWED` 才视为已预授权。预授权通过且 always-on/当前 prepared 包等其他条件也通过时，
`prepare` 返回 `null`；否则返回确认 Intent。always-on 包被设置时系统会先对当前包执行
`prepareInternal`，之后的 `prepare` 仍依赖这个 AppOp。

因此，shell 通过 `com.android.shell` 的 package Context 调 hidden
`AppOpsManager.setMode("android:activate_vpn", uid, pkg, MODE_ALLOWED)` 可让 App 的
`VpnService.prepare` 静默通过；前提是 `uid` 必须是目标用户里的那个 App UID
（`userId * 100000 + appId`），不能把主用户 UID 写到 managed 用户。shell 只写 AppOp 不等于调用
hidden 的 `setVpnPackageAuthorization`；平台实际判断依据是 AppOp。App 仍要在启动 VPN 前检查
`VpnService.prepare` 的结果。

## 5.4 组件 / 应用开关

`DISABLED` 停用、`DEFAULT` 还原成清单默认值（不是 `ENABLED`，别把本来停用的组件打开）。

`IPackageManager` 的应用级与组件级签名及 SDK 切换见 [07 §7.3](07-hidden-api.md#73-按-sdk-选签名)。
应用级 enabled 设置在设备上只有 5 参形式（末位 `callingPackage`）；组件级在 Android 13 及以前是
4 参，Android 14 起多出 `callingPackage`。包不存在时 binder 抛 `IllegalArgumentException`。

`sprd_engineermode_app` 域的进程没有 `package_service` 的 `service_manager find`，
`Context.getPackageManager()` 与 `ServiceManager.getService("package")` 都不可用；包查询和开关要由
能访问 package 的进程交来 binder。

## 5.5 常驻应用

`persistent_app_white_list` 是 `Settings.Global` 的逗号列表。名单里的应用由 AMS 当作 persistent
进程：进程退出后立即重启，`force-stop` 和安装替换都不会结束它。

- 标记在创建进程记录时确定。改名单不影响运行中的进程；进程崩溃后重启，标记仍在。
- 替换 APK 后，AMS 用原来的 `ApplicationInfo` 重启进程，旧 APK 路径已删除，进程会反复崩溃重启，
  直到设备重启。会自更新的应用不要放进名单。
- 不重启设备去掉标记：先移出名单，再用 `IActivityManager.killUid(appId, userId, reason)` 丢弃记录；
  新记录按当前名单判断，但 APK 路径仍是原来的，所以应在替换 APK 之前做。
- 查询：`getRunningAppProcesses` 返回的隐藏字段 `flags` 含 `FLAG_PERSISTENT`（`1 shl 1`）。

列表读-改-写要串行（并发安装会互相覆盖）；值没有变化时不要写空串。

## 5.6 异步生效

写 helper 策略后 MDM 是异步重算的，期间 `SettingsProvider` 仍拒绝 `adb_enabled=1`。
要“写 → 读回 → 读回不匹配就重试”，不要写一次就当成功：

```kotlin
fun setSettingVerified(global: (String) -> String?, putGlobal: (String, String) -> Unit, value: String) {
    val deadline = SystemClock.uptimeMillis() + 2_000
    while (true) {
        putGlobal("adb_enabled", value)
        if (global("adb_enabled") == value) return
        if (SystemClock.uptimeMillis() >= deadline) return
        SystemClock.sleep(200)
    }
}
```

单次调用只做到有界等待；读回失败不回滚 helper 行。
