# 7. hidden API

公开 `android.jar` 未声明的 system API 与 `@hide` Binder 接口可用编译桩声明，也可按运行时签名反射。
编译桩的方法体与显式构造器抛 `RuntimeException("Stub!")`，设备在运行时提供 bootclasspath
上的实际类型。直接调用要求参数类型、顺序和数量与设备一致，签名不匹配可引发 `NoSuchMethodError`。

## 7.1 桩清单

| 桩 | 声明的成员 |
| --- | --- |
| `android.os.ServiceManager` | `getService(String)` |
| `android.os.SystemProperties` | `get(String)`、`get(String,String)`、`set(String,String)` |
| `android.app.IActivityManager` | `getContentProviderExternal(name,userId,token)` 与带 `tag` 的 4 参版、`removeContentProviderExternal(name,token)`、`removeContentProviderExternalAsUser(name,token,userId)`、`getRunningAppProcesses`、`killApplicationProcess(processName,uid)`、`killUid(appId,userId,reason)`、`getRecentTasks(maxNum,flags,userId)`、`startActivityFromRecents(taskId,options)`、`removeTask(taskId)`、`startUserInBackground(userId)` + `Stub` |
| `android.app.IActivityTaskManager` | `getRecentTasks`、`startActivityFromRecents`、`removeTask`（与上同参数）+ `Stub` |
| `android.app.ContentProviderHolder` | `info`、`provider` 字段 |
| `android.content.IContentProvider` | `call` 三个重载：`(callingPackage, method, arg, extras)`、`(callingPackage, authority, method, arg, extras)`、`(AttributionSource, authority, method, arg, extras)` |
| `android.content.IIntentSender` | `send(code, intent, resolvedType, whitelistToken, finishedReceiver, requiredPermission, options)` + `Stub` |
| `android.content.IIntentReceiver` | 仅作参数类型，空接口 |
| `android.content.pm.IPackageManager` | `getPackageUid` / `getPackageInfo`（int 与 long flags 两版）、`getInstalledPackages(flags, userId)`、`hasSystemFeature(name, version)`、`deletePackageVersioned(versionedPackage, observer, userId, flags)`、`setApplicationEnabledSetting`（5 参，末位 `callingPackage`）、`getApplicationEnabledSetting`、`setComponentEnabledSetting`（4 参与 5 参）、`getComponentEnabledSetting`、`getPackageInstaller` + `Stub` |
| `android.content.pm.IPackageInstaller` | `createSession(params, installerPackageName, userId)`、`openSession(sessionId)` + `Stub` |
| `android.content.pm.IPackageInstallerSession` | 只要类型（包进公开 `PackageInstaller.Session`） |
| `android.content.pm.IPackageDeleteObserver2` | `onUserActionRequired`、`onPackageDeleted` + `Stub` |
| `android.content.pm.ParceledListSlice<T>` | `getList()` |
| `android.view.IWindowManager` | `getBaseDisplayDensity`、`getInitialDisplayDensity`、`setForcedDisplayDensityForUser`、`clearForcedDisplayDensityForUser` + `Stub` |
| `android.app.usage.IUsageStatsManager` | `queryEventsForUser(beginTime, endTime, userId, callingPackage)` + `Stub` |
| `android.app.UiAutomation` | `getRootInActiveWindow`、`performGlobalAction` |

`Stub` 的声明形状是 `abstract class Stub extends Binder implements X`。构造器、`asInterface`
以及桩中声明的 `asBinder` 都抛 `Stub!`。回调类型 `IIntentSender.Stub` 和
`IPackageDeleteObserver2.Stub` 在设备上由实际框架类提供。

