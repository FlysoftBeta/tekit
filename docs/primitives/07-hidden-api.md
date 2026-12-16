# 7. hidden API

`android.jar` 里没有的类/方法（system API、@hide binder 接口）只能通过反射或自建编译桩访问。
编译桩只声明签名，方法体与显式构造器抛 `RuntimeException("Stub!")`；运行期 bootclasspath 上的
真实类优先，桩不会被加载。参数表必须与设备上的 binder 完全一致（类型、顺序、个数），否则运行时
`NoSuchMethodError`。纯反射调用不需要建桩。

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

`Stub` 写成 `abstract class Stub extends Binder implements X`，构造器、`asInterface`（以及需要时的
`asBinder`）都抛 `Stub!`：编译期只需要它能被继承和调用，运行时用的是真类。进程自己实现的回调
（`IIntentSender.Stub`、`IPackageDeleteObserver2.Stub`）继承的也是运行时的真 Stub。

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

`ServiceManager.getService` 受调用进程 SELinux 域的 `service_manager find` 约束：
`sprd_engineermode_app` 域找不到 `package`、`window`、`activity_task`、`usagestats`，这些 binder 只能
由能访问的进程交来（[10](10-bridge.md)）；`device_policy` 也不在 `sprd_engineermode_app` 域的 find
名单里，profile owner 查询走能访问该服务的进程（[7.7](#77-用户与-managed-profile)）；`activity`、
settings provider 与 system Context 的 `UserManager` 可以自己用。shell 域可以直接取 `package` 和 `activity`。

## 7.3 按 SDK 选签名

同一个 binder 方法在不同版本上参数不同，桩里两版都声明，调用处切换。片段里的 `userId` 是本次
调用的目标用户参数，与调用者 uid 独立。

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

应用级 enabled 设置没有版本分支：设备上只有 5 参形式（末位 `callingPackage`），4 参形式是 Android 13
及以下的**组件**签名，不能用在应用级；组件签名从 Android 14 起多出 `callingPackage`：

```kotlin
packageManager.setApplicationEnabledSetting(pkg, state, 0, userId, "android")
```

`IContentProvider.call` 在 API 31+ 用 `AttributionSource` 重载（按第一个参数类型名反射挑选）；更早
版本先试 5 参 `(callingPackage, authority, …)`，`NoSuchMethodError` 时退回 4 参。

任务列表：Android 9 在 `IActivityManager` 上，10+ 在 `IActivityTaskManager`（服务名
`activity_task`）上，方法同名同参数，按 SDK 选服务。

## 7.4 隐藏构造 / 隐藏字段（反射）

公开类型的隐藏构造是常见需求：包一层 binder，行为才符合当前版本。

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

`IWindowManager` 上就是 `wm density` 那几个调用：

```kotlin
val initial = wm.getInitialDisplayDensity(Display.DEFAULT_DISPLAY)   // 面板值；部分 OEM 会抛
val current = wm.getBaseDisplayDensity(Display.DEFAULT_DISPLAY)      // 当前生效值（含 override）

wm.setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, userId)
wm.clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, userId)   // 回到“无 override”
```

- `setForcedDisplayDensityForUser` / `clearForcedDisplayDensityForUser` 要求
  `android.permission.WRITE_SECURE_SETTINGS`；uid 1000 的 system appId 在 AOSP 权限检查中放行，
  OEM 仍可能追加校验。只接受 `Display.DEFAULT_DISPLAY`，其他 display 抛 `IllegalArgumentException`。
- 立即生效要求目标 `userId` 等于当前前台用户：相等时修改当前 display 的 forced density；不相等时
  只写该用户的 `Settings.Secure.display_density_forced`，等该用户成为当前用户才应用。`clear` 同理，
  只有当前用户才会立即恢复初始密度。因此调用成功不等于显示已改变，要看目标用户是否为当前用户。
- `getInitialDisplayDensity` / `getBaseDisplayDensity` 通过 `displayContent.hasAccess(callingUid)` 读取；
  默认 display 的 access 通常对普通调用放开，但部分 OEM 的 `getInitialDisplayDensity` 会抛错或返回
  非正值，所以回退到 `getBaseDisplayDensity`。
- 目标等于面板值时用 `clear…` 而不是 `setForced…(initial)`，设备才回到无 override 的状态。
- OEM 是否追加权限/SELinux 检查、显示是否回滚需真机确认。

## 7.6 反射约定

- 能直接按桩签名调用的，不用反射；需要按运行时类型选重载、或桩里没有的隐藏成员，才用反射。
  公开成员按签名 `getMethod` / `getConstructor` 取；隐藏成员用 `getDeclared…` 后设
  `isAccessible = true`。
- `InvocationTargetException` 必须 unwrap（`targetException`），否则真正的 `SecurityException` 会被
  包装成普通异常。
- `ReflectiveOperationException` 与 `LinkageError`（含 `NoSuchMethodError`）分开捕获：桩签名与设备
  不符时表现为后者，它是 `Error` 不是 `Exception`。
- 反射结果强转前判 null，`as? Type ?: throw`。

## 7.7 用户与 managed profile

profile 管理用 system Context 的 `UserManager`；Android 9 的 profile 方法不在公开 SDK，按运行时
签名反射：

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

- 有的构建只有一参 `getProfiles(int)`；它同样返回启用和禁用的 profile。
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
- `UserInfo` 是隐藏类，按公开字段 `id`、`flags` 反射读取。`flags` 里：`FLAG_INITIALIZED = 0x10`、
  `FLAG_MANAGED_PROFILE = 0x20`、`FLAG_DISABLED = 0x40`、`FLAG_QUIET_MODE = 0x80`；`enabled` 是
  `FLAG_DISABLED` 为 0。
- 启动用户走隐藏的 `IActivityManager.startUserInBackground(int)`，返回 boolean；managed profile
  只在后台启动，不切到前台。`isUserRunning(UserHandle)`、`isUserUnlocked(UserHandle)` 是公开方法，但
  `UserHandle.of(int)` 是隐藏的，用 `UserHandle.getUserHandleForUid(userId * 100000)` 取句柄。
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
