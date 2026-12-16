# 9. system Context（无 ProcessRecord）

以 system uid（1000）跑在 `app_process` 里的进程没有 ActivityThread，也没有 ActivityManager 的
ProcessRecord，`Context` 得自己从 `ActivityThread` 造：

```kotlin
fun createSystemContext(): Context {
    val threadClass = Class.forName("android.app.ActivityThread")
    val thread = threadClass.getMethod("systemMain").invoke(null)
    return threadClass.getMethod("getSystemContext").invoke(thread) as? Context
        ?: throw IllegalStateException("ActivityThread.getSystemContext() returned null")
}
```

前提与失败形态：

- 先 `Looper.prepareMainLooper()`（没有 ActivityThread 替你准备），之后才建 Context；进程最后
  `Looper.loop()`。
- 反射失败表现为 `InvocationTargetException` / `ReflectiveOperationException` / `LinkageError`，
  三种都要接；unwrap 后 `SecurityException` 是权限错误，其余按运行时错误处理，消息带上失败的 step。
- 拿不到 system Context 是致命错误，没有可回退的普通 App Context。

## 9.1 这个 Context 能做什么

| 能力 | 用法 | 注意 |
| --- | --- | --- |
| AppOps | `getSystemService(AppOpsManager).checkOpNoThrow(op, uid, pkg)` | 写 mode 要反射隐藏的 `setMode`：新版本是 String op，旧版本先 `strOpToOp` 再用 int op（[05](05-state.md)） |
| 写设置 | 不能走 `contentResolver`，走 settings provider（[01](01-provider.md)） | `PUT_secure` / `PUT_global`；uid 1000 用 `android` 作 calling package |
| 发广播 | `sendBroadcast(intent)` | 只发不收：没有 ProcessRecord 时 `registerReceiver` 直接抛 |
| 起 Activity | `/system/bin/am start -W -n <组件> --user <userId>`（`ProcessBuilder`） | `userId` 是目标用户；不能用 `Context.startActivity`；见 [9.2](#92-拿它起-activity) |
| 重启 | `getSystemService(PowerManager).reboot(null)` | system uid 持有 `REBOOT`；进程随系统一起结束，调用可能收不到返回 |
| 进程 UID | `Process.myUid()` | 不是 1000 时部分 API 会被拒 |
| 包服务 | `sprd_engineermode_app` 域不能 find `package`，也不能用这个 Context 的 `PackageManager` | 用能访问 package 的进程交来的 binder（[10](10-bridge.md)）；shell 域可以用系统 `PackageManager` 读 APK 元数据、枚举系统包 |
| window / usagestats / 任务 | 不能自己 find `window`、`usagestats`、`activity_task` | 用调用方交来的 binder；uid 1000 调 `IUsageStatsManager.queryEventsForUser` 不需要 `PACKAGE_USAGE_STATS`；Android 9 的任务列表在 `activity` 上（[07](07-hidden-api.md#73-按-sdk-选签名)） |

system Context 的 package name 是 `android`，它属于 uid 1000；这是 uid 1000 访问 settings/OEM
provider 时的 calling package。uid 2000（shell）不能把它当 settings/AppOps 的 calling package，必须用
`com.android.shell` 的 package Context；system Context 仍可用于其 `PackageManager` 读 APK 元数据、
枚举系统包。

## 9.2 拿它起 Activity

`am` 的退出码和输出都要看：`-W` 返回后 Activity 才在前台，失败原因在合并后的输出里
（`Error: Activity class ... does not exist`、安全异常等）。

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

组件名只接受恰好一个 `/` 分隔的 `package/activity`，两段非空且不含空白：`am` 只拿到一个 argv 元素，
不能把用户输入拼进命令行。

## 9.3 坑

- `context.contentResolver` 被拒，所有 provider 访问走 [01](01-provider.md)。
- `registerReceiver` 抛异常，状态变化只能轮询（见 [05](05-state.md)）。
- 它是“system uid 的 Context”，不是 system_server：部分写入仍要 MDM 放行。
- 必须在 `app_process` 里跑；普通 App 进程拿不到 `ActivityThread.systemMain`。
- `getSystemService` 返回的 Manager 内部同样走 `ServiceManager`，受 SELinux `find` 约束：
  `sprd_engineermode_app` 域缺 `package_service`、`window_service` 等时，对应 Manager 不可用，只能用
  调用方交来的 binder。
