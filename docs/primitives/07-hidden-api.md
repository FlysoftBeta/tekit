# 7. hidden API

公开 `android.jar` 未声明的 system API 与 `@hide` Binder 接口可用编译桩声明，也可按运行时签名反射。
编译桩的方法体与显式构造器抛 `RuntimeException("Stub!")`，设备在运行时提供 bootclasspath
上的实际类型。直接调用要求参数类型、顺序和数量与设备一致，签名不匹配可引发 `NoSuchMethodError`。

## 7.1 桩清单

| 桩 | 声明的成员 |
| --- | --- |
| `android.os.ServiceManager` | `getService(String)` |
| `android.os.SystemProperties` | `get(String)`、`get(String,String)`、`set(String,String)` |
| `android.app.IActivityManager` | `getContentProviderExternal(name,userId,token)` 与带 `tag` 的 4 参版、`removeContentProviderExternal(name,token)`、`removeContentProviderExternalAsUser(name,token,userId)`、`getRunningAppProcesses`、`killApplicationProcess(processName,uid)`、`killUid(appId,userId,reason)`、`getRecentTasks(maxNum,flags,userId)`、`startActivityFromRecents(taskId,options)`、[`startActivityAsUser`](09-system-context.md#android-9-的-adb-shell-调用)、`removeTask(taskId)`、`startUserInBackground(userId)` + `Stub` |
| `android.app.IApplicationThread`、`android.app.ProfilerInfo` | `startActivityAsUser` 的调用线程和性能分析参数类型 |
| `android.app.IActivityTaskManager` | `getRecentTasks`、`startActivityFromRecents`、`removeTask`（与上同参数）+ `Stub` |
| `android.app.ContentProviderHolder` | `info`、`provider` 字段 |
| `android.content.IContentProvider` | `call` 三个重载：`(callingPackage, method, arg, extras)`、`(callingPackage, authority, method, arg, extras)`、`(AttributionSource, authority, method, arg, extras)` |
| `android.content.IIntentSender` | `send(code, intent, resolvedType, whitelistToken, finishedReceiver, requiredPermission, options)` + `Stub` |
| `android.content.IIntentReceiver` | 仅作参数类型，空接口 |
| `android.content.pm.IPackageManager` | `getPackageUid` and `getPackageInfo` with `int` or `long` flags, `getInstalledPackages(flags, userId)`, `hasSystemFeature(name, version)`, `deletePackageVersioned(versionedPackage, observer, userId, flags)`, `setApplicationEnabledSetting` (five arguments ending in `callingPackage`), `getApplicationEnabledSetting`, `setComponentEnabledSetting` (four or five arguments), `getComponentEnabledSetting`, `getPackageInstaller`, [`installExistingPackageAsUser(packageName, userId, installFlags, installReason)`](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/core/java/android/content/pm/IPackageManager.aidl#L525-L526) and `Stub` |
| `android.content.pm.IPackageInstaller` | `createSession(params, installerPackageName, userId)`, `openSession(sessionId)`, `abandonSession(sessionId)` and `Stub`. [Android 9 AIDL](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/core/java/android/content/pm/IPackageInstaller.aidl#L27-L35) |
| `android.content.pm.IPackageInstallerSession` | Binder argument to `PackageInstaller.Session` and [`close()`](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-9.0.0_r61/core/java/android/content/pm/IPackageInstallerSession.aidl#L34) |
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
val getProfiles = manager.javaClass.getMethod("getProfiles", Int::class.javaPrimitiveType)
val profiles = getProfiles.invoke(manager, parentUserId)

val remove = manager.javaClass.getMethod(
    "removeUser", Int::class.javaPrimitiveType,
)
val removed = remove.invoke(manager, userId) as Boolean

val getUserInfo = manager.javaClass.getMethod("getUserInfo", Int::class.javaPrimitiveType)
val exists = getUserInfo.invoke(manager, userId) != null
```

- AOSP Android 9 的 `UserManager.getProfiles(int)` 查询整个资料组，包含自身和禁用的资料，过滤正在创建或删除的资料。启用子集由 `UserManager.getEnabledProfiles(int)` 查询。Binder 层对应 `IUserManager.getProfiles(int, boolean enabledOnly)`。跨用户查询资料组要求 `MANAGE_USERS` 或 `CREATE_USERS`。[AOSP UserManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/UserManager.java#L2268-L2315) · [AOSP IUserManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/IUserManager.aidl#L55-L58) · [AOSP UserManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/UserManagerService.java#L656-L736)
- `removeUser(int)` 是 UserManager 的隐藏方法，应用 Android 用户删除限制。布尔返回值表示平台是否接受请求。删除是异步的，用户可处于删除中。
- `getUserInfo(int)` 按用户 ID 返回 `UserInfo` 或 null，可读到 `getProfiles` 省略的删除中用户。删除确认按目标 ID 回读。方法缺失或读失败表示无法确认用户状态。
- 隐藏类 `UserInfo` 的 `id` 和 `flags` 是可反射读取的公开字段。`FLAG_INITIALIZED = 0x10`、
  `FLAG_MANAGED_PROFILE = 0x20`、`FLAG_DISABLED = 0x40`、`FLAG_QUIET_MODE = 0x80`。
  `FLAG_DISABLED` 位未设置时表示已启用。
- 公开的 `isQuietModeEnabled(UserHandle)`、`isUserRunning(UserHandle)` 和 `isUserUnlocked(UserHandle)`
  分别查询安静模式、运行状态和凭据加密存储的解锁状态。资料可供需要该存储的应用运行时，
  资料已启用、安静模式关闭、用户已启动且已解锁。`isUserRunning` 对前台和后台用户均可返回 `true`。
  查询其他资料组的运行或解锁状态要求 `MANAGE_USERS` 或 `INTERACT_ACROSS_USERS`。
  可通过 `UserHandle.getUserHandleForUid(userId * 100000)` 得到用户句柄，`UserHandle.of(int)` 属于隐藏 API。
  [AOSP 运行与解锁查询](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/UserManager.java#L1440-L1544) · [AOSP 安静模式查询](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/UserManager.java#L2440-L2455) · [AOSP UserManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/UserManagerService.java#L1107-L1153)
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

- Android 9 的 `IDevicePolicyManager.getDeviceOwnerComponent(true)` 查询调用用户的 Device Owner。跨用户查询要求 `MANAGE_USERS`。`getActiveAdmins(userId)` 返回活动管理员列表，管理员的激活状态和 Owner 身份是两项独立事实。[AOSP Device Owner 查询](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L6770-L6785)
- Android 9 分别检查新增工作资料和新增普通用户的限制。工作资料注册检查会核验发起包所属的 UID，并判断新增限制是否适用于发起注册的管理者。设置限制的管理者可在系统判定该限制对自己不生效时发起注册。[AOSP 调用身份检查](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L10115-L10136) · [AOSP 工作资料注册条件](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L10214-L10255)

- `PackageManager.hasSystemFeature(FEATURE_MANAGED_USERS)` 查询设备是否支持托管用户。`DevicePolicyManager.isProvisioningAllowed(ACTION_PROVISION_MANAGED_PROFILE)` 返回当前调用包是否可按系统策略发起工作资料注册。Android 系统负责注册、用户确认和 Profile Owner 授权，授权作用于注册的工作资料。[Android DevicePolicyManager](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#ACTION_PROVISION_MANAGED_PROFILE) · [AOSP DevicePolicyManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L10899-L10917)
- `Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)` 可通过 `EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME` 指定调用方同包的 `DeviceAdminReceiver` 组件，值为 `ComponentName`。Activity 返回 `RESULT_OK` 表示同步部分成功。系统在工作资料中向 DPC 发送 `ACTION_PROFILE_PROVISIONING_COMPLETE`，由 `DeviceAdminReceiver.onProfileProvisioningComplete(Context, Intent)` 接收。[AOSP Android 9 注册 Intent](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/app/admin/DevicePolicyManager.java#L160-L208) · [Android Enterprise DPC 指南](https://developer.android.com/work/dpc/build-dpc#finish-enabling-the-work-profile)
- `DevicePolicyManager.isProfileOwnerApp(packageName)` 在指定包是调用用户的 Profile Owner 时返回 `true`。`isAdminActive(admin)` 按调用用户和 `ComponentName` 返回管理员组件是否启用。隐藏的 `isAdminActiveAsUser(admin, userId)` 对其他用户执行同一查询时应用 `INTERACT_ACROSS_USERS_FULL` 权限检查。Android 9 的 DPM 服务不可用时，两类查询返回 `false`。[AOSP 管理员组件查询](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/app/admin/DevicePolicyManager.java#L1806-L1830) · [AOSP Profile Owner 查询](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/app/admin/DevicePolicyManager.java#L5479-L5499) · [AOSP DevicePolicyManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L3739-L3748)
- `DevicePolicyManager.setProfileEnabled(admin)` 返回 `void`。系统检查调用者是当前工作资料的有效 Profile Owner，不满足时抛出 `SecurityException`。资料已启用时该调用直接返回。资料的启用状态可从 `UserInfo.flags` 读回。[AOSP DevicePolicyManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/app/admin/DevicePolicyManager.java#L5437-L5454) · [AOSP DevicePolicyManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L7695-L7724)

## 7.9 工作资料软件包保留策略

AOSP Android 9 的隐藏方法 `UserManager.createProfileForUser(String name, int flags, int parentUserId, String[] disallowedPackages)` 返回新资料的 `UserInfo`，无法创建时返回 `null`。`FLAG_MANAGED_PROFILE` 对应工作资料。系统按 `flags` 检查创建权限，仅设置该位时接受 `MANAGE_USERS` 或 `CREATE_USERS`，并检查调用用户的 `DISALLOW_ADD_MANAGED_PROFILE`、父用户资格和资料数量上限。权限不足时抛出 `SecurityException`。[AOSP UserManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/UserManager.java#L1852-L1888) · [AOSP 创建权限](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/UserManagerService.java#L1883-L1899) · [AOSP 用户创建策略](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/UserManagerService.java#L2558-L2638)

`disallowedPackages` 以包名指定新资料初始安装时排除的系统包。AOSP Android 9 的包服务按资料用户 ID 设置安装位，系统包在排除数组之外时默认安装。该数组的作用范围为初始安装，Profile Owner 的注册由 Android 单独处理。AOSP Android 10 提供相同四参签名，Android 11 的带排除数组重载增加 `String userType`，工作资料类型为 `UserManager.USER_TYPE_PROFILE_MANAGED`。[AOSP Android 9 包服务](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/Settings.java#L4100-L4127) · [AOSP Android 10 UserManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-10.0.0_r1/core/java/android/os/UserManager.java#L2065-L2091) · [AOSP Android 11 UserManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/os/UserManager.java#L2879-L2907)

参考策略的输入是已安装软件包的名称与 `ApplicationInfo.flags`。取 `FLAG_SYSTEM`（`0x00000001`）已置位、包名非空白且不在下列 14 个包的保留集合中的名称，去重后按名称排序，得到 `disallowedPackages` 字符串数组。仅有 `FLAG_UPDATED_SYSTEM_APP`（`0x00000080`）的记录不进入排除数组。[AOSP ApplicationInfo](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/content/pm/ApplicationInfo.java#L139-L194)

```text
android
android.auto_generated_rro__
android.ext.shared
android.ext.services
com.android.providers.settings
com.android.packageinstaller
com.android.webview
com.android.providers.media
com.android.documentsui
com.android.externalstorage
com.android.providers.downloads
com.android.settings
com.android.keychain
com.sprd.engineermode
```

`IPackageManager.getInstalledPackages(0, profileUserId).getList()` 返回目标资料当前已安装且对调用方可见的包，查询受跨用户权限约束。使用 `MATCH_ANY_USER` 或 `MATCH_UNINSTALLED_PACKAGES` 时，结果可包含目标资料未安装的包，返回条目的 `ApplicationInfo.FLAG_INSTALLED` 表示该包在目标资料中的安装状态。[AOSP PackageManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/PackageManagerService.java#L7881-L7927) · [AOSP PackageParser](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/content/pm/PackageParser.java#L7389-L7400)

## 7.10 CPU 唤醒锁

`PowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)` 返回 `WakeLock`。持有锁期间 CPU 保持运行，屏幕可以关闭。调用 `acquire(timeoutMillis)` 获取带超时的锁，调用 `release()` 可提前释放，两者均返回 `void`。获取和释放要求 `android.permission.WAKE_LOCK`。用户解锁状态由 [资料状态 API](#77-用户与-managed-profile) 独立报告。[AOSP PowerManager](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/PowerManager.java#L117-L125) · [AOSP WakeLock](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/os/PowerManager.java#L1480-L1559) · [AOSP PowerManagerService](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/power/PowerManagerService.java#L4140-L4185)