桩里没有的隐藏方法直接反射：`getTaskSnapshot(int, boolean)`、`AppOpsManager.setMode`、
`UiAutomation.connect/getServiceInfo/setServiceInfo/injectInputEvent`、`DevicePolicyManager.getProfileOwnerAsUser(int)`、
`UserManager` 的 profile 方法（[7.7](#77-用户与-managed-profile)）等。

## 7.2 拿服务

```kotlin
fun activityManager(): IActivityManager =
    IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw IllegalStateException("activity manager unavailable")

// shell 域可以自己 find package
fun packageManager(): IPackageManager =
    IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        ?: throw IllegalStateException("package manager unavailable")

// 不能 find package/window 的域，用调用方交来的 binder
val windowManager = IWindowManager.Stub.asInterface(reply.getBinder("windowManager"))
```

`ServiceManager.getService` 按调用进程的 SELinux 域检查 `service_manager find`。
参考策略中 `sprd_engineermode_app` 能查找 `activity`，可用 settings provider 及 system Context 的
`UserManager`，但无法查找 `package`、`window`、`activity_task`、`usagestats` 和 `device_policy`。
`shell` 可直接查找 `package` 和 `activity`。查找服务与通过 Binder 引用调用服务各有权限检查，见
[Binder 桥](10-bridge.md)和 [ACL](12-acl.md)。

## 7.3 按 SDK 选签名

同一 Binder 方法可随 Android 版本更换签名。桩可声明多个重载，调用处按设备 SDK 选择。
`userId` 指定目标用户，与调用者 uid 独立。

```kotlin
val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    packageManager.getPackageUid(pkg, 0L, userId)        // 13 起 flags 是 long
} else {
    packageManager.getPackageUid(pkg, 0, userId)
}

if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
    packageManager.setComponentEnabledSetting(name, state, 0, userId, "android")
} else {
    packageManager.setComponentEnabledSetting(name, state, 0, userId)
}

if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    am.getContentProviderExternal(authority, userId, token, "android")   // 31 起多一个 attribution tag
} else {
    am.getContentProviderExternal(authority, userId, token)
}

if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    am.removeContentProviderExternalAsUser(authority, token, userId)
} else {
    am.removeContentProviderExternal(authority, token)
}
```

应用级 enabled 设置始终使用末位为 `callingPackage` 的五参签名。组件级设置在 Android 13 及以下
使用四参签名，在 Android 14 起使用五参签名。

```kotlin
packageManager.setApplicationEnabledSetting(pkg, state, 0, userId, "android")
```

`IContentProvider.call` 在 API 31+ 用 `AttributionSource` 重载（按第一个参数类型名反射挑选）；更早
版本先试 5 参 `(callingPackage, authority, …)`，`NoSuchMethodError` 时退回 4 参。

任务列表：Android 9 在 `IActivityManager` 上，10+ 在 `IActivityTaskManager`（服务名
`activity_task`）上，方法同名同参数，按 SDK 选服务。

## 7.4 隐藏构造 / 隐藏字段（反射）

公开 SDK 类型可能以隐藏构造器封装 Binder 接口。构造器的参数类型以设备上的实际签名为准。

```kotlin
// PackageInstaller.Session(IPackageInstallerSession)
val session = PackageInstaller.Session::class.java
    .getDeclaredConstructor(IPackageInstallerSession::class.java)
    .apply { isAccessible = true }
    .newInstance(raw) as PackageInstaller.Session

// IntentSender(IIntentSender)
val sender = IntentSender::class.java
    .getDeclaredConstructor(IIntentSender::class.java)
    .apply { isAccessible = true }
    .newInstance(stub) as IntentSender

// SessionParams.installFlags（隐藏字段）：INSTALL_REPLACE_EXISTING 0x2 | INSTALL_ALLOW_DOWNGRADE 0x80
val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
field.setInt(params, field.getInt(params) or 0x2 or 0x80)

// AttributionSource.Builder(uid).setPackageName(pkg).build()
val builder = Class.forName("android.content.AttributionSource\$Builder")
    .getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
```

`IPackageManager` 在普通 App 里通过 `ActivityThread.getPackageManager()` 反射获取，
`IPackageInstaller` 通过它的 `getPackageInstaller()` 获取；两者取 `asBinder()` 用于跨进程传递。
`UiAutomation` 的隐藏构造与 `FLAG_REPORT_VIEW_IDS` 见 [06 §6.6](06-engineer-mode.md#66-节点适配与-uiautomation)。

## 7.5 显示密度

`IWindowManager` 提供显示密度的初始值、当前值、指定用户的覆盖值设置与清除操作。

```kotlin
val initial = wm.getInitialDisplayDensity(Display.DEFAULT_DISPLAY)   // 面板值；部分 OEM 会抛
val current = wm.getBaseDisplayDensity(Display.DEFAULT_DISPLAY)      // 当前生效值（含 override）

wm.setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, userId)
wm.clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, userId)   // 回到“无 override”
```

- 修改和清除覆盖值要求 `android.permission.WRITE_SECURE_SETTINGS`。AOSP 权限检查允许 system appId
  调用，OEM 可能追加检查。两个接口仅接受 `Display.DEFAULT_DISPLAY`，其他显示 ID 引发
  `IllegalArgumentException`。
- 设置覆盖值时，前台用户的当前显示密度立即更新，后台用户只更新自己的
  `Settings.Secure.display_density_forced`，切到该用户后才应用。清除遵循相同的用户边界。
- 读取初始和当前密度通过 `displayContent.hasAccess(callingUid)` 检查。部分 OEM 的
  `getInitialDisplayDensity` 会抛异常或返回非正值，此时可读取 `getBaseDisplayDensity`。
- 清除接口恢复无覆盖值状态，设置接口始终写入密度覆盖值，即使参数等于面板值。
- 设备实际的 OEM 权限、SELinux 检查和密度恢复行为需分别验证。

## 7.6 反射约定

- Java 可见性为 public 的成员用 `getMethod` 或 `getConstructor`。需要访问类内声明的非公开成员时，
  用 `getDeclared…` 获取并设置 `isAccessible = true`。
- 从 `InvocationTargetException.targetException` 取得设备 API 实际抛出的异常，包括 `SecurityException`。
- 反射异常是 `ReflectiveOperationException`，签名链接失败可表现为 `LinkageError`，例如 `NoSuchMethodError`。
- 反射返回值按预期类型做可空转换，例如 `as? Type ?: throw`。

## 7.7 用户与 managed profile

在 Android 9 上，system Context 的 `UserManager` 提供隐藏的 profile 方法，按设备上的签名反射调用。

```kotlin
// Android 9 的隐藏方法
val getProfiles = manager.javaClass.getMethod(
    "getProfiles", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
)
val profiles = getProfiles.invoke(manager, parentUserId, false) // false: 含禁用 profile

val create = manager.javaClass.getMethod(
    "createProfileForUserEvenWhenDisallowed",
    String::class.java,
    Int::class.javaPrimitiveType,
    Int::class.javaPrimitiveType,
    Array<String>::class.java,
)
val created = create.invoke(manager, name, 0x20, parentUserId, disallowedPackages) // UserInfo?，null 无原因

val canAdd = manager.javaClass.getMethod(
    "canAddMoreManagedProfiles",
    Int::class.javaPrimitiveType,
    Boolean::class.javaPrimitiveType,
).invoke(manager, parentUserId, false) as Boolean

val remove = manager.javaClass.getMethod(
    "removeUserEvenWhenDisallowed", Int::class.javaPrimitiveType,
)
val removed = remove.invoke(manager, userId) as Boolean
```

- 部分构建提供一参 `getProfiles(int)`，返回启用及禁用的 profile。
- `createProfileForUserEvenWhenDisallowed(name, flags, parentUserId, disallowedPackages)` 返回
  `UserInfo` 或 null（没有失败原因）；`FLAG_MANAGED_PROFILE = 0x20`。它不设 profile owner，也不启动
  新 profile。
- `removeUserEvenWhenDisallowed(int)` 是 Android 9 的隐藏方法：UserManagerService 端要求
  `MANAGE_USERS` 或 `CREATE_USERS`，uid 1000 的 system appId 在 `checkComponentPermission` 中直接放行，
  system uid 可调用；它**绕过** `DISALLOW_REMOVE_USER` / `DISALLOW_REMOVE_MANAGED_PROFILE`。
  返回 `false` 的情况至少包括：目标是 user 0、是当前用户、用户不存在、正在删除中；不能把 `false`
  一概当“失败原因未知”。删除是异步的：服务先把用户标记为 disabled/removing，`stopUser` 的回调
  完成后才 `finishRemoveUser`/`removeUserState`；调用后立即 `getProfiles` 可能仍看到这个禁用用户，
  调用方要等待用户列表变化。OEM 可能不暴露该方法：反射 `getMethod("removeUserEvenWhenDisallowed", int)`
  缺失时按“不可用”处理，不要假成功。真机时序与 OEM 可用性未验证。
- 隐藏类 `UserInfo` 的 `id` 和 `flags` 是可反射读取的公开字段。`FLAG_INITIALIZED = 0x10`、
  `FLAG_MANAGED_PROFILE = 0x20`、`FLAG_DISABLED = 0x40`、`FLAG_QUIET_MODE = 0x80`。
  `FLAG_DISABLED` 位未设置时表示已启用。
- `IActivityManager.startUserInBackground(int)` 启动后台用户并返回 boolean。公开的
  `isUserRunning(UserHandle)` 和 `isUserUnlocked(UserHandle)` 可查询启动与解锁状态。
  可通过 `UserHandle.getUserHandleForUid(userId * 100000)` 得到用户句柄，`UserHandle.of(int)` 属于隐藏 API。
- 包的枚举和 `FEATURE_MANAGED_USERS` 查询走 `IPackageManager`：Android 9 的
  `getInstalledPackages(int flags, int userId)` 返回 `ParceledListSlice`，flag 可用
  `MATCH_ANY_USER = 0x00400000`、`MATCH_UNINSTALLED_PACKAGES = 0x00002000`；`hasSystemFeature(name, version)`
  的 version 传 0（`FEATURE_MANAGED_USERS` 也走这个方法）。系统包按 `ApplicationInfo.FLAG_SYSTEM`
  判断，带 `FLAG_UPDATED_SYSTEM_APP` 的包同时带 `FLAG_SYSTEM`。
- profile owner 用隐藏的 `DevicePolicyManager.getProfileOwnerAsUser(int)` 查询；它在没有 owner 和
  DPM 的服务 binder 不可用时都返回 null，所以查询前先检查 `ServiceManager.getService("device_policy")`。
  参考策略 c6 里 `sprd_engineermode_app` 没有 `device_policy_service` 的 `service_manager find`，
  本地 DPM 查询不能依赖这条授权；AOSP 把 `device_policy_service` 归入 `app_api_service`，
  `untrusted_app_all` 有 `app_api_service` 的 find，App 侧查询仍依赖其隐藏 API 反射可用。任一层失败
  都得到 owner 未知，不能当成无 owner。

## 7.8 DPC 工作资料注册

- `PackageManager.hasSystemFeature(FEATURE_MANAGED_USERS)` 查询设备是否支持托管用户。`DevicePolicyManager.isProvisioningAllowed(ACTION_PROVISION_MANAGED_PROFILE)` 查询当前调用方能否按系统政策发起工作资料注册。实际注册由系统 Activity 与用户确认流程执行。[Android DevicePolicyManager](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#ACTION_PROVISION_MANAGED_PROFILE)
- `Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)` 可通过 `EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME` 指定调用方同包的 `DeviceAdminReceiver` 组件，值为 `ComponentName`。注册 Activity 返回 `RESULT_OK` 表示同步部分成功，完整注册结果由系统回调确认。[Android 工作资料注册](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#ACTION_PROVISION_MANAGED_PROFILE)
- 系统在工作资料中向 DPC 发送 `ACTION_PROFILE_PROVISIONING_COMPLETE`，由 `DeviceAdminReceiver.onProfileProvisioningComplete(Context, Intent)` 接收。DPC 完成初始化后，用 `DevicePolicyManager.setProfileEnabled(admin)` 启用当前工作资料。[Android Enterprise DPC 指南](https://developer.android.com/work/dpc/build-dpc#finish-enabling-the-work-profile)
