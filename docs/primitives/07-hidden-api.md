# 7. hidden API

`android.jar` 里没有的类/方法（system API、@hide binder 接口）有三条路：反射字符串、自建编译桩、
或两者混用。tekit 的做法是**桩 + 反射**：

- 编译期：`hidden-api` module 在 `android.*` 下声明空桩（Java 允许往 `android.*` 放类），只写签名、
  方法体 `throw new RuntimeException("Stub!")`；`daemon` 与 `adb` 以 `compileOnly` 依赖它。
- 运行期：bootclasspath 上的真实类优先，桩永远不会被加载执行；`IActivityManager.Stub.asInterface(…)`
  调的是真实 Stub。
- 参数表必须与设备上的 binder 完全一致（AIDL 生成的顺序、是否 oneway），否则运行时
  `NoSuchMethodError` / `TransactionTooLarge`。
- App 进程不依赖 `hidden-api`：它用 `ActivityThread` 反射拿 `IPackageManager`/`IPackageInstaller`，
  再把 binder 交给 `tekit-daemon`（[10](10-bridge.md)）。

## 7.1 需要的桩

| 桩 | 只需这些成员 |
| --- | --- |
| `android.os.ServiceManager` | `getService(String)` |
| `android.os.SystemProperties` | `get/get(String,String)`、`set` |
| `android.app.IActivityManager` | `getContentProviderExternal(name,userId,token[,tag])`、`removeContentProviderExternal[AsUser]`、`getRunningAppProcesses`、`killApplicationProcess`、`killUid`、`getRecentTasks`、`startActivityFromRecents`、`removeTask` |
| `android.app.IActivityTaskManager` | `getRecentTasks`、`startActivityFromRecents`、`removeTask`（10+，服务名 `activity_task`） |
| `android.app.ContentProviderHolder` | `public IContentProvider provider`（`info` 可省） |
| `android.content.IContentProvider` | `call` 三个重载（4 参 / 5 参 / AttributionSource 5 参） |
| `android.content.IIntentSender` | `send(code, intent, resolvedType, whitelistToken, finishedReceiver, requiredPermission, options)`（API 28 形状）+ `Stub` |
| `android.content.IIntentReceiver` | 仅作参数类型，空接口 |
| `android.content.pm.IPackageManager` | `getPackageUid`/`getPackageInfo`（int 与 long flags 两版）、`deletePackageVersioned`、`setApplicationEnabledSetting`（5 参，末位 `callingPackage`）、`getApplicationEnabledSetting`、`setComponentEnabledSetting`（4/5 参）、`getComponentEnabledSetting`、`getPackageInstaller` |
| `android.content.pm.IPackageInstaller` | `createSession(params, installerPackageName, userId)`、`openSession(sessionId)` |
| `android.content.pm.IPackageInstallerSession` | 只要类型（实际被包进公开 `PackageInstaller.Session`） |
| `android.content.pm.IPackageDeleteObserver2` | `onUserActionRequired`、`onPackageDeleted` + `Stub` |
| `android.content.pm.ParceledListSlice<T>` | `getList()` |
| `android.view.IWindowManager` | `getBaseDisplayDensity`、`getInitialDisplayDensity`、`setForcedDisplayDensityForUser`、`clearForcedDisplayDensityForUser` |
| `android.app.usage.IUsageStatsManager` | `queryEventsForUser` |
| `android.app.UiAutomation` | `getRootInActiveWindow`、`performGlobalAction`；`getServiceInfo`/`setServiceInfo` 用反射调（打开 `FLAG_REPORT_VIEW_IDS`） |

`Stub` 类写成 `abstract class Stub extends Binder implements X`，`asInterface` 抛异常、`asBinder` 返回
`this`——编译期只需要它能被 `asInterface` 调用，运行时用的是真类。

## 7.2 拿服务

```kotlin
fun packageManager(): IPackageManager =
    IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "package manager unavailable")

// App 侧取 window；daemon 用 bridge 交来的 binder，不自己 find
fun windowManager(): IWindowManager =
    IWindowManager.Stub.asInterface(ServiceManager.getService("window"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "window manager unavailable")

fun activityManager(): IActivityManager =
    IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "activity manager unavailable")
```

`tekit-daemon` 自己**不**查 `package`、`window`、`activity_task`、`usagestats` 服务：它的 vendor
域没有这些 `service_manager find`。`packages`、`installer`、`windowManager`、Android 10+ 的
`activityTaskManager`、`usageStatsManager` 只能用 App 通过 bridge 交来的 binder；`activity`、
`settings` provider 则可以自己拿。

## 7.3 按 SDK 选签名

同一个 binder 方法在不同版本上参数不同，桩里两版都声明，调用处切换：

```kotlin
val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    packageManager.getPackageUid(pkg, 0L, USER_ID)        // 13 起 flags 变 long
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
```

应用级的 enabled 设置没有版本分支：设备上只有 5 参形式（末位 `callingPackage`），4 参形式只属于
组件的旧签名；组件在 Android 14 起才多出 `callingPackage`：

```kotlin
packageManager.setApplicationEnabledSetting(pkg, state, 0, USER_ID, "android")
```

任务列表在 Android 9 用 `IActivityManager`，10+ 用 `IActivityTaskManager`（服务名 `activity_task`）；
两套方法同名同参数，按 SDK 选服务。Android 10+ 的 `activity_task` binder 也由 App 取好后经 bridge
交给 daemon，daemon 不自己 find。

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

// SessionParams.installFlags（隐藏字段）
val field = PackageInstaller.SessionParams::class.java.getField("installFlags")
field.setInt(params, field.getInt(params) or 0x2 or 0x80)

// AttributionSource.Builder(uid).setPackageName(pkg).build()
val builder = Class.forName("android.content.AttributionSource\$Builder")
```

App 侧用 `ActivityThread.getPackageManager()` 和 `IPackageManager.getPackageInstaller()` 拿两个
binder；两者都不在公开 SDK 里，按方法名反射，拿到后 `asBinder()` 放进 bridge reply。

## 7.5 显示密度

`IWindowManager` 上就是 `wm density` 那几个调用。改密度先记原值，超时没确认就回滚：

```kotlin
val wm = IWindowManager.Stub.asInterface(ServiceManager.getService("window"))
val before = wm.getBaseDisplayDensity(Display.DEFAULT_DISPLAY)

wm.setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, density, USER_ID)   // 试改
// 确认失败/超时：
wm.clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, USER_ID)         // 回滚到设备值
```

tekit 的 `DisplayDensity` 先读 `getInitialDisplayDensity`（面板值）作为基线，失败才退回
`getBaseDisplayDensity`；设置目标等于 initial 时用 `clearForcedDisplayDensityForUser`，让设备回到
“没有 override”的状态。一次试改有 10 秒计时器，`confirm` 取消计时器，`cancel` 和 `close` 立即恢复。

## 7.6 反射约定

- 一律 `Class.forName` / `getDeclaredConstructor` 后再 `isAccessible = true`，别写死方法引用。
- `InvocationTargetException` 必须 unwrap，否则真正的 `SecurityException` 会被吞成 INTERNAL。
- 捕获顺序：`ReflectiveOperationException` / `LinkageError` / `NoSuchMethodError` 分开处理，
  隐藏 API 改签名时表现为后两者，不是异常而是错误。
- 反射结果强转前判 null，`as? Type ?: throw`。
- 只在必要时反射：能编译桩的就不要用 `getMethod("...")` 字符串，签名错了编译期就能发现。
- 每个边界只转换一次错误；反射层抛出的 `RpcException` 不再包一层。
