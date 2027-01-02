# 5. 设备状态

Main owns user intent. The daemon reconciles the system settings described here during
[device policy reconciliation](../architecture.md#device-policy-reconciliation).
The [bootstrap helper](../bootstrap.md#device-helper) sets accessibility, the install whitelist
and Main's `activate_vpn` AppOp during installation.

## 5.1 状态与键

| 状态 | 机制 | 值 |
| --- | --- | --- |
| 无障碍服务 | `Settings.Secure.enabled_accessibility_services` + `accessibility_enabled` | 组件用 `:` 连接；后者 `1` |
| ACTIVATE_VPN | AppOps `android:activate_vpn` | 开启时 App `MODE_ALLOWED`、mdmservice `MODE_IGNORED`；restore 两者为 `MODE_DEFAULT` |
| Always-on VPN | `Settings.Secure.always_on_vpn_app` / `always_on_vpn_lockdown` | 开启时 `app.tekit` / `1`；restore 清为 `null` / `null`（仅当前是 tekit 时） |
| 状态栏 VPN 图标 | `Settings.Secure.icon_blacklist` | Comma-separated list with the `vpn` entry while active. Default `rotate,headset`. |
| 助手 | `Settings.Secure.assistant` | `app.tekit/app.tekit.DockActivity` |
| 系统文件管理器 | `IPackageManager.setApplicationEnabledSetting` | `com.android.documentsui`；`ENABLED` / `DEFAULT` |
| VPN 确认框 | `IPackageManager.setComponentEnabledSetting(com.android.vpndialogs/.ConfirmDialog)` | 开启时 `DISABLED`；restore 为 `DEFAULT` |
| ADB | `Settings.Global.adb_enabled` + helper 策略（[02](02-mdmservice.md)） | `1` / `0`；策略 `{3:1,19:1}` |
| 蓝牙 | helper 策略（[02](02-mdmservice.md)） | `{2:1}` |
| 常驻应用 | `Settings.Global.persistent_app_white_list` | 逗号列表 |
| 安装白名单 | `Settings.Global.install_whitelist` | 分号包起来，`;a;b;`（[03](03-install.md)） |

`Settings` 的读写走 [01](01-provider.md) 的 settings provider；daemon 用 `SettingsStore`，bootstrap
用 `ShellSettings`。写 `null` 即“未设置”。

## 5.2 多值 Secure 设置

`AccessibilitySettings` updates the colon-separated service list and preserves other services.
It adds `Endpoints.ACCESSIBILITY_COMPONENT` (`app.tekit/app.tekit.TekitAccessibilityService`),
clears `Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS`, and sets `accessibility_enabled` to `1`.
Release clears the Tekit entries and sets the flag to `0` when the resulting list is empty.

`icon_blacklist` replaces the system default list when set. `SettingsStore` starts from
`rotate,headset` when the key is unset, then adds or removes the `vpn` entry.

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
的 Context 写 AppOps。bootstrap 用 `ShellAppOps.allowVpn` 把 App 的 `android:activate_vpn` 设为
`MODE_ALLOWED`；daemon 找不到重载时抛 `RpcException(INTERNAL, ...)`，bootstrap 抛
`BootstrapFailure`。

## 5.4 组件 / 应用开关

`DISABLED` 停用、`DEFAULT` 还原成清单默认值（不是 `ENABLED`，别把本来停用的组件打开）。

`tekit-daemon` 不调用 `Context.getPackageManager()` 或 `ServiceManager.getService("package")`：
它的 SELinux 域没有 `package_service` 的 `find`。所有包查询和开关都走 App 通过 bridge 交来的
`IPackageManager`（[10](10-bridge.md)）；`Packages` 封装了应用级与组件级的读写。两种签名的 SDK
切换见 [07 §7.3](07-hidden-api.md#73-按-sdk-选签名)：应用级在所有支持版本都是 5 参（带
`callingPackage`），组件级从 Android 14 起多出 `callingPackage`。

An absent package or component can produce `IllegalArgumentException` over Binder.
The DocumentsUI and VPN consent handlers accept that exception and `NOT_FOUND` as an absent
target.

## 5.5 逗号列表：常驻应用

`Settings.Global.persistent_app_white_list` stores a comma-separated list of packages. AMS uses
the list when creating a process record. The hidden `RunningAppProcessInfo.flags` field exposes
`FLAG_PERSISTENT` (`1 shl 1`). A persistent process survives ordinary force-stop and package
replacement, and AMS can restart it using the original APK path.

To replace an APK safely, remove the package from the list and use
`IActivityManager.killUid(appId, userId, reason)` to discard its persistent record while the
original APK still exists. Confirm the rebuilt process is ordinary, or that the old process is
gone, before commit. Restoring the entry affects the next process record.

`SettingsStore` serializes list mutations and policy reconciliation. `ListCodec` trims entries,
drops empty entries, and returns `null` when the value needs no write.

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

If the value does not read back within the deadline, the USB handler reports the failure. The
helper row stays in effect for the next reconciliation pass.

## 5.7 谁负责什么

- Main stores user intent and `notHydrated` in
  [app-state.json](../contracts.md#state-file-app-statejson-version-5) and sends its settings through
  `system.policyV2`.
- `system.permissions` reports accessibility, the VPN AppOp, always-on VPN and lockdown.
- The teardown `SYSTEM` step clears lockdown before clearing the always-on package when it
  belongs to `app.tekit`. It restores the App and mdmservice VPN AppOps to `MODE_DEFAULT` and the
  consent dialog to `DEFAULT`. See [Teardown](../architecture.md#teardown).
