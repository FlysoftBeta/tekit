# 7. hidden API

`android.jar` 里没有的类/方法（system API、@hide binder 接口）有三条路：反射字符串、自建编译桩、
或两者混用。tekit 用**桩 + 反射**：

- 编译期：`hidden-api` module 在 `android.*` 下声明空桩（Java 允许往 `android.*` 放类），只写签名，
  方法体与显式构造器抛 `throw new RuntimeException("Stub!")`；没有声明构造器的桩类只有编译器生成
  的隐式构造器。`daemon` 与 `adb` 以 `compileOnly` 依赖它。
- 运行期：bootclasspath 上的真实类优先，桩永远不会被加载执行；`IActivityManager.Stub.asInterface(…)`
  调的是真实 Stub。
- 参数表必须与设备上的 binder 完全一致（类型、顺序、个数），否则运行时 `NoSuchMethodError`。
- App 与 `activation` 不依赖 `hidden-api`：App 用反射取系统服务 binder 交给 daemon
  （[10](10-bridge.md)），`activation` 用反射构造 `UiAutomation`（[7.4](#74-隐藏构造--隐藏字段反射)）。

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
`asBinder`）都抛 `Stub!`：编译期只需要它能被继承和调用，运行时用的是真类。daemon 自己实现的
回调（`IIntentSender.Stub`、`IPackageDeleteObserver2.Stub`）继承的也是运行时的真 Stub。

桩里没有的隐藏方法直接反射：`getTaskSnapshot(int, boolean)`、`AppOpsManager.setMode`、
`UiAutomation.connect/getServiceInfo/setServiceInfo/injectInputEvent`、`DevicePolicyManager.getProfileOwnerAsUser(int)`、
`UserManager` 的 profile 方法（[7.7](#77-用户与-managed-profile)）等。

## 7.2 拿服务

```kotlin
fun activityManager(): IActivityManager =
    IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "activity manager unavailable")

// tekit-adb（shell 域）可以自己 find package
fun packageManager(): IPackageManager =
    IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "package manager unavailable")

// tekit-daemon 只能包装 App 交来的 binder
val windowManager = IWindowManager.Stub.asInterface(reply.getBinder("windowManager"))
```

`ServiceManager.getService` 受调用进程 SELinux 域的 `service_manager find` 约束：`tekit-daemon` 的
vendor 域找不到 `package`、`window`、`activity_task`、`usagestats`，这些 binder 只能用 App 经
bridge 交来的（[10](10-bridge.md)）；`device_policy` 也不在 daemon 域的 find 名单里，profile
owner 查询走 App 的 DPM fallback（[7.7](#77-用户与-managed-profile)）；`activity`、settings provider
与 system Context 的 `UserManager` 可以自己用。`tekit-adb`（uid 2000）可以直接取 `package` 和 `activity`。

## 7.3 按 SDK 选签名

同一个 binder 方法在不同版本上参数不同，桩里两版都声明，调用处切换。下面片段里的 `userId` 是
本次调用的目标用户，不是全局常量：daemon 的包、provider、任务、usage 与密度调用传 daemon 的目标
用户；MDM provider、主用户安装/卸载传主用户 0；bootstrap 对主用户用 0，对 managed profile 用
marker 指定的 user id。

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

// UiAutomation(Looper, IUiAutomationConnection[, int flags])
val connection = Class.forName("android.app.UiAutomationConnection")
    .getDeclaredConstructor().apply { isAccessible = true }.newInstance()
```

`UiAutomation` 的隐藏构造有 2 参与 3 参（多一个 `flags`）两种形状，先找 2 参再退回 3 参；构造后
反射调 `connect()`，再用 `getServiceInfo` / `setServiceInfo` 打开 `FLAG_REPORT_VIEW_IDS`，否则节点
没有 view id。它要求进程已 `Looper.prepareMainLooper()`，且所有调用在同一线程。

App 侧用 `ActivityThread.getPackageManager()` 和 `IPackageManager.getPackageInstaller()` 拿两个
binder；两者都不在公开 SDK 里，按方法名反射，拿到后 `asBinder()` 放进 bridge reply。

## 7.5 显示密度

`IWindowManager` 上就是 `wm density` 那几个调用：

```kotlin
val initial = wm.getInitialDisplayDensity(Display.DEFAULT_DISPLAY)   // 面板值；部分 OEM 会抛
val current = wm.getBaseDisplayDensity(Display.DEFAULT_DISPLAY)      // 当前生效值（含 override）

wm.setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, userId)
wm.clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, userId)   // 回到“无 override”
```

目标等于面板值时用 `clear…` 而不是 `setForced…(initial)`，设备才回到无 override 的状态。tekit 的
试改/确认/超时回滚流程见 [architecture](../architecture.md#display-density) 与
[contracts](../contracts.md#method-table) 里的 `display.*` 方法。daemon 的 `display.*` 按 daemon
target 选择 userId：target=main 用 target，其他 target 用主用户（0）；两个 display 都通过 primary
session 的 `windowManager` binder 调用。真机主用户 display 的密度修改未验证（OEM 权限、SELinux、
回滚、双 display close）。

## 7.6 反射约定

daemon 与 adb 的反射边界按以下约定：

- 能直接按 `hidden-api` 桩签名调用的，不用反射；需要按运行时类型选重载、或桩里没有的隐藏成员，
  才用反射。公开成员按签名 `getMethod` / `getConstructor` 取；隐藏成员用 `getDeclared…` 后设
  `isAccessible = true`。
- `InvocationTargetException` 必须 unwrap（`targetException`），否则真正的 `SecurityException` 会被
  吞成 INTERNAL。
- `ReflectiveOperationException` 与 `LinkageError`（含 `NoSuchMethodError`）分开捕获：桩签名与设备
  不符时表现为后者，它是 `Error` 不是 `Exception`。
- 反射结果强转前判 null，`as? Type ?: throw`。
- 每个边界只转换一次错误；反射层抛出的 `RpcException` 原样上抛，不另包一层。

## 7.7 用户与 managed profile

profile 管理（daemon 的运行期 profile 方法与首次 bootstrap 的 `ProfileSetupMain`）用 system Context
的 `UserManager`；c6 的 `sprd_engineermode_app` 有 `user_service` 的 find。Android 9 的 profile 方法
不在公开 SDK，按运行时签名反射：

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
```

- App 的运行时角色解析用公开的 `UserManager.getUserProfiles()` 读取当前用户的 profile 列表（包含
  当前用户）并取列表大小；查询抛错按失败处理。该公开方法不需要反射，daemon 的 profile 管理仍用
  上面的隐藏方法。
- 有的构建只有一参 `getProfiles(int)`；它同样返回启用和禁用的 profile。
- `createProfileForUserEvenWhenDisallowed(name, flags, parentUserId, disallowedPackages)` 返回
  `UserInfo` 或 null（没有失败原因）；`FLAG_MANAGED_PROFILE = 0x20`。它不设 profile owner，也不启动
  新 profile。
- `UserInfo` 是隐藏类，按公开字段 `id`、`flags` 反射读取。`flags` 里：`FLAG_INITIALIZED = 0x10`、
  `FLAG_MANAGED_PROFILE = 0x20`、`FLAG_DISABLED = 0x40`、`FLAG_QUIET_MODE = 0x80`；`enabled` 是
  `FLAG_DISABLED` 为 0。
- 启动用户走隐藏的 `IActivityManager.startUserInBackground(int)`，返回 boolean；managed profile
  只在后台启动，不切到前台。`isUserRunning(UserHandle)`、`isUserUnlocked(UserHandle)` 是公开方法，但
  `UserHandle.of(int)` 是隐藏的，用 `UserHandle.getUserHandleForUid(userId * 100000)` 取句柄。
- daemon 的包的枚举和 `FEATURE_MANAGED_USERS` 查询走 App 经 bridge 交来的 `IPackageManager`：
  Android 9 的 `getInstalledPackages(int flags, int userId)` 返回 `ParceledListSlice`，flag 可用
  `MATCH_ANY_USER = 0x00400000`、`MATCH_UNINSTALLED_PACKAGES = 0x00002000`；`hasSystemFeature(name, version)`
  的 version 传 0（`FEATURE_MANAGED_USERS` 也走这个方法）。系统包按 `ApplicationInfo.FLAG_SYSTEM`
  判断，带 `FLAG_UPDATED_SYSTEM_APP` 的包同时带 `FLAG_SYSTEM`；保留集和过滤规则见
  [architecture](../architecture.md#managed-profile)。bootstrap 的主用户系统包用 shell 的 system
  Context `PackageManager` 枚举，managed App 的 package info 用 shell 直接取的 hidden
  `IPackageManager.getPackageInfo(package, 0, userId)`。
- profile owner 用隐藏的 `DevicePolicyManager.getProfileOwnerAsUser(int)` 查询；它在没有 owner 和
  DPM 的服务 binder 不可用时都返回 null，所以查询前先检查 `ServiceManager.getService("device_policy")`。
  参考策略 c6 里 `sprd_engineermode_app` 没有 `device_policy_service` 的 `service_manager find`，
  daemon 的本地 DPM 查询不能依赖这条授权；AOSP 把 `device_policy_service` 归入 `app_api_service`，
  `untrusted_app_all` 有 `app_api_service` 的 find，App 的 DPM fallback 仍依赖其隐藏 API 反射可用。
  任一层失败都得到 owner 未知，不能当成无 owner。首次 bootstrap 的 `ProfileSetupMain` 使用
  `Settings.Global` marker，不设置也不查询 profile owner。
