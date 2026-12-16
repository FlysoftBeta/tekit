# 10. Binder 桥（daemon → App）

`app_process` 里的进程没有 ActivityManager ProcessRecord，不能作为客户端去 bind App 的 service。
方向反过来做：

1. App 暴露一个**导出**的 ContentProvider；
2. daemon 在它的目标用户里用 `IActivityManager.getContentProviderExternal` 拿到它的
   `IContentProvider`；目标不是主用户时，还会为主用户的 companion bridge 打开主用户的同一个
   provider；
3. daemon `call("attach")`，把**自己的 binder** 和身份信息放进 `extras`；
4. App 校验 `Binder.getCallingUid() == 1000` 后收下，在 reply 里回传 daemon 自己查不到的系统服务
   binder、App 元数据和 App 自己的用户；每条 bridge 校验 reply 的用户是否等于自己的期望用户；
5. 需要 profile owner 时，daemon 在同一个 provider 上调 `profileOwner`，同样只允许 uid 1000；
   reply 用 `ownerKnown` / `owner` 区分查询失败、无 owner、有 owner；
6. 需要连接 owner 时，daemon 打开主用户的同一个 provider 并调 `resolveOwner`，extras 是
   `protocol`、`sourceIp`、`sourcePort`、`targetIp`、`targetPort`，reply 只有 `owner`（未知或失败
   返回空 Bundle），同样只允许 uid 1000；Companion App 用主用户 Context 的 `ConnectionOwners`
   三参解析；
7. 之后 App 直接调 daemon 的 AIDL。

