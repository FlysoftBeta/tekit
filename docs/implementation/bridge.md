# Bridge 实现

Daemon 通过 App 的 ContentProvider 交付服务 Binder。App 通过该 Binder 发起通用 RPC 或调用类型化接口。通用方法、JSON 和错误码见 [protocol.md](protocol.md)，平台约束见 [Bridge primitive](../primitives/10-bridge.md) 和 [Provider primitive](../primitives/01-provider.md)。

## 连接方向与会话

Daemon 通过 `IActivityManager.getContentProviderExternal` 打开目标用户的 `BRIDGE_AUTHORITY`。两条连接各自维护 Provider Binder 的死亡监听。

| 连接 | Provider 所在用户与应答用户 | Daemon 发布的会话 |
| --- | --- | --- |
| Primary (Managed Profile) | Daemon 的 managed target | `session` |
| Companion (Main User) | 用户 0 | `companionSession` |

Daemon 在发布 Primary 会话、完成 `firstSession` 并建立包服务、安装器和 Ensure 资源后启动 Companion 连接。Daemon 在未收到有效应答时每 1 秒重试，连接后等到 Provider Binder 死亡再重连。App 侧 `DaemonRegistry` 跟踪当前 Binder 和接入代次。重复附着以及交接中的存活 Binder 恢复为当前绑定时，都会取得新的代次。Primary 在本次接入完成 [握手](app.md#daemon-握手与-companion-设置) 后才开放业务 RPC。Companion 使用本侧会话打开固定的 Dock 入口。

## Attach 请求

[`BridgeProvider`](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt) checks the actual Binder caller for `SYSTEM_UID` before reading the attach request. The caller supplies its process identity in the same synchronous call.

| Bundle field | Type | Requirement |
| --- | --- | --- |
| `daemon` | Binder | `IDaemonService` |
| `versionCode` | Int | The Daemon build must match the running app's `BuildConfig.VERSION_CODE` to establish a session. |
| `pid` | Int | Positive and equal to the Binder caller's PID. |
| `uid` | Int | Equal to the Binder caller's UID. |

After verifying the caller and running APK, the provider replies with only the app's version code if the Daemon version is missing or mismatched. A full reply requires an assembled app runtime. Primary must still be the selected work profile with management authority. Companion must run in Main User.

The provider checks eligibility before preparing the full reply and again before registering the Binder. This covers changes during the initial APK digest calculation. `DaemonRegistry.isAttaching()` reports the in-flight operation.

## Attach 回复

| Bundle 字段 | 类型 | 含义 |
| --- | --- | --- |
| `packageManager` | Binder | `IPackageManager` |
| `packageInstaller` | Binder | `IPackageInstaller` |
| `windowManager` | Binder | `window` 服务 |
| `activityTaskManager` | Binder? | `activity_task` 服务，Android 9 可缺省 |
| `usageStatsManager` | Binder | `usagestats` 服务 |
| `appUid`、`userId` | Int | App UID 和所属用户 |
| `packageName` | String | App 包名 |
| `sourceDir` | String | 已安装 APK 路径 |
| `processSourceDir` | String | Provider 创建时捕获的运行中 APK 路径 |
| `versionCode`、`versionName` | Int、String | App 进程的编译版本码和已安装版本名 |
| `signature`、`md5` | String | 签名证书字节的 MD5 与已安装 APK 的 MD5 |
| `size` | Long | 已安装 APK 字节数 |

Provider 按 APK 路径和大小在进程内复用文件摘要。`activityTaskManager` 可缺省。Daemon 先比较回复的 `versionCode` 是否等于 `DaemonVersion.code`，再校验 `appUid` 非负、`userId` 等于预期用户、运行中和已安装的 APK 路径相符，并读取系统服务和 APK 元数据。回复缺少必填项或校验失败时，Daemon 按 `PROTOCOL` 处理并重试。校验通过后，正式连接循环才发布 `AppSession`。

交接时，`AppBridge.announce` 在取得实例锁前向 Primary 交付 Binder，间隔 200 毫秒重试，调用窗口为 30 秒。它返回 `ANSWERED`、`PERSISTENT` 或 `NO_ANSWER`。若 Provider 报告运行中 APK 已被替换，普通进程最多结束一次后重试，persistent 进程由 Daemon 取得锁后重建。交接流程见 [daemon.md](daemon.md)。

### App-side Binder replacement

[`DaemonRegistry`](../../app/src/main/kotlin/app/tekit/ipc/DaemonRegistry.kt) selects the most recently attached Binder and listens for its death. If it dies, the registry restores the most recent surviving Binder. Each selection gets a new generation, including a return to the same Binder. When the last Binder dies the registry reports a disconnection. A superseded Binder can die without changing the current selection.

The [Android instrumentation test](../../app/src/androidTest/kotlin/app/tekit/ipc/DaemonRegistryInstrumentedTest.kt) binds two nonexported Debug services in separate processes. Each service returns an inert Binder and exits its own process on unbind. The test exercises Android death notifications and generation changes in the app registry. Daemon authentication and socket handoff have separate checks.

## 通用调用与权限

Daemon 以 Binder UID 匹配已发布会话。只匹配 Primary 得到 `PRIMARY`，只匹配 Companion 得到 `COMPANION`，同时匹配或均未匹配得到 `PERMISSION_DENIED`。Primary 可调用全部通用方法，`dock.open` 专属于 Companion。Companion 的通用调用仅限 `system.hello`、`system.status`、`dock.open`，文件调用返回 `PERMISSION_DENIED`。

`DaemonServer` 先等待首个 Primary 会话，最长 20 秒，再校验调用角色、方法名、方法权限和文件描述符。需要独占的方法最多等待 5 秒，未取得独占时返回 `UNAVAILABLE`。之后解析参数、调用处理器，关闭通用调用接收的描述符，再发送回调。Companion 的 Dock 跳转只在限定窗口重试 `UNAVAILABLE`、`DISCONNECTED` 和 `PERMISSION_DENIED`。每次 `dock.open` 仍需满足调用角色和固定目标校验。

`DaemonClient` 使用 `WireJson` 编码参数和解码结果。每次调用固定选中的接入，并在发送前和接收结果时核对代次。过期接入的回调按 `DISCONNECTED` 处理，已发送的操作可能已经执行。回调最多交付一次结果。通用调用默认等待 30 秒，Binder 死亡返回 `DISCONNECTED`，未收到回复返回 `TIMEOUT`，错误帧保留原始错误码。发送端在调用结束后关闭自己的文件描述符副本。

## AIDL 接口

`IDaemonService` 按以下顺序声明事务。类型化接口各自校验调用角色，与通用 `Handlers` 的方法表及独占机制分别执行。

| 顺序 | 方法 | 回复 | 授权 |
| --- | --- | --- | --- |
| 1 | `oneway call(method, paramsJson, callback)` | 一次回调帧 | 按通用方法权限 |
| 2 | `oneway callWithFile(method, paramsJson, in fd, callback)` | 一次回调帧 | Primary |
| 3 | `oneway callWithFiles(method, paramsJson, in fd[], callback)` | 一次回调帧 | Primary |
| 4 | `String openTaskSnapshot(taskId, out fd[1])` | 编码帧和数组中的描述符 | Primary |
| 5 | `oneway startLogStream(in fd, callback)` | 流结束帧 | Primary |
| 6 | `oneway startDmesgStream(in fd, callback)` | 流结束帧 | Primary |
| 7 | `oneway startLogcatDump(in fd, callback)` | 流结束帧 | Primary |

`IDaemonCallback.onFrame(frame)` 是 `oneway`，携带编码后的 `response` 或 `failure`。缺少回调时 Daemon 丢弃请求并关闭已接收的描述符。同步返回描述符的事务要求长度为 1 的输出数组，接收方关闭返回的描述符。

For a task snapshot, Daemon returns a success frame with ID 0 and an empty result. A worker writes a JPEG at quality 85 to the pipe. Missing snapshots return `NOT_FOUND`. Primary shares one snapshot worker across Dock sessions. If a call times out after three seconds, Primary disables further snapshot reads in that process.

Dock takes ownership of a returned descriptor only for a successful reply from the current attachment. The client closes descriptors from missing, malformed or failed replies, superseded attachments and late replies after timeout or interruption. The [Android descriptor tests](../../app/src/androidTest/kotlin/app/tekit/ipc/TaskSnapshotInstrumentedTest.kt) use real pipes and synthetic task replies.

日志事务对应持续 logcat、一次 dmesg 和一次 logcat dump。收到有效调用后，`LogStreams` 接管 Daemon 端 sink，复制输出、关闭描述符并等待子进程结束，最后交付一帧。App 在 Binder 调用返回后关闭该 sink 的 App 端副本。

## Cross-profile handoff

Primary's Network action “连接 Companion” begins with [status sharing](#profile-status-sharing). If a status sharing grant is already active, Primary reuses it and proceeds directly to the [VPN handoff](#跨资料-vpn-会话). Otherwise, Primary waits for successful status sharing acceptance before starting the VPN handoff. “开始共享” starts only the status sharing handoff and opens the status sharing page in Companion on success. The combined flow returns to Primary's Network page.

Each handoff uses its channel's own cross-profile Intent filter, receiving Activity and persistable URI read grant. Both receivers require the signature permission `app.tekit.permission.CROSS_PROFILE_BRIDGE`. Android handles routing and can show a system chooser. Companion validates and accepts each grant on arrival. The two grants are independently revocable and work without Daemon. VPN startup follows the saved switch and Android's local policy.

[`ProfileStatusSharingActivity`](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusSharingActivity.kt) checks the outgoing grant in `:status_sharing`. For a new grant, it matches the Android result to the outstanding request and verifies persisted read access before reporting success. The Network screen then checks Primary's management authority and starts the [VPN handoff](../../app/src/main/kotlin/app/tekit/vpn/CompanionVpnAuthorization.kt) from the main process if the session is disconnected. Canceling the status request ends the action. If only the VPN handoff fails, the status grant stays valid for the next attempt.

## 跨资料 VPN 会话

The VPN channel exchanges live Binder endpoints for TUN handoff and Main User connection owner lookups.

Primary registers a Managed Profile to Main User Intent filter as Profile Owner. The `app.tekit.vpn.AUTHORIZE_COMPANION` Intent carries a persistable read grant for exactly `content://<profileUser>@app.tekit.vpn-session/connect/<profileUser>`. The VPN provider is unexported. Companion checks the incoming grant, persists it and records the source user.

Both sides check the [work profile pointer](protocol.md#工作资料指针) when establishing and using the session. If the selected profile changes or becomes unavailable, the session closes. Companion can reconnect with the same grant when its source profile becomes available and matches the pointer again.

Companion 以 `connect-vpn-session` 调用 Provider，参数为本次会话的 UUID nonce，`endpoint` 携带 Companion Binder。Primary 核对来源包、Binder UID、对应用户和持久化授权，并以 `authenticate(nonce, primary)` 回调交换端点，核验 `isActive(nonce)` 后应答 `proof`。Companion 核对 nonce 和 Primary 状态后发布连接成功。双方按对端用户和 app ID 校验 Binder 调用身份，并复查资料与 URI 授权。会话端点监视 Binder 死亡。Companion 每 2 秒检查或刷新状态，距最后有效回应 6 秒时会话过期。主动断开时，Primary 撤销 URI 授权，或由 Companion 释放其持久化读授权并清理已保存的来源用户。

| 接口 | 方法 | 结果 |
| --- | --- | --- |
| `IPrimaryVpnEndpoint` | `status(nonce)` | `coreTun` 为 `stopped`、`ready` 或当前会话的挂载 token，`vpnWanted` 为 `1`、`0` 或 `-1`（未知） |
| `ICompanionVpnEndpoint` | `authenticate(nonce, primary)`、`isActive(nonce)` | 交握回应、会话存活校验 |
| `ICompanionVpnEndpoint` | `take(out String[] token)` | 一份 TUN fd 副本，token 通过长度为 1 的数组返回 |
| `ICompanionVpnEndpoint` | `resolve(protocol, source, sourcePort, target, targetPort)` | Main User 的包名或 `null`，支持 TCP 与 UDP，地址参数为 IPv4 或 IPv6 字节 |

Companion 的 VPN 服务拥有原始 TUN，Companion 会话持有一个发布副本。token 由会话 nonce 与 TUN UUID 组成。同 token 重复发布复用会话持有的副本，替换和撤回会关闭该副本。会话结束、Core 停止或开启意图失效时，Companion 清理发布。Primary 负责接收的副本，未挂载的副本由服务关闭，已移交的副本由原生监听器负责关闭。Main User 的 owner 查询要求当前会话有已发布的租约。启动、确认和失效处理见 [VPN 运行时](vpn-runtime.md)。

<a id="profile-status-sharing"></a>

## 跨资料状态共享

Both sides use the [work profile pointer](protocol.md#工作资料指针) saved by Bootstrap. Primary can share and serve preferences only for the selected profile. Companion accepts and reads a grant only from that profile. If the pointer is unreadable, malformed or selects another profile, the Primary page closes and Companion hides the preferences. Companion can revoke the grant while the source is unavailable. Restoring the pointer lets both sides reuse an existing valid grant.

Primary sends `app.tekit.status.AUTHORIZE_COMPANION` through the Android parent-profile forwarder. It requires exactly one system forwarder and includes a persistable read grant for `content://<profileUser>@app.tekit.status-sharing/preferences/<profileUser>/<uuid>`. Companion checks the calling component, source profile, local role, grant flags and URI before persisting the grant and querying Primary.

The first authorized query completes the handoff even if Primary returns an empty cursor. An outstanding request expires after two minutes. When the Activity result arrives, Primary clears any pending request for that attempt. Companion retains the in-flight operation in a ViewModel across rotation and cancels it if management access is lost.

### Automatic Activation preference read

After confirming Daemon absence, Companion's worker calls `readSharedPrimaryPreferences(context)` in Main User. The local `ProfileStatusProvider` in `:status_sharing` accepts this call only from the local app's UID and package. It serializes background reads through a [CompanionStatusReader](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusReader.kt). Each read checks the selected profile, management authority and current grant before and after fetching the saved values from Primary.

An automatic attempt requires an explicit on value from that fresh read. An absent, expired or revoked grant, an unavailable profile or an unreadable preference blocks the attempt. Companion uses the existing grant and performs the read without opening a page or asking for a separate grant. Daemon and the VPN channel can both be offline.

### Read-only Binder

Companion queries Primary's unexported `ProfileStatusProvider` through the exact URI grant. The cursor contains the first saved values. Its extras carry [`IPrimaryStatusReader`](../../app/src/main/aidl/app/tekit/sharing/IPrimaryStatusReader.aidl) under `app.tekit.status.reader`. Companion closes the cursor and uses `readPreferences()` for subsequent reads on that grant. The foreground page and the local Provider each retain their own Binder. Only the foreground page observes changes. Both readers fetch fresh values on every request and discard the Binder on a failed read. Daemon and the VPN session can both be offline.

The endpoint binds the first query's URI and caller UID. Each Binder call checks the actual caller. Before and after reading the preferences, Primary verifies the Main User package and app ID, profile selection, management authority, unlock state, URI and Android read grant. Companion checks the grant and profile before displaying the values. If a cached endpoint throws `DeadObjectException`, Companion queries the same authorized URI once during that request. A denial or invalid response ends the read. Revocation also invalidates existing Binder references.

Primary signals changes to either saved preference with `ContentResolver.notifyChange` on `content://app.tekit.status-sharing/preferences/<profileUser>`. The notification contains neither the UUID nor any preference value. Companion observes only the full URI it received from Android. A notification requests a fresh authorized read. The next periodic check also covers lost notifications and revocation.

The initial query uses a null projection and no selection. The cursor columns and Binder `long[]` use the same field order.

| 列 | 值 | 来源 |
| --- | --- | --- |
| `auto_activation_preference` | 整数 `0` 或 `1` | `config.autoActivation` |
| `vpn_switch_preference` | 整数 `0` 或 `1` | `vpnWanted` |

A valid response contains a single row with two columns or an array of two elements. If the record is temporarily unavailable, the initial query returns an empty cursor carrying the endpoint, and the Binder returns an empty array. Companion reports temporary unavailability for a paused or locked profile, lost connection, missing endpoint or malformed response. It can acquire another endpoint using the same URI after recovery. If the URI or the persisted grant is missing, Companion shows setup instructions. See [shared preference records](state.md#shared-preference-record).

### 撤销

两侧各自在设备保护存储的 `status-sharing` SharedPreferences 中保存授权记录。撤销时先禁止本侧使用授权，再释放 Android 权限。Primary 清除确认标志和申请期限，使 Provider 拒绝该 URI 的查询，随后调用 `revokeUriPermission`。Companion 把 URI 移入待释放记录，停止显示偏好，再释放持久读授权。未完成的接收申请也按此顺序清理。

Each side clears the URI after a successful release and keeps it for retry if release fails. The peer rechecks the grant on its next refresh. Revoking status sharing leaves the VPN channel connected.

## 升级与代码入口

- AIDL 新事务追加到接口末尾。同步描述符调用保留长度为 1 的数组。
- Attach Bundle、RPC 和 AIDL 随同一 APK 发布。变更契约时同步更新调用端和实现端。
- 新通用方法需要匹配的 `Methods`、序列化器和处理器。需要独占时更新 `MutatingMethods`。Companion 方法白名单、专属方法集和类型化角色矩阵分别维护。
- 通用文件调用由双方各自关闭收到或持有的副本。日志描述符在返回前交给 `LogStreams`。

| 路径 | 职责 |
| --- | --- |
| [BridgeProvider.kt](../../app/src/main/kotlin/app/tekit/BridgeProvider.kt)、[DaemonRegistry.kt](../../app/src/main/kotlin/app/tekit/ipc/DaemonRegistry.kt) | App 端接入、回复及 Binder 登记 |
| [DaemonClient.kt](../../app/src/main/kotlin/app/tekit/ipc/DaemonClient.kt) | App 端 RPC、超时和描述符生命周期 |
| [AppBridge.kt](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridge.kt)、[AppBridgeTargets.kt](../../daemon/src/main/kotlin/app/tekit/daemon/AppBridgeTargets.kt)、[AppSession.kt](../../daemon/src/main/kotlin/app/tekit/daemon/AppSession.kt) | Daemon 端连接、预期用户、回复校验及会话 |
| [DaemonServer.kt](../../daemon/src/main/kotlin/app/tekit/daemon/DaemonServer.kt)、[SessionAccess.kt](../../daemon/src/main/kotlin/app/tekit/daemon/SessionAccess.kt) | 调度、独占、权限与类型化接口 |
| [CrossProfileVpnSession.kt](../../vpn/src/main/kotlin/app/tekit/vpn/CrossProfileVpnSession.kt)、[IPrimaryVpnEndpoint.aidl](../../vpn/src/main/aidl/app/tekit/vpn/IPrimaryVpnEndpoint.aidl)、[ICompanionVpnEndpoint.aidl](../../vpn/src/main/aidl/app/tekit/vpn/ICompanionVpnEndpoint.aidl) | 跨资料 VPN 会话与事务 |
| [PrimaryStatusSharing.kt](../../app/src/main/kotlin/app/tekit/sharing/PrimaryStatusSharing.kt)、[ProfileStatusProvider.kt](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusProvider.kt) | Primary 发起授权、校验请求、读取产品记录和撤销授权 |
| [CompanionStatusSharing.kt](../../app/src/main/kotlin/app/tekit/sharing/CompanionStatusSharing.kt) | Companion 接受授权、查询并校验偏好、释放读权限 |
| [ProfileStatusAccess.kt](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusAccess.kt)、[ProfileStatusContract.kt](../../app/src/main/kotlin/app/tekit/sharing/ProfileStatusContract.kt) | 两端共用的身份、URI、授权检查与偏好格式 |
| [IDaemonService.aidl](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonService.aidl)、[IDaemonCallback.aidl](../../bridge/src/main/aidl/app/tekit/bridge/IDaemonCallback.aidl) | Binder 事务 |
