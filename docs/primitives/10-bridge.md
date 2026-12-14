# 10. Binder 桥（daemon → App）

`app_process` 里的进程不能作为客户端去 bind App 的 service（没有 ActivityManager ProcessRecord）。
方向反过来做：

1. App 暴露一个**导出**的 ContentProvider；
2. `tekit-daemon` 用 `IActivityManager.getContentProviderExternal` 拿到它的 binder；
3. daemon `call("attach")`，把**自己的 binder** 和身份信息放进 `extras` 送过去；
4. App 校验 `Binder.getCallingUid() == 1000` 后收下，并回传包服务 binder 和 App APK 元数据；
5. 之后 App 直接调 daemon 的 AIDL。

## 10.1 App 侧

```xml
<provider
    android:name=".BridgeProvider"
    android:authorities="app.tekit.bridge"
    android:exported="true" />
```

```kotlin
class BridgeProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        require(method == "attach") { "unsupported bridge method: $method" }
        if (Binder.getCallingUid() != 1000) throw SecurityException("attach requires the system uid")
        val binder = requireNotNull(extras?.getBinder("daemon")) { "missing daemon binder" }
        val protocol = extras.getInt("protocolVersion")
        require(protocol == PROTOCOL_VERSION) { "protocol $protocol" }
        val pid = extras.getInt("pid")
        require(pid > 0) { "invalid daemon pid $pid" }
        require(extras.getInt("uid") == Binder.getCallingUid()) { "daemon uid mismatch" }
        val service = IDaemonService.Stub.asInterface(binder)
        val reply = buildReply()           // 包 binder、appUid、APK 元数据
        DaemonRegistry.attach(service)
        return reply
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?,
                       selectionArgs: Array<String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()
    // insert/update/delete/getType 同样不支持
}
```

