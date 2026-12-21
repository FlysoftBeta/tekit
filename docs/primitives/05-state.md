# 5. 设备状态

设备状态分布在 Settings Provider、AppOps、PackageManager 和 OEM MDM 中。状态读取使用对应接口，
MDM 或系统策略可以异步写入同一状态。

## 5.1 状态与键

| 状态 | 接口 | 作用域与值 |
| --- | --- | --- |
| 无障碍服务 | `Settings.Secure.enabled_accessibility_services` + `accessibility_enabled` | 每用户的冒号分隔组件列表与 `1` / `0` 开关 |
| VPN AppOp | AppOps `android:activate_vpn` | 目标应用 UID 对应的 `MODE_ALLOWED` / `MODE_IGNORED` / `MODE_DEFAULT` |
| Always-on VPN | `Settings.Secure.always_on_vpn_app` / `always_on_vpn_lockdown` | 每用户的包名及 `1` / `0` 锁定开关 |
| 状态栏 VPN 图标 | `Settings.Secure.icon_blacklist` | 每用户的逗号分隔列表，未设置时使用默认值 `rotate,headset` |
| 助手 | `Settings.Secure.assistant` | 每用户的组件名 |
| 应用或组件开关 | `IPackageManager.setApplicationEnabledSetting` / `setComponentEnabledSetting` | 每用户的 `DISABLED` / `DEFAULT` / `ENABLED` |
| VPN 确认组件 | `com.android.vpndialogs/.ConfirmDialog` | OEM 设备上的组件启用状态，VPN 授权状态见 §5.3 |
| ADB | `Settings.Global.adb_enabled` 与 [helper 策略](02-mdmservice.md) | 设备级 `1` / `0` 和 MDM 策略 |
| 蓝牙 | [helper 策略](02-mdmservice.md) | MDM 设备策略 |
| 常驻应用 | `Settings.Global.persistent_app_white_list` | 设备级逗号分隔包名列表 |
| 安装白名单 | `Settings.Global.install_whitelist` | 设备级列表，形如 `;a;b;`。见 [安装白名单](03-install.md#34-安装白名单) |
| 启动计数 | `Settings.Global.boot_count`（`BOOT_COUNT`） | 系统维护的设备启动次数 |

Settings Provider 的 `_user` 指向 `Settings.Secure` 的目标用户。`Settings.Global` 设备共享，使用同形的
Provider 调用参数。写 `null` 表示未设置。[外部 ContentProvider](01-provider.md)

## 5.2 多值 Secure 设置

无障碍列表使用 `:` 分隔组件名。新增组件时保留已存条目，解析时去除条目首尾空白和空项。
组件已存在时，本示例返回 `null`，表示无需写入列表。

```kotlin
fun addComponent(value: String?, component: String, separator: Char): String? {
    val current = value.orEmpty().split(separator).map(String::trim).filter(String::isNotEmpty)
    if (component in current) return null
    return (current + component).joinToString(separator.toString())
}
```

`accessibility_enabled` 是独立开关。组件列表包含目标服务且开关为 `0` 时，开关值仍决定总体启用状态。
`icon_blacklist` 使用 `,` 分隔条目。写入会替换整个有效列表，未设置时以 `rotate,headset` 为读改写基线。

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

公开接口 `checkOpNoThrow(operation, uid, pkg)` 返回当前模式。上述 `setMode` 需要具备
相应权限和正确归因的 `AppOpsManager`。UID 1000 使用 system Context，UID 2000 的归因包为
`com.android.shell`。

`android:activate_vpn` 的目标 UID 取自应用所在用户，Android 的编码为 `userId * 100000 + appId`。
平台检查 VPN 预授权时使用 `Binder.getCallingUid()` 和包名调用 `noteOpNoThrow(OP_ACTIVATE_VPN, uid,
packageName)`，`MODE_ALLOWED` 对应该项预授权。Always-on 配置与当前准备状态也参与平台判断。
应用以 `VpnService.prepare` 的返回值判断下一步。返回 `null` 表示已准备，返回 `Intent` 时交互由系统界面处理。

## 5.4 组件 / 应用开关

`DISABLED` 停用应用或组件，`DEFAULT` 恢复清单默认值，`ENABLED` 显式启用。

`IPackageManager` 的应用级与组件级签名及 SDK 切换见 [07 §7.3](07-hidden-api.md#73-按-sdk-选签名)。
应用级 enabled 设置在设备上只有 5 参形式（末位 `callingPackage`）；组件级在 Android 13 及以前是
4 参，Android 14 起多出 `callingPackage`。包不存在时 binder 抛 `IllegalArgumentException`。

`sprd_engineermode_app` 域缺少 `package_service` 的 `service_manager find`，直接通过
`Context.getPackageManager()` 或 `ServiceManager.getService("package")` 无法获取服务。若使用接收的
`IPackageManager` Binder，调用仍受服务端的身份与权限检查。

## 5.5 常驻应用

OEM 的 `persistent_app_white_list` 为 `Settings.Global` 中的逗号分隔包名列表。AMS 创建进程记录时
按名单设置 persistent 标记，现有记录保留其标记。退出后 AMS 可按该记录重启进程，常规 force-stop
或安装替换无法可靠回收 persistent 记录。

- `getRunningAppProcesses` 的隐藏 `flags` 字段包含 `FLAG_PERSISTENT`（`1 shl 1`）。
- `IActivityManager.killUid(appId, userId, reason)` 可丢弃该用户下对应 appId 的进程记录。重建记录
  重新读取名单。APK 替换后用缓存的 `ApplicationInfo` 重启，可能因归档路径失效而进入崩溃重启循环。
- 对名单的写入替换整个值。使用同一锁可以协调进程内的读改写，多进程写入需要另外协调。列表不变时
  保留存储值。

## 5.6 异步生效

Helper 策略由 MDM 异步重新计算。Settings Provider 在策略生效前可能拒绝 `adb_enabled=1`。
下例在有限期限内写入并读回该键，直到读回值相符。调用结束时可通过读回区分已生效与等待超时。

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

等待只涉及设置键，helper 策略行有独立的生命周期。

## 5.7 DevicePolicyManager VPN 策略

`setAlwaysOnVpnPackage(admin, vpnPackage, lockdownEnabled)` 自 API 24 起可由当前用户的 Device Owner 或 Profile Owner 调用。非空包名须对应已安装、目标 API 至少为 24、声明了受 `BIND_VPN_SERVICE` 保护的 `VpnService` 且支持 Always-on 的应用。成功配置后 Android 自动授予该 VPN 授权，并在重启后保留常驻设置。`lockdownEnabled=true` 时，VPN 未连通期间 Android 限制网络。传入 `null` 清除常驻策略。自 API 31 起，只能以 `null` 清理由该管理员配置的策略。[Android API 文档](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#setAlwaysOnVpnPackage(android.content.ComponentName,%20java.lang.String,%20boolean))

`getAlwaysOnVpnPackage(admin)` 自 API 24 起返回包名，`isAlwaysOnVpnLockdownEnabled(admin)` 自 API 29 起查询 Lockdown。OEM 和 Android 版本可能限制 Secure 状态键的可读性。应用授权就绪状态由 `VpnService.prepare` 的返回值表示。[Android API 文档](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#isAlwaysOnVpnLockdownEnabled(android.content.ComponentName))

### Live Android system VPN policy

An authorized system caller can apply the per-user policy through the live VPN manager. `setAlwaysOnVpnPackageForUser` accepts the Android user, VPN package and Lockdown flag. A null package clears the selection. Android 10 and later also accept a Lockdown allowlist. A null allowlist supplies no exceptions.

| Android API | Manager | Android permission |
| --- | --- | --- |
| 28 | `ConnectivityManager` | `CONNECTIVITY_INTERNAL` |
| 29–30 | `ConnectivityManager` | `CONTROL_ALWAYS_ON_VPN` |
| 31+ | `VpnManager` | `CONTROL_ALWAYS_ON_VPN` |

`getAlwaysOnVpnPackageForUser(userId)` reads the active selection. From API 29, `isVpnLockdownEnabled(userId)` reads the active Lockdown state. Android 9 stores the applied policy in `always_on_vpn_app` and `always_on_vpn_lockdown`. The VPN controller loads those settings when it is created. Writing the keys through Settings Provider alone leaves the running controller unchanged. OEM permission and service policy can restrict the live methods. [Android 9 manager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/net/ConnectivityManager.java#L913-L935) · [Android 9 VPN controller](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/connectivity/Vpn.java) · [Android 10 manager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-10.0.0_r1/core/java/android/net/ConnectivityManager.java#L988-L1027) · [Android 12 manager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-12.0.0_r1/core/java/android/net/VpnManager.java#L298-L335)
