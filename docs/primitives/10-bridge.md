# 10. Binder 桥与跨进程调用

独立 `app_process` 进程缺少 ActivityManager 的 ProcessRecord，无法绑定 App service。
导出的 ContentProvider 提供另一类 IPC 入口。客户端用 `IActivityManager.getContentProviderExternal`
取得 `IContentProvider`，服务端用 `Binder.getCallingUid()` 校验调用者身份。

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

- 示例的访问检查位于 `call` 入口，只接受 uid 1000。导出属性控制入口的可见性。
- `Bundle.getInt` 对缺失的字段返回 0。需要区分字段缺失和字段值为 0 时，先调用 `containsKey`。
- `Bundle` 能传递 Binder 引用。调用返回的接口时，目标服务按实际调用者执行权限检查。
  服务查找边界见 [隐藏 API](07-hidden-api.md#72-拿服务)。
- 可对 `provider.asBinder()` 设置 `linkToDeath`。销毁 provider 所在进程会触发 Binder death 通知。
- 包替换期间，存活进程里的 `applicationInfo.sourceDir` 可能随包信息更新。进程启动时的 APK 路径需要在
  `onCreate` 读取并记录。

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

- 打开和释放使用相同的 token 及目标用户。provider 已死亡时，释放可能收到 `RemoteException`。
- 打开 provider 可由系统按需启动目标用户的 App 进程。目标用户需已安装对应 App 且处于运行和解锁状态。
  不可用时可能取得空的 holder 或 provider，调用方的重试需要有截止时间。
- 打开与 `call` 都是同步操作。调用者 uid 是发起 IPC 的进程 uid，provider 在目标用户对应的 App uid 下运行。
- provider 抛出的 `SecurityException` 或 `IllegalStateException` 可经 Binder 返回到调用方。
- `IContentProvider.call` 按设备版本选择重载。见 [Provider](01-provider.md)和 [隐藏 API](07-hidden-api.md)。

## 10.3 AIDL 与 fd 传输

- AIDL 根据声明顺序分配事务码。兼容演进时，在接口末尾追加方法可保留已有事务码。
- APK、应用列表、快照和日志等大块数据用 `ParcelFileDescriptor` 传递，各次调用独立交付描述符。
- `oneway` 调用异步执行，结果走 callback。随事务返回 fd 时使用同步方法，例如
  `out ParcelFileDescriptor[]`。
- Binder 为接收方复制描述符。发送方和接收方分别负责关闭自己的副本。

## 10.4 跨用户与 fd 生命周期约束

- 同步的 provider open/call 可用于交付 Binder 端点。后续调用直接通过已取得的 Binder 接口进行，端点可以监视对端进程死亡。
- 查询返回的游标可通过 [`setExtras(Bundle)`](https://developer.android.com/reference/android/database/AbstractCursor#setExtras(android.os.Bundle)) 附带元数据。[Android 9 的跨进程游标](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/core/java/android/database/CursorToBulkCursorAdaptor.java#L245-L253) 转发 `getExtras()`。提供方可用 [`Bundle.putBinder`](https://developer.android.com/reference/android/os/Bundle#putBinder(java.lang.String,android.os.IBinder)) 传入端点，接收方在关闭游标前用 `getBinder` 取得引用。端点每次处理请求时都能通过 `Binder.getCallingUid()` 和 `Binder.getCallingPid()` 获取本次调用者身份。
- 连接 owner 的查询由拥有 VPN 的进程在其 UID 下执行。见 [连接归属](11-rewriter.md)。
- 跨用户的 TUN fd 副本指向同一个 TUN 设备。VPN 网络与 TUN 设备由创建它们的 `VpnService` 及其用户
  管理。服务停止、系统撤销 VPN 或切换用户后，副本能否继续读写取决于设备和系统行为，需在目标设备验证。

## 10.5 跨资料 Intent 与 URI 读授权

- Profile Owner 可以通过 `DevicePolicyManager.addCrossProfileIntentFilter(admin, filter, FLAG_PARENT_CAN_ACCESS_MANAGED)` 登记从 Managed Profile 转到父用户的匹配规则。Intent filter 可以限定 action、category、scheme、authority 和 path。[Android API 文档](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#FLAG_PARENT_CAN_ACCESS_MANAGED)
- ContentProvider 可用 `grant-uri-permission` 声明可临时授权的 URI 路径。通过系统转发的 Intent 可携带限定单条 URI 的 `FLAG_GRANT_READ_URI_PERMISSION` 与 `FLAG_GRANT_PERSISTABLE_URI_PERMISSION`。接收侧调用 `takePersistableUriPermission(uri, FLAG_GRANT_READ_URI_PERMISSION)` 保留读授权。URI 显式包含来源用户时，其 authority 形如 `userId@authority`。
- 提供侧可检查 `outgoingPersistedUriPermissions`，接收侧可检查 `persistedUriPermissions`，当前 UID 的访问资格可通过 `checkUriPermission` 查询。提供侧撤销授权，接收侧释放持久化授权。
- 资料暂停、用户锁定、OEM Intent 转发限制、授权撤销及进程死亡会影响可达性。Binder 引用的存活与 URI 授权是独立状态。