导出但无权限，靠 `getCallingUid()` 挡：只有 system uid 能 attach。reply 的 key 集合是冻结契约
（见 [contracts](../contracts.md#bridge-attach)），不能多送业务字段：

| reply key | 类型 | 含义 |
| --- | --- | --- |
| `packageManager` | `IBinder` | App 的 `IPackageManager` |
| `packageInstaller` | `IBinder` | App 的 `IPackageInstaller` |
| `windowManager` | `IBinder` | App 的 `IWindowManager`（`window` 服务） |
| `activityTaskManager` | `IBinder`，可缺 | Android 10+ 的 `IActivityTaskManager`（`activity_task` 服务）；9 上无此键 |
| `usageStatsManager` | `IBinder` | `IUsageStatsManager`（`usagestats` 服务） |
| `nativeLibraryDir` | `String` | 恒为空串；2.1.0 daemon 缺此键会拒绝 attach，无法被重启到新 APK |
| `primaryAbi` | `String` | 恒为空串；用途同 `nativeLibraryDir` |
| `appUid` | `int` | App uid；daemon 的唯一调用者校验 |
| `packageName` | `String` | `app.tekit` |
| `sourceDir` | `String` | 已安装 APK 路径 |
| `versionCode` / `versionName` | `int` / `String` | App 版本 |
| `signature` / `md5` / `size` | `String` / `String` / `long` | signer DER MD5、APK MD5、APK 大小 |
| `protocolVersion` | `int` | 同一个协议版本 |
| `session` | `long` | 每次 App 进程随机的 id |

App 只在这里用 `ActivityThread` 反射拿两个包服务 binder，并用 `ServiceManager` 拿 `window`、
`usagestats` 与 Android 10+ 的 `activity_task` binder；`BridgeProvider` 的 query/insert 等一律不支持，
别把数据放进去。

## 10.2 daemon 侧

```kotlin
fun attach(): Attachment {
    val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
    val token = Binder()
    val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        am.getContentProviderExternal(AUTHORITY, USER_ID, token, "daemon")
    } else {
        am.getContentProviderExternal(AUTHORITY, USER_ID, token)
    }
    val provider = holder?.provider
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "App bridge is not up")
    try {
        val extras = Bundle().apply {
            putBinder("daemon", service)
            putInt("protocolVersion", PROTOCOL_VERSION)
            putInt("pid", Process.myPid())
            putInt("uid", Process.myUid())
        }
        val reply = call(provider, AUTHORITY, "attach", null, extras)   // 01 的 IContentProvider.call
            ?: throw RpcException(ErrorCode.PROTOCOL, "attach returned no reply")
        val session = sessionFrom(reply)                                // 严格校验每个 key
        val binder = provider.asBinder()
        binder.linkToDeath(recipient, 0)
        return Attachment(binder, session)
    } finally {
        releaseProvider(am, token)     // provider 句柄释放，binder 留给 death 通知
    }
}
```

生命周期：

- App 还没装 / 还没起：attach 每隔 1 秒重试，直到 provider 出现。
- `provider.asBinder()` 交给 `linkToDeath`：App 一死就重新 attach；App 重装会换进程，旧 binder
  失效，同样靠 death 通知触发。
- daemon 需要主动重推自己的 binder 时（例如 App 重启后）调 `reattach()`；已经 attach 的会话被
  新的替换，旧 death recipient 解绑。
- 会话只在 `DaemonRuntime` 里发布/撤回；daemon 的每个方法都校验 `Binder.getCallingUid()` 等于
  `AppSession.appUid`，不是只看 provider 的 attach 校验。

## 10.3 AIDL 形状

App 只持有一个 daemon 的接口；双向都是同步/oneway 方法 + 一条 frame 字符串：

| 方向 | 接口 | 内容 |
| --- | --- | --- |
| App → daemon | `IDaemonService` | `call(method, paramsJson, callback)`；`callWithFile(...)`；`callWithFiles(...)`；`openTaskSnapshot(taskId, out fd[])`；`startLogStream(sink, callback)`；`startDmesgStream(sink, callback)`；`startLogcatDump(sink, callback)` |
| daemon → App | `IDaemonCallback` | `onFrame(String)`，一次调用一个结果，最多一次 |

事务顺序是 AIDL 声明顺序（`call`、`callWithFile`、`callWithFiles`、`openTaskSnapshot`、
`startLogStream`、`startDmesgStream`、`startLogcatDump`），新方法只能追加。除 `openTaskSnapshot` 外全部 `oneway`；
`openTaskSnapshot` 是唯一同步事务，fd 随 reply 返回。

要点：

- 大块数据（应用列表、更新文件、快照、日志）用 `ParcelFileDescriptor` 传，不塞进 binder 事务。
- 会阻塞的调用走 `callWithFile`/`callWithFiles` + `oneway`，别占 binder 线程；超时和重连由 App 侧重试。
- 只用 `call` 家族，provider 的 query/insert 等一律不支持，别把数据放进去。
- frame 是 `{"type":"response",…}` 或 `{"type":"failure",…}`；未知字段、缺失字段、未知 enum 都拒绝。

## 10.4 fd 规则

- `callWithFile` 必须恰好一个描述符；`callWithFiles` 至少一个，`mdm.install` 最多 64 个。
- App 为 `mdm.install`、`mdm.appListPlan`、`mdm.appListApply`、`update.install` 打开只读描述符；
  daemon 只读，不写。
- `DaemonClient` 在 binder 调用返回后关闭 App 的描述符（无论成败）；daemon 在 handler 之后、
  reply 之前关闭收到的描述符。handler 需要读时先 `dup()`，所以原描述符只有 server 关一次。
- 日志流 sink 例外：`startLogStream`/`startDmesgStream`/`startLogcatDump` 接受后由流拥有并只关一次；App 关自己的
  读端即结束流。
- 描述符不跨调用共享，也不靠文件路径传递；App 与 daemon 不通过 `/sdcard` 交换安装包。
