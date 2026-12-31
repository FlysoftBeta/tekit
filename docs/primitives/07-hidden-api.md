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
| `android.content.pm.IPackageManager` | `getPackageUid` / `getPackageInfo`（int 与 long flags 两版）、`deletePackageVersioned(versionedPackage, observer, userId, flags)`、`installExistingPackageAsUser`（API 28 四参、API 29+ 五参带权限列表）、`setApplicationEnabledSetting`（5 参，末位 `callingPackage`）、`getApplicationEnabledSetting`、`setComponentEnabledSetting`（4 参与 5 参）、`getComponentEnabledSetting`、`getPackageInstaller` + `Stub` |
| `android.content.pm.IPackageInstaller` | `createSession(params, installerPackageName, userId)`, `openSession(sessionId)`, `abandonSession(sessionId)`, and `Stub` |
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
`UiAutomation.connect/getServiceInfo/setServiceInfo/injectInputEvent` 等。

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
bridge 交来的（[10](10-bridge.md)）；`activity` 与 settings provider 可以自己取。`tekit-adb`
（uid 2000）可以直接取 `package` 和 `activity`。

## 7.3 按 SDK 选签名

同一个 binder 方法在不同版本上参数不同，桩里两版都声明，调用处切换：

```kotlin
val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    packageManager.getPackageUid(pkg, 0L, USER_ID)        // 13 起 flags 是 long
} else {
    packageManager.getPackageUid(pkg, 0, USER_ID)
}

if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
    packageManager.setComponentEnabledSetting(name, state, 0, USER_ID, "android")
} else {
    packageManager.setComponentEnabledSetting(name, state, 0, USER_ID)
}

if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    am.getContentProviderExternal(authority, USER_ID, token, "android")   // 31 起多一个 attribution tag
} else {
    am.getContentProviderExternal(authority, USER_ID, token)
}

if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    am.removeContentProviderExternalAsUser(authority, token, USER_ID)
} else {
    am.removeContentProviderExternal(authority, token)
}
```

应用级 enabled 设置没有版本分支：设备上只有 5 参形式（末位 `callingPackage`），4 参形式是 Android 13
及以下的**组件**签名，不能用在应用级；组件签名从 Android 14 起多出 `callingPackage`：

```kotlin
packageManager.setApplicationEnabledSetting(pkg, state, 0, USER_ID, "android")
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

wm.setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, USER_ID)
wm.clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, USER_ID)   // 回到“无 override”
```

目标等于面板值时用 `clear…` 而不是 `setForced…(initial)`，设备才回到无 override 的状态。tekit 的
试改/确认/超时回滚流程见 [architecture](../architecture.md) 与 [contracts](../contracts.md#method-table)
里的 `display.*` 方法。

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