目标不是主用户时 daemon 同时持有两条 bridge：primary 打开目标用户 provider 并期望目标用户 App，
companion 打开主用户 provider 并期望主用户 App；target=main 时没有 companion bridge。两条 bridge
使用同一个 daemon binder，companion bridge 只在 primary session 发布后启动；一条 bridge 的 attach
或 detach 不覆盖另一条的 session；shutdown/exit 停两条。companion session 的 generic RPC 白名单保持
`system.hello` 与 `system.status`；typed companion TUN 三个方法是白名单之外的显式 fd 通道，不是
generic 方法。typed `resolveCompanionOwner` 是 primary-only 的 owner 查询，需要 companion session，
不经过 generic dispatcher 或 exclusive gate（见 [10.5](#105-companion-owner-查询通道)）。

extras / reply 的 key、类型与必填性见 [contracts](../contracts.md#bridge-attach)；双 session 的
UID 授权与 allowlist 见 [contracts](../contracts.md#session-authorization)；AIDL 方法顺序与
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
            Endpoints.BRIDGE_METHOD_RESOLVE_OWNER -> resolveOwner(extras)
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
- `resolveOwner` 的 extras 是 `protocol`（int）、`sourceIp`、`sourcePort`（int）、`targetIp`、
  `targetPort`（int）；主用户 Context 的 `ConnectionOwners` 三参解析 TCP/UDP 归属，reply 只带
  `owner` 字符串（包名）。未知、异常或空结果返回空 Bundle，不带 `owner`，也没有 `ownerKnown`
  之类的布尔标记。该 `ConnectionOwners` 在 Companion 主 App 进程里懒创建一次后常驻，close 与
  provider 生命周期配对。
- reply 的系统服务 binder 由 App 进程取：`IPackageManager` 用 `ActivityThread.getPackageManager()`
  反射，`IPackageInstaller` 用它的 `getPackageInstaller()`，两者取 `asBinder()`；`window`、
  `usagestats`、`activity_task`（Android 10+）用 `ServiceManager.getService` 反射，结果本身就是
  `IBinder`。App 不依赖 `hidden-api` 桩（[07](07-hidden-api.md)）。
- Android 9 没有 `activity_task` 服务，reply 里就不放这个 key。
- reply 的 `userId` 是 App 进程自己的用户（普通 App UID / `Endpoints.USER_ID_RANGE`）。每条
  bridge 校验它等于自己的期望用户：primary 是 daemon 目标用户，companion 是主用户；缺少这个 key
  或不相等的 reply 是 `PROTOCOL`。字段与校验规则见
  [contracts](../contracts.md#bridge-attach)。
- `applicationInfo.sourceDir` 会在包被替换而进程未结束时原地更新；要知道进程启动时的 APK，只能在
  `onCreate` 里记下。

## 10.2 daemon 侧

primary bridge 的 provider 在 daemon 的目标用户里打开，释放时用同一个用户；companion bridge 用主用户打开和释放同一个 provider。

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
  managed profile 作为目标时，启动的是 profile 用户里的 `app.tekit` 进程。companion bridge 打开
  主用户的 provider，启动的是主用户 Companion 进程。未安装或用户不可用时
  `holder` / `provider` 为 null，attach 只能轮询重试。
- `IContentProvider.call` 的重载随版本变化（[01](01-provider.md)、[07](07-hidden-api.md)）；
  provider 里抛出的 `SecurityException` / `IllegalStateException` 会原样跨进程回到 daemon。
- daemon 的 vendor 域 `service_manager find` 不到 `package`、`window`、`activity_task`、`usagestats`，
  这些服务只能用 reply 里的 binder；`device_policy` 也不在 daemon 域 find 名单里，profile owner
  由 App 的 DPM 查询（见 [contracts](../contracts.md#bridge-profile-owner-query)）；`activity`、
  settings provider 与 system Context 的 `UserManager` 可以自己用。
- provider 的 attach 校验只证明调用方是 uid 1000；daemon 方法按 primary session 和 companion
  session 的 `appUid` 分别校验调用者。primary 保持全部 generic 方法；companion 的 generic 白名单
  是 `system.hello` 和 `system.status`，其余 generic 方法、generic 文件调用、`openTaskSnapshot`
  和日志流都拒绝 `PERMISSION_DENIED`。调用者 UID 同时匹配两个 session 或都不匹配时也拒绝；
  `DaemonStatus` 只描述 primary session。companion session 不替换 primary，也不发布 packages、
  installer、Ensure 或 first-session 完成。typed companion TUN 三个方法是 companion generic
  白名单的显式 fd 例外，按 session 角色授权，不经过 generic dispatcher 或 exclusive gate
  （见 [10.4](#104-companion-tun-fd-通道)）。typed `resolveCompanionOwner` 是 primary-only 的
  owner 查询例外：只在 companion session 存在时查询，拒绝、无 companion 或无结果都返回 null，
  同样不经过 generic dispatcher 或 exclusive gate（见 [10.5](#105-companion-owner-查询通道)）。
  授权细节见 [contracts](../contracts.md#session-authorization)。managed target 下 primary session
  可以调用 `vpn.restore`，daemon 用主用户的 settings/packages 和主 App UID 执行；Companion
  session 不能调用 generic 方法 `vpn.restore`。`MainScopedMethods` 只包含 `teardown` 和
  `update.install`。display 四个方法由 primary session 调用：target=main 选 target display，其他
  target 选主用户 display（userId 0）；两者都使用 primary session 的 `windowManager` binder。
  真机主用户 display 的密度修改未验证。
- daemon 的 `CompanionOwnerLookup` 每次查询打开主用户（userId 0）的 App provider 并调用
  `resolveOwner`，在 uid 1000 下解析。它读取 reply 的 `owner`；缺失或空字符串按无结果处理。
  每次查询是一次同步的 provider open/call，不是缓存表快照。该 provider 与 companion bridge
  使用同一个主用户 `BridgeProvider`，打开时可按需启动 Companion 进程。

## 10.3 AIDL 形状

App 只持有 daemon 的一个接口；daemon 回 App 只用一个 callback：

| 方向 | 接口 | 内容 |
| --- | --- | --- |
| App → daemon | `IDaemonService` | `call` / `callWithFile` / `callWithFiles`（oneway）、`openTaskSnapshot`（同步）、`startLogStream` / `startDmesgStream` / `startLogcatDump`（oneway）；typed companion TUN：`offerCompanionTun` / `withdrawCompanionTun`（oneway）、`takeCompanionTun`（同步 `out PFD[]`，成功 result 为 `CompanionTunTake`）；typed owner：`resolveCompanionOwner`（同步，返回 package 或 null） |
| daemon → App | `IDaemonCallback` | `oneway onFrame(String)`，每次调用最多一次 |

签名、事务顺序与 fd 所有权见 [contracts](../contracts.md#aidl)，frame 格式见
[contracts](../contracts.md#frames)。要点：

- 事务码就是 AIDL 声明顺序，跨版本只能追加方法。
- 大块数据（APK、应用列表、快照、日志）用 `ParcelFileDescriptor` 传，不塞进 binder 事务；描述符
  不跨调用共享，也不靠文件路径传递。
- `oneway` 方法立即返回，结果走 callback；需要随事务带回 fd 的只能是同步方法（`out
  ParcelFileDescriptor[]`）。`openTaskSnapshot`、`takeCompanionTun` 和 `resolveCompanionOwner`
  是同步方法。
- binder 事务会 dup 描述符，发送方在调用返回后关闭自己那一份。

## 10.4 Companion TUN fd 通道

三个 typed 方法只处理 TUN token、描述符和回调，不是 JSON-RPC 方法，不经过 generic dispatcher，
也不拿 exclusive gate：

| 方法 | 允许的 session | 行为 |
| --- | --- | --- |
| `offerCompanionTun(String token, in ParcelFileDescriptor tun, IDaemonCallback callback)` | companion | token 在前；传入 token 与 TUN fd；daemon 持有副本和 token，同 token 关闭新 duplicate 并保留已持有的 fd/token，不同 token 替换并关闭旧 fd |
| `String takeCompanionTun(out ParcelFileDescriptor[] fd)` | primary | 同步；传入一元素数组，写入新 duplicate；成功 frame result 为 `CompanionTunTake(token)`；无可用为 `NOT_FOUND` |
| `withdrawCompanionTun(IDaemonCallback callback)` | primary 或 companion | 释放并关闭 daemon 持有的 TUN fd |

- daemon 只有一个 companion TUN 槽位，保存 fd 与 token。`offerCompanionTun` 在持有相同 token 时
  关闭新收到的 duplicate 并保留已持有的 fd/token；token 不同时替换并关闭旧 fd；无持有时保存。
  `withdrawCompanionTun` 和 daemon 关闭/退出释放并关闭当前 fd。
- `offerCompanionTun` 不关闭调用方的 fd，`DaemonClient` 的封装同样不关闭；调用方关闭自己的
  descriptor。`takeCompanionTun` 返回的是新的 duplicate，token 在成功 frame result
  `CompanionTunTake` 的 `{token}` JSON 中；daemon 保留自己的句柄和 token，调用方关闭返回的 fd。
  两侧各自只关闭自己的副本。
- 未知 UID、同时匹配 primary 和 companion 两个 session 的 UID，或没有 attach 的调用方都是
  `PERMISSION_DENIED`。companion 的 generic 白名单不增加方法；这三个 typed 方法就是白名单的
  显式 fd 例外。
- `DaemonClient` 的封装是 `offerCompanionTun(tun, token)` 与
  `takeCompanionTun(): CompanionTunLease?`；`DaemonCompanionTunChannel` 实现
  `CompanionTunChannel`（`offer(tun, token)`、`take()`、`withdraw()`）。AIDL offer 的 token 在 fd
  前，客户端封装先传 fd 再传 token。`VpnProcessMode.forwarder` 为 true 的 Companion 每次建立主用户
  TUN 生成新的 UUID token 并保存；`CompanionTunChannel` 每 5 s 用同一 token 提交，成功后也重发以
  覆盖 daemon 重连，失败退避；在 STOP/onRevoke/onDestroy 时 withdraw（不带 token）并关闭自己的
  PFD。Primary 的 core `VpnService` 启动前和运行中每 2 s 取 lease；无 forward 且 offered 时 Attach，
  同 token 时 Discard（关闭 duplicate，不重载），token 不同时 Replace（用新 fd 重新应用 profile，
  替换第二个 TUN，保留 top-level TUN/rewriter/controller/secret），absent 且持有 fd 时 Detach，
  unavailable 或无变化时 Keep。daemon 暂时不可用不会移除已持有的 fd；top-level TUN 和 rewriter
  保持。forwarder 服务不启动 mihomo/rewriter/ConnectionOwners/LocalAdmin，也不读 profile；
  Companion App 的 BridgeProvider 只在 `resolveOwner` 查询时懒创建主用户 `ConnectionOwners`。其
  状态是 `VpnState.Running("forwarder", "", 0)`，reload 被忽略。双端状态合并/UI 未实现；真机
  token 替换、daemon 重连、fd 生命周期与真机双端路径未验证。契约见
  [contracts](../contracts.md#companion-tun-descriptor)。

## 10.5 Companion owner 查询通道

`companion-tun` 的 owner 查询由 Managed Primary 的 `ConnectionOwners` 四参路径发起，结果经
daemon 回到同一个 mihomo core：

| 方法 / 调用 | 角色 | 内容 |
| --- | --- | --- |
| `ConnectionOwners` 4 参 | Managed Primary 的 core | 收到 `Metadata.InName`；`companion-tun` 调 App 安装的 `CompanionOwnerBridgeRegistry.bridge`，`DEFAULT-TUN`/null/其他走 3 参本用户解析 |
| `DaemonCompanionOwnerBridge` | Managed Primary App | 通过 `DaemonClient.resolveCompanionOwner(protocol, source, target)` 同步查询；独立线程、5 s 超时；失败/超时返回 null，超时后该 App 进程后续查询快速返回 null |
| `resolveCompanionOwner` | daemon typed AIDL | 仅 primary session 可调用且需要 companion session；拒绝、无 companion 或无结果返回 null；不经过 generic dispatcher/exclusive gate |
| `resolveOwner` | Companion App `BridgeProvider` | daemon 打开主用户（userId 0）provider，uid 1000 调用；`owner` reply 是包名；缺失/空为无结果 |
| 主用户 `ConnectionOwners` | Companion 主 App 进程 | 用主用户 Context 的三参解析 TCP/UDP 归属；懒创建一次并常驻，close 与 provider 生命周期配对 |

- 未安装 bridge、返回 null、拒绝、缺少 companion session、失败或超时都表示 owner 未知，不回退
  到 Managed 本用户的解析结果。
- 每次查询是 daemon 线程上的一次同步 provider open/call，不是表快照。
- companion 的 generic 白名单保持 `system.hello` 和 `system.status`；typed TUN 的
  offer/withdraw/take 与 typed `resolveCompanionOwner` 都在白名单之外，按 session 角色授权。
- 双端状态合并/UI 未实现；真机 token 替换、daemon 重连、fd 生命周期、真实设备的跨用户
  provider/owner、`ConnectivityManager`/`/proc/net` 与整体路径未验证；JVM 测试不覆盖这些路径。无
  Companion 时主用户没有 VPN。契约见
  [contracts](../contracts.md#connection-owner-resolver) 与
  [contracts](../contracts.md#bridge-connection-owner-query)。
