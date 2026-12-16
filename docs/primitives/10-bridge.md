# 10. Binder 桥与跨进程调用

`app_process` 里的进程没有 ActivityManager ProcessRecord，不能作为客户端去 bind App 的 service。
方向反过来做：App 暴露一个**导出**的 ContentProvider，另一端用
`IActivityManager.getContentProviderExternal` 取得 `IContentProvider` 再调用，服务端用
`Binder.getCallingUid()` 校验调用者。

## 10.1 导出 provider

```xml
<provider
    android:name=".ExampleProvider"
    android:authorities="com.example.bridge"
    android:exported="true" />
```

```kotlin
class ExampleProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callerUid = Binder.getCallingUid()
        if (callerUid != Process.SYSTEM_UID) throw SecurityException("requires uid 1000")
        val data = extras ?: throw SecurityException("no extras")
        val binder = data.getBinder("service") ?: throw SecurityException("no binder")
        return when (method) {
            "attach" -> buildReply(binder)
            else -> throw UnsupportedOperationException(method)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()
    // insert/update/delete/getType 同样抛 UnsupportedOperationException
}
```

- 导出但不声明权限，靠 `getCallingUid()` 挡：只有 uid 1000 能调。
- int extra 用 `containsKey` 判存在；`getInt` 对缺失的 key 返回 0，不能当作“没传”。
- reply 里可以带调用方自己域访问不到的系统服务 binder（见 [07 §7.2](07-hidden-api.md#72-拿服务)）。
- `provider.asBinder()` 可以 `linkToDeath`；provider 进程结束或重装时收到 death 通知。
- `applicationInfo.sourceDir` 会在包被替换而进程未结束时原地更新；要知道进程启动时的 APK，只能在
  `onCreate` 里记下。

## 10.2 打开与释放

```kotlin
fun attach(authority: String, userId: Int, service: IBinder): Attachment {
    val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw IllegalStateException("activity manager unavailable")
    val token = Binder()
    val holder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        am.getContentProviderExternal(authority, userId, token, "android")
    } else {
        am.getContentProviderExternal(authority, userId, token)
    }
    val provider = holder?.provider
        ?: throw IllegalStateException("provider $authority is unavailable")
    try {
        val extras = Bundle().apply { putBinder("service", service) }
        val reply = call(provider, authority, "attach", null, extras)
            ?: throw IllegalStateException("attach returned no reply")
        val binder = provider.asBinder()
        binder.linkToDeath(recipient, 0)
        return Attachment(binder, reply)
    } finally {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            am.removeContentProviderExternalAsUser(authority, token, userId)
        } else {
            am.removeContentProviderExternal(authority, token)
        }
    }
}
```

- 释放用打开时的同一个 `userId`；provider 死亡时释放会抛 `RemoteException`，本地没有资源要清，直接吞掉。
- provider 在目标用户里打开；该用户已安装 App 且 running/unlocked 时，打开 provider 会由系统按需启动
  该用户的 App 进程并提供 provider，不需要用 `am` 启动 App；未安装或用户不可用时 `holder` / `provider`
  为 null，只能轮询重试。
- provider 打开与 `call` 都是同步的；调用者 uid 仍是当前调用进程的 uid（例如 1000），provider 代码运行
  在目标用户 App 进程的 uid 下。
- provider 里抛出的 `SecurityException` / `IllegalStateException` 会原样跨进程回到调用方。
- `IContentProvider.call` 的重载随版本变化（[01](01-provider.md)、[07](07-hidden-api.md)）。
- 调用者的 SELinux 域可能找不到 `package`、`window`、`activity_task`、`usagestats`、`device_policy`
  等服务，这些服务只能用 reply 里的 binder（[07 §7.2](07-hidden-api.md#72-拿服务)）。

## 10.3 AIDL 与 fd 传输

- 事务码就是 AIDL 声明顺序，跨版本只能追加方法。
- 大块数据（APK、应用列表、快照、日志）用 `ParcelFileDescriptor` 传，不塞进 binder 事务；描述符
  不跨调用共享，也不靠文件路径传递。
- `oneway` 方法立即返回，结果走 callback；需要随事务带回 fd 的只能是同步方法（`out
  ParcelFileDescriptor[]`）。
- binder 事务会 dup 描述符；发送方在调用返回后关闭自己那一份，接收方关闭自己的副本。两侧各自只关闭
  自己的副本。

## 10.4 跨用户与 fd 生命周期约束

- 跨用户 provider open/call 是同步的；每次查询都是一次 provider open/call，不是快照。
- 连接 owner 查询受创建该连接所属 VPN 的调用者限制，必须在拥有该 VPN 的进程/UID 里执行
  （[11](11-rewriter.md)）。
- Binder 只复制 fd，不复制设备或网络生命周期。跨用户传递的 TUN fd 是同一个 TUN 设备的副本；该 VPN
  网络与 TUN 设备的生命周期属于创建它的 `VpnService` 及其用户。创建它的 `VpnService` 停止、系统
  撤销 VPN 或用户切换后，其他进程持有的 fd 副本能否继续读写需要在真机上确认；跨用户 TUN fd 的存活
  验证不随 Binder 复制自动成立。
