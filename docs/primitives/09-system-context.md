# 9. system Context（无 ProcessRecord）

以 system uid（1000）运行的独立 `app_process` 进程启动时没有 ActivityThread，也没有 ActivityManager
登记的 ProcessRecord。反射 `ActivityThread.systemMain()` 与 `getSystemContext()` 可取得 system Context。

```kotlin
fun createSystemContext(): Context {
    val threadClass = Class.forName("android.app.ActivityThread")
    val thread = threadClass.getMethod("systemMain").invoke(null)
    return threadClass.getMethod("getSystemContext").invoke(thread) as? Context
        ?: throw IllegalStateException("ActivityThread.getSystemContext() returned null")
}
```

- 构造 Context 前准备主 Looper（`Looper.prepareMainLooper()`），再由进程进入 `Looper.loop()`。
- 失败可能是 `InvocationTargetException`、`ReflectiveOperationException` 或 `LinkageError`。
  解包得到的 `SecurityException` 表示权限错误，其余按运行时错误处理，并指出失败的调用。
- Context 构造失败时，依赖它的进程启动失败。

## 9.1 这个 Context 能做什么

| 能力 | 用法 | 注意 |
| --- | --- | --- |
| AppOps | `getSystemService(AppOpsManager).checkOpNoThrow(op, uid, pkg)` | 写入使用隐藏的 `setMode`。按设备签名传 String op，或用 `strOpToOp` 转成 int op。见 [状态读写](05-state.md)。 |
| 写设置 | settings provider 的 `PUT_secure` 和 `PUT_global` | uid 1000 对应的 calling package 为 `android`。见 [Provider](01-provider.md)。 |
| 发广播 | `sendBroadcast(intent)` | 缺少 ProcessRecord 时，`registerReceiver` 会抛异常。 |
| 启动 Activity | `/system/bin/am start -W -n <组件> --user <userId>` | `userId` 指定目标用户。见 [§9.2](#92-拿它起-activity)。 |
| 重启 | `getSystemService(PowerManager).reboot(null)` | system uid 持有 `REBOOT`。进程随系统退出，调用可能没有返回。 |
| 进程 UID | `Process.myUid()` | 要求 system uid 的 API 会校验实际调用者。 |
| 包服务 | 系统 `PackageManager` | shell 域可用它读 APK 元数据和枚举系统包。工程模式域缺少对应服务查找权限。见 [Binder 桥](10-bridge.md)。 |
| 显示、使用情况和任务 | `window`、`usagestats`、`activity_task` | 工程模式域缺少相应的服务查找权限。uid 1000 调 `IUsageStatsManager.queryEventsForUser` 无需 `PACKAGE_USAGE_STATS`。Android 9 的任务接口见 [隐藏 API](07-hidden-api.md#73-按-sdk-选签名)。 |

system Context 的包名是 `android`，对应 uid 1000，可作为该 uid 访问 settings 及 OEM provider 的
calling package。uid 2000 对 settings 与 AppOps 使用 `com.android.shell` 的 package Context，
系统 `PackageManager` 可用于只读包查询。

## 9.2 拿它起 Activity

`-W` 等待系统返回启动结果。读取退出码和合并输出，失败信息可能包含
`Error: Activity class ... does not exist` 或权限错误。

```kotlin
val process = ProcessBuilder(
    "/system/bin/am", "start", "-W", "-n", component, "--user", userId.toString(),
)
    .redirectErrorStream(true)
    .start()
if (!process.waitFor(30, TimeUnit.SECONDS)) {
    process.destroy()
    throw IllegalStateException("am did not start $component in 30s")
}
val output = process.inputStream.bufferedReader().use { it.readText() }
if (process.exitValue() != 0) {
    throw IllegalStateException("am failed for $component: ${output.trim()}")
}
```

组件名形如 `package/activity`，恰好一个 `/`，两段非空且不含空白。组件名整体作为一个 argv 元素传递。

### Android 9 的 ADB shell 调用

Android 9 的 [Activity Manager shell 命令](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/am/ActivityManagerShellCommand.java#L450-L460) 支持直接向 `IActivityManager.startActivityAsUser` 提交启动请求。独立 shell 进程没有已登记的应用线程，`caller` 和 `callingPackage` 可为空。Android 通过 Binder 取得实际调用者身份，[检查目标用户](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/am/ActivityManagerService.java#L4782-L4800)和组件权限。

[`IActivityManager.aidl`](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/app/IActivityManager.aidl#L332-L335) 的参数顺序为 `caller, callingPackage, intent, resolvedType, resultTo, resultWho, requestCode, startFlags, profilerInfo, options, userId`。任务栈标志写入 Intent。返回值为 [ActivityManager 的启动结果码](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/app/ActivityManager.java#L298-L343)，其中 `0` 表示成功，`2` 表示任务移到前台，`3` 表示交给栈顶实例。该调用不等待窗口获得焦点。

## 9.3 坑

- `contentResolver`、`Context.startActivity` 和 `registerReceiver` 依赖 ActivityManager 的进程登记。
  对应的接口边界见 [Provider](01-provider.md)、[§9.2](#92-拿它起-activity)和 [状态轮询](05-state.md)。
- `ActivityThread.systemMain()` 的调用形状适用于独立 `app_process`。普通 App 由框架建立 ActivityThread。
- system uid 的 MDM 与 SELinux 约束适用于这个 Context。`getSystemService` 得到的 Manager 也依赖
  `ServiceManager` 查找权限，缺少 `package_service`、`window_service` 等授权时，对应 Manager 不可用。
