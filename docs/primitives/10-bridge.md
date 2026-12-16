# 10. Binder 桥（daemon → App）

`app_process` 里的进程没有 ActivityManager ProcessRecord，不能作为客户端去 bind App 的 service。
方向反过来做：

1. App 暴露一个**导出**的 ContentProvider；
2. daemon 在它的目标用户里用 `IActivityManager.getContentProviderExternal` 拿到它的
   `IContentProvider`；
3. daemon `call("attach")`，把**自己的 binder** 和身份信息放进 `extras`；
4. App 校验 `Binder.getCallingUid() == 1000` 后收下，在 reply 里回传 daemon 自己查不到的系统服务
   binder、App 元数据和 App 自己的用户；
5. 需要 profile owner 时，daemon 在同一个 provider 上调 `profileOwner`，同样只允许 uid 1000；
   reply 用 `ownerKnown` / `owner` 区分查询失败、无 owner、有 owner；
6. 之后 App 直接调 daemon 的 AIDL。

extras / reply 的 key、类型与必填性见 [contracts](../contracts.md#bridge-attach)；AIDL 方法顺序与
fd 规则见 [contracts](../contracts.md#aidl)。attach 循环与会话发布属于
[architecture](../architecture.md#app--daemon-bridge)。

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
        val callerUid = Binder.getCallingUid()
        if (callerUid != Endpoints.SYSTEM_UID) throw SecurityException("bridge requires uid 1000")
        return when (method) {
            Endpoints.BRIDGE_METHOD_ATTACH -> {
                val data = extras ?: throw SecurityException("no extras")
                val binder = data.getBinder(Endpoints.BRIDGE_EXTRA_DAEMON) ?: throw SecurityException("no binder")
                // protocolVersion 必须相等、pid > 0、uid == callerUid（见 contracts）
                val daemon = IDaemonService.Stub.asInterface(binder)
                val reply = buildReply()      // 系统服务 binder + App 元数据 + App 的 userId
                DaemonRegistry.attach(daemon) // linkToDeath；新会话成为当前会话，旧 attachment 留作 handoff 回退
                reply
            }
            Endpoints.BRIDGE_METHOD_PROFILE_OWNER -> profileOwner(extras)
            else -> throw UnsupportedOperationException(method)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()
    // insert/update/delete/getType 同样抛 UnsupportedOperationException
}
```

- 导出但不声明权限，靠 `getCallingUid()` 挡：只有 system uid 能调 `attach` 和 `profileOwner`。
- int extra 用 `containsKey` 判存在；`getInt` 对缺失的 key 返回 0，不能当作“没传”。
- `profileOwner` 的 extra 是 `userId`（要查 owner 的 profile 用户）；App 先检查 `device_policy`
  binder，再用自己的 `DevicePolicyManager` 反射 `getProfileOwnerAsUser(int)`。reply 的
  `ownerKnown` 为 false 表示查询失败，此时不能当作无 owner；成功且无 owner 是 `ownerKnown=true`
  且不带 `owner` 键。`owner` 是 `ComponentName.flattenToString()`。
- reply 的系统服务 binder 由 App 进程取：`IPackageManager` 用 `ActivityThread.getPackageManager()`
  反射，`IPackageInstaller` 用它的 `getPackageInstaller()`，两者取 `asBinder()`；`window`、
  `usagestats`、`activity_task`（Android 10+）用 `ServiceManager.getService` 反射，结果本身就是
  `IBinder`。App 不依赖 `hidden-api` 桩（[07](07-hidden-api.md)）。
- Android 9 没有 `activity_task` 服务，reply 里就不放这个 key。
- reply 的 `userId` 是 App 进程自己的用户（普通 App UID / `Endpoints.USER_ID_RANGE`）。daemon
  校验它与 daemon 目标用户一致；没有这个 key 的 reply 只在目标为主用户 0 时接受。字段与校验规则见
  [contracts](../contracts.md#bridge-attach)。
- `applicationInfo.sourceDir` 会在包被替换而进程未结束时原地更新；要知道进程启动时的 APK，只能在
  `onCreate` 里记下。

## 10.2 daemon 侧

provider 在 daemon 的目标用户里打开，释放时用同一个用户。

```kotlin
fun attach(userId: Int): Attachment {
    val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
    val token = Binder()
    val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        am.getContentProviderExternal(AUTHORITY, userId, token, "android")
    } else {
        am.getContentProviderExternal(AUTHORITY, userId, token)
    }
    val provider = holder?.provider
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "provider $AUTHORITY is unavailable")
    try {
        val extras = Bundle().apply {
            putBinder("daemon", service)
            putInt("protocolVersion", PROTOCOL_VERSION)
            putInt("pid", Process.myPid())
            putInt("uid", Process.myUid())
        }
        val reply = call(provider, AUTHORITY, "attach", null, extras)   // 01 的 IContentProvider.call
            ?: throw RpcException(ErrorCode.PROTOCOL, "attach returned no reply")
        val session = sessionFrom(reply)                                // 按契约校验
        val binder = provider.asBinder()
        binder.linkToDeath(recipient, 0)
        return Attachment(binder, session)
    } finally {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            am.removeContentProviderExternalAsUser(AUTHORITY, token, userId)
        } else {
            am.removeContentProviderExternal(AUTHORITY, token)
        }
    }
}
```

- provider 句柄用完即释放；`provider.asBinder()` 仍可 `linkToDeath`，App 进程结束或重装时收到
  death 通知，再次 attach。
- provider 在 daemon 的目标用户里打开。该用户已安装 App 且处于 running/unlocked 时，打开
  provider 会由系统按需启动该用户的 App 进程并提供 provider，daemon 不需要用 `am` 启动 App；
  managed profile 作为目标时，启动的是 profile 用户里的 `app.tekit` 进程。未安装或用户不可用时
  `holder` / `provider` 为 null，attach 只能轮询重试。
- `IContentProvider.call` 的重载随版本变化（[01](01-provider.md)、[07](07-hidden-api.md)）；
  provider 里抛出的 `SecurityException` / `IllegalStateException` 会原样跨进程回到 daemon。
- daemon 的 vendor 域 `service_manager find` 不到 `package`、`window`、`activity_task`、`usagestats`，
  这些服务只能用 reply 里的 binder；`device_policy` 也不在 daemon 域 find 名单里，profile owner
  由 App 的 DPM 查询（见 [contracts](../contracts.md#bridge-profile-owner-query)）；`activity`、
  settings provider 与 system Context 的 `UserManager` 可以自己用。
- provider 的 attach 校验只证明调用方是 uid 1000；daemon 方法另外按 reply 里的 `appUid` 校验每次
  调用者。

## 10.3 AIDL 形状

App 只持有 daemon 的一个接口；daemon 回 App 只用一个 callback：

| 方向 | 接口 | 内容 |
| --- | --- | --- |
| App → daemon | `IDaemonService` | `call` / `callWithFile` / `callWithFiles`（oneway）、`openTaskSnapshot`（同步）、`startLogStream` / `startDmesgStream` / `startLogcatDump`（oneway） |
| daemon → App | `IDaemonCallback` | `oneway onFrame(String)`，每次调用最多一次 |

签名、事务顺序与 fd 所有权见 [contracts](../contracts.md#aidl)，frame 格式见
[contracts](../contracts.md#frames)。要点：

- 事务码就是 AIDL 声明顺序，跨版本只能追加方法。
- 大块数据（APK、应用列表、快照、日志）用 `ParcelFileDescriptor` 传，不塞进 binder 事务；描述符
  不跨调用共享，也不靠文件路径传递。
- `oneway` 方法立即返回，结果走 callback；需要随事务带回 fd 的只能是同步方法（`out
  ParcelFileDescriptor[]`）。
- binder 事务会 dup 描述符，发送方在调用返回后关闭自己那一份。
