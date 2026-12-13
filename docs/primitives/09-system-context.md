# 9. system Context（无 ProcessRecord）

以 system uid（1000）跑在 `app_process` 里的 `tekit-daemon` 没有 ActivityManager 的 ProcessRecord，
`Context` 得自己从 `ActivityThread` 拿：

```kotlin
fun createSystemContext(): Context {
    val threadClass = Class.forName("android.app.ActivityThread")
    val thread = threadClass.getMethod("systemMain").invoke(null)
    return threadClass.getMethod("getSystemContext").invoke(thread) as Context
}
```

前提与收尾：

- 先 `Looper.prepareMainLooper()`——没有 ActivityThread 帮你准备；`DaemonMain` 已设置进程名并
  `setsid`，之后才建 Context。
- 拿不到 system Context 是致命错误，daemon 直接退出；不要回退到普通 App Context。
- 失败形态是 `InvocationTargetException` / `ReflectiveOperationException` / `LinkageError`，三种都要接，
  unwrap 后报 `INTERNAL` 并带上失败的 step。

## 9.1 这个 Context 能做什么

| 能力 | 用法 | 注意 |
| --- | --- | --- |
| 读 AppOps | `getSystemService(AppOpsManager).checkOpNoThrow(op, uid, pkg)` | 写 mode 要反射（见 [07](07-hidden-api.md)） |
| 写设置 | 不能走 `contentResolver`，走 settings provider（见 [01](01-provider.md)） | `PUT_secure/PUT_global`；uid 1000 用 `android` attribution |
| 发包 | `sendBroadcast(intent)` | 只发不收：`registerReceiver` 在无 ProcessRecord 时直接抛 |
| 起 Activity | `am start -W -n <组件> --user 0`（`ProcessBuilder`） | 不要用 `Context.startActivity`；`-W` 等启动完成 |
| 重启 | `getSystemService(PowerManager).reboot(null)` | system uid 才有 `REBOOT` |
| 用户状态 | `getSystemService(UserManager).isUserUnlocked` | 解锁前安全设置不存在 |
| 前台应用 | `getSystemService(UsageStatsManager)` 读事件 | uid 1000 不需要 `PACKAGE_USAGE_STATS` |
| 进程 UID | `Process.myUid()` | 不是 system 时部分 API 会被拒 |
| 任务列表 | `IActivityManager` / `IActivityTaskManager`（见 [07](07-hidden-api.md)） | Android 9 与 10+ 的服务名不同 |
| 包服务 | **不能** `ServiceManager.getService("package")` | 用 App 交来的 `IPackageManager`（[10](10-bridge.md)） |

system Context 的 package name 是 `android`，它属于 uid 1000；这正是 daemon 访问 settings/OEM
provider 时的 calling package。`tekit-adb`（uid 2000）不能复用它，必须换成 `com.android.shell`（[01](01-provider.md)）。

## 9.2 拿它起 Activity

`am` 的退出码和输出都要看：`-W` 返回后 Activity 才在前台，失败能直接拿到原因。

```kotlin
val process = ProcessBuilder("/system/bin/am", "start", "-W", "-n", component, "--user", "0")
    .redirectErrorStream(true)
    .start()
if (!process.waitFor(30, TimeUnit.SECONDS)) {
    process.destroy()
    throw RpcException(ErrorCode.TIMEOUT, "am did not start $component in 30s")
}
val output = process.inputStream.bufferedReader().use { it.readText() }
if (process.exitValue() != 0) {
    throw RpcException(ErrorCode.INTERNAL, "am failed for $component: ${output.trim()}")
}
```

组件名只接受 `package/activity` 且不含空白；`am` 只拿到一个 argv 元素，不能把用户输入直接拼进去。
`tekit-daemon` 的 `system.startActivity` 和本地管理登录都走这一条路径，它是 daemon 唯一的 `am` 用法。

## 9.3 坑

- `context.contentResolver` 被拒，所有 provider 访问走 [01](01-provider.md)。
- `registerReceiver` 抛异常，状态变化只能轮询（见 [05](05-state.md)）。
- 它是“system uid 的 Context”，不是 system_server：部分写入仍要 MDM 放行（`install_whitelist`、
  `adb_enabled`、helper policy）。
- 必须在 `app_process` 里跑；普通 App 进程拿不到 `ActivityThread.systemMain`。
- 包查询/安装/卸载不要走这个 Context 的 `PackageManager`：daemon 的 SELinux 域没有
  `package_service` 的 `find`，全部走 App 交来的 binder。
