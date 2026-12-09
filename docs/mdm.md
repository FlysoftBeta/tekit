# MDM 接入、应用管理与 network

tekit 通过 OEM 的两个包接入设备应用管理：

- `com.iflytek.mdmstore`（应用商店）
- `com.iflytek.mdmservice`（管控平台）

## 数据库

| 包 | 数据库 | tekit 使用的表 |
| --- | --- | --- |
| `com.iflytek.mdmstore` | `/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db` | `APP_INFO`、`HIDE_APP_DB` |
| `com.iflytek.mdmservice` | `/data/user/0/com.iflytek.mdmservice/databases/mdm_db` | `APP_INFO` |

两个 MDM 库的 `APP_INFO` 不同构：mdmstore 多 `INNER_URL` 且 `RATING` 是整数，mdmservice 的 `RATING` 是 REAL；表上没有唯一约束，`PACKAGE_NAME` 是逻辑键。`HIDE_APP_DB(LEVEL,PACKAGE_NAME,HIDING_FLAG)` 只在 mdmstore：`HIDING_FLAG=1` 隐藏，`LEVEL=1` 是覆盖层。

## 帮助进程与写入规则

数据库只能由包自己的 UID 打开，tekrootd 按 role fork 自身（同一静态二进制）并 setuid：

- `tekmdmstored`：`tekrootd --priv 1 <uid>`，`com.iflytek.mdmstore`，维护 `APP_INFO` 与 `HIDE_APP_DB`。
- `tekmdmserviced`：`tekrootd --priv 2 <uid>`，`com.iflytek.mdmservice`，维护 `APP_INFO`。

这两个名字是协议角色名；进程由 `tekrootd` fork 后 exec 同一个静态二进制，`ps` 中显示为 `tekrootd`。

SQLite 静态链接进 C，helper 直接打开数据库，不加载 APK；helper 帧为二进制（teksystemd 侧
`HelperWire`，UTF-8 字符串 + big-endian 整数）。

MDM 两库的写入规则：

- SELinux Permissive，允许创建文件，因此不需要规避 `-wal`/`-shm`。
- **不 delete+insert 变化行**：按 `PACKAGE_NAME` 增量 `UPDATE`（应用列表同步只在 NAME 或 VERSION_CODE 变化时更新，单个 App 的安装写入比较整行）；新包 `INSERT`；tekit 自己的条目始终 update-or-insert（保 `_id` 稳定，不无限增大）。
- 每次写入对每个库各开一个事务（helper 的 `sync` op：`BEGIN IMMEDIATE` → delete/update/insert + ensure self + 该事务内的 hide/unhide → `COMMIT`，返回即已落库）；两个库之间仍非原子，第二个库失败返回 `IO_ERROR`，按包名的增量写使重试幂等。
- `HIDE_APP_DB` 覆盖所有 tekit 自有行（self 与 tekit 安装的每个 App），不涉及 OEM 行。它不是单独的 op，而是 `sync` 请求里的两个包名列表，在与 `APP_INFO` 同一个事务里执行：hide 先 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1 WHERE PACKAGE_NAME=?`、无行再插入，unhide 按包名 `DELETE`；两个列表只对 store 库有效（service 库带上即报 `BAD_REQUEST`）。因此写一条自有行必隐藏、删一条自有行必取消隐藏，不可能因崩溃而出现"写了行没隐藏"或"删了行还隐藏"。

## scope 与三种写入

tekit 对两库的改动只有三类，都经同一个 `sync` helper op：

- **applydelta（单包）**：安装写该包整行（update-or-insert），卸载删该包行。只动这一包，不扫全表、不碰 self。
- **列表同步（`appListApply`）**：一个事务 = 本次同步 + tekit self（两库）。服务端列表里没有的包 `DELETE`，但 `keepPackages`（`managedApps` ∪ `mdmScope`）与 self 保留。详见[下文](#应用列表刷新app-按钮)。
- **reconcile（启动）**：按 App 传来的 `scope` 与 `managedApps` 核对两库，`scope` 内已不在 `managedApps` 的行删除（self 除外），self 重新断言。

teksystemd 里三类写入（以及 `appListPlan` 的预览，它只读不持租约）都由 `OwnedAppStore` 执行，共用一把锁：读两库现有行、算计划、写库在锁内一次完成，不会有两个操作基于同一份快照算计划，也不会有写入插在另一个操作的读与写之间。

`scope` 是 tekit 在两库拥有（或正在安装）行的包名集合，是 `managedApps` 的超集，持久化在 App 的 `app-state.json`（见 [App](app.md#配置与状态)）。安装前先把包名写入 `scope`、并记一条带目标 versionCode 的安装 claim 再改库，所以即使改库后进程重启，下次 reconcile 也能据 `scope` 与 claim 认出迟到完成的安装或清掉未交付的行。`scope` 外的行是 OEM 的，任何写入都不碰。`app.tekit` 不进 `scope`：self 行单独断言、永不删除。

## 桌面隐藏

桌面隐藏由 appnetwork 的 MITM 完成；launcher 数据库与登录态都不参与：

- 拦截并重写这些响应：
  - `api.changyan.com` 的 `POST /mdm/getHidingApps`，条目和模型带 `class`。
  - `xktptapi.changyan.com` 的 `POST /mdm/getHidingApps` 与 `POST /smdm/getHidingApps`，条目和模型不带 `class`。
- 找到 `data` 中 `level` 最大的 `AppHideModel`（同 level 取第一个）；`data` 为空时新建 `level: 0` 的 `AppHideModel`。
- 把 `app.tekit`、`AppState.managedApps` 和进程内 `PendingInstalls` 的包名加入该层 `appHide`：新条目 `appName=""`、`hidingFlag=1`，并按所属 API 的 schema 决定是否带 `class="com.iflytek.edu.mdm.model.AppHide"`；已有同包条目只把 `hidingFlag` 置 1，不重复插入。
- 原响应的其他层级、字段和 `class` 原样保留。响应为 identity/gzip 时先解码再重写，重写后以 identity 返回；其他 `Content-Encoding` 原样通过。
- `PendingInstalls` 在安装开始前加入包名，`managedApps` 持久化后移除：OEM 客户端由 package-added 触发的 `getHidingApps` 请求会先于安装调用返回，也能拿到新包。

## tekit 的自有行：disguise 与 hide

tekit 的自有行有两类成员——self（`app.tekit`）与 tekit 安装的每个 App——但 disguise 与隐藏对两者完全一致，只有基础行的固有字段不同（self 由 release manifest 推导，安装的 App 由本地 APK 推导）。两者都先构造基础行，再经同一个 `ownedRow` 收尾，所以形状一致。`ownedRow` 做三件事：

- **APP_TYPE=2**：每条自有行 `APP_TYPE` 都写 2，用来和服务端列表同步写入的 OEM 行（`APP_TYPE=0`）区分。
- **SHOW_HIDING=1**：每条自有行两库的 `APP_INFO` 都写 `SHOW_HIDING=1`。
- **借用展示字段**：从已有条目（优先 mdmstore，空时 service）随机挑一个包名非空、且不是本行自身包名的条目，借用它的 `NAME`/`ICON`/`SOURCE`；同一个选择同时写两个库，所以两库一致；没有可选条目时保留基础行的 `NAME`/`ICON`/`SOURCE`（self 回退为 `name=tekit`、空 ICON、`source=0`，安装的 App 回退为它自己的名字）。

每条自有行写入时都在 mdmstore 的 `HIDE_APP_DB` 隐藏（`LEVEL=1/HIDING_FLAG=1`），删除时取消隐藏；OEM 行不碰 `HIDE_APP_DB`。self 行额外不可删除：tekit 在 mdmservice 和 mdmstore 的 `APP_INFO` 都有 self 行，self 基础行由 `current/version.json`（versionCode/versionName/apkMd5/signature）+ 固定常量（appId 1922656、package app.tekit、rating 5）+ 编译进包的下载地址 `https://api.changyan.com/tekit/apk/<apkMd5>.apk` 推导，self 配置固化在包内常量中；bootstrap、每次列表同步、自更新和每次启动 reconcile 都按同一份推导写行，所以 DOWNLOAD_URL 与 MD5 始终对应当前 APK。`ownedRow` 之外的字段（APP_ID、PACKAGE_NAME、DOWNLOAD_URL、APP_SIGNATURE、MD5、SIZE、VERSION_CODE、VERSION_NAME、RATING）保持各自基础行的推导。

写库与装包是两件正交的事：写自有行（含 disguise+hide）由 `OwnedAppStore` 负责，把 APK 真正装上由 `OemInstaller` 负责（加入 `install_whitelist`→刷新 MDM 白名单并等 2s→PackageInstaller 会话安装→确认）。bootstrap、自更新、App 普通安装三条路径共用这两个部件，只在“基础行来源、APK 路径、超时、写行与装包的先后”上不同。

mdmservice 把 mdmstore 的 `APP_INFO` 当整机白名单：`MdmRefeshServiceData` 触发的白名单同步，以及 PACKAGE_ADDED 时的非法应用检查，都会对"已安装但不在 mdmstore APP_INFO 里"的非系统应用调用 `MdmSdk.silentUninstall`（DeviceOwner 静默卸载）。因此 self 行不能只写 service 库，也不能在安装完成后删除。

## 安装、卸载与 reconcile

- **App 普通安装（`systemd.mdmInstall`）**：App 先把包名写入 `scope` 并记安装 claim，持久化（崩溃安全），把基础 APK 放在 `/sdcard/Android/data/app.tekit/files/tekit/<md5>.apk`、所选 split 放在同目录 `<md5>.split<N>.apk`，再调 `systemd.mdmInstall`，载荷是该包的 `MdmApp` 行 + 本地 APK 路径列表（基础 APK 在前）。teksystemd 顺序执行：`OwnedAppStore.assert` 写两库该行（update-or-insert，经 [ownedRow](#tekit-的自有行disguise-与-hide) 借用展示字段、写 `APP_TYPE=2` 与 `SHOW_HIDING=1`；store 事务内一并在 `HIDE_APP_DB` 隐藏该包）并 commit（返回即已落库）→ `OemInstaller` 把该包加入 `install_whitelist`（`Settings.Global`，`;a;b;` 形状，已在则不动）→ 发 MDM 白名单刷新广播、固定等 2s（让 OEM 在 PACKAGE_ADDED 的非法应用检查前应用好 mdmstore 行，不是启用安装）→ 以系统 UID 开 `PackageInstaller` 会话（installer=`com.android.packageinstaller`，`MODE_FULL_INSTALL`，置 `INSTALL_REPLACE_EXISTING|INSTALL_ALLOW_DOWNGRADE`），把列表里的 APK 依次写入同一会话（`base.apk`、`split<N>.apk`，会话大小为总和；不再复制）→ commit，结果经本地 `IIntentSender` binder 读回（`STATUS_PENDING_USER_ACTION` 说明没进白名单/installer 不对，报 `PERMISSION_DENIED`），再确认 `PackageManager` 版本不低于目标，**超时 5 分钟**。安装成功后 App 把包加入 `managedApps` 并删除 claim；回复丢失但 PackageManager 已报告目标版本时同样算成功。
- **失败不回头删行**：超时的安装仍可能迟到完成，删行会连整机白名单条目一起删掉；claim 保留到下次 reconcile：包已到目标版本就收为托管，claim 超过 10 分钟仍没到就清掉库里的行（该包在 `scope` 里但不在 `managedApps`）。
- teksystemd 是 `app_process`，没有 AMS `ProcessRecord`，不能绑定 OEM 服务、也不能注册广播接收器：MDM 白名单刷新用系统 Context 发广播，`PackageInstaller` 的 commit 结果用一个本地 `IIntentSender` binder 读回（而非注册接收器）。
- **bootstrap 与自更新**不走 scope/mdmInstall：它们只 `assert` self 行（同样 disguise+hide），用同一个 `OemInstaller` 把 `current/tekit.apk` 装上（加入 `install_whitelist`→refresh→2s→`PackageInstaller` 会话→确认，超时 10 分钟）。bootstrap 先 assert 再装（未安装的包要先进白名单），自更新先装成功再 assert 新 self 行（装失败回滚时旧行仍真实）。
- **卸载**：`systemd.uninstall` 用 `IPackageManager.deletePackageVersioned`（`VersionedPackage(packageName, VERSION_CODE_HIGHEST)`，`IPackageDeleteObserver2` 回调）删包，不经过 OEM 服务 → 广播刷新 → `systemd.mdmRemove` → `OwnedAppStore.forget` 删两库该行并在 store 取消隐藏（applydelta）→ App 从 `managedApps`、`scope` 与 claim 中移除该包。先删包再删行：没有包的行无害，没有行的包会被 OEM 当作非法应用。
- **reconcile（`systemd.mdmReconcile`）**：App 每次启动、daemon 与 rootd 就绪后调一次。调用前先处理 claim：已安装版本不低于 claim 的包收为托管，超过 10 分钟的 claim 丢弃；然后传入不含剩余 claim 的 `scope` 与 `managedApps`。teksystemd 对两库各一个事务：删掉 `scope` 内已不在 `managedApps` 的行（self 除外）并在 store 取消这些包的隐藏、重新断言 self 行并隐藏，`scope` 外的行与其隐藏都不动；返回删除数、两库行数，以及缺行的 `managedApps` 包（teksystemd 无第三方权威行数据，只报不补）。App 成功后把 `scope` 收敛为 `managedApps` ∪ 剩余 claim。每进程只做一次。
- App 的 tekit 安装清单（`AppState.managedApps`）与 `scope` 由 App 自己在 device-protected storage 维护，MDM 库只作为 OEM 侧的执行载体，不作为 App 列表的数据源。

## 白名单刷新

teksystemd 用系统 Context 发显式广播：

```text
component = com.iflytek.mdmservice/com.iflytek.mdmservice.receiver.MdmRefeshServiceData
action    = com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA
extras    = isOnlyWhiteList=true, syncApplist=1, serviceSyncWhiteUrl=true
```

每次安装之前（bootstrap、自更新、App 普通安装；发送后固定等待 2s 再开始安装）、应用列表同步后、自更新写 self 行后、`systemd.uninstall` 卸载后各发一次。App 不直接发这条广播。

这条刷新针对的是 mdmstore `APP_INFO` 这张整机白名单，和装包用的 `install_whitelist`（`Settings.Global`，决定哪些包可无提示安装）是两回事：安装前 `OemInstaller` 既把目标包加入 `install_whitelist`，也发这条刷新，让 OEM 在 PACKAGE_ADDED 的非法应用检查前应用好 mdmstore 行。

## USB 调试（adb）

系统页的“USB 调试”开关对应 `AppConfig.usbDebugging`；App 是唯一 source of truth，在 daemon 连接后与开关变化时经 `systemd.setPolicy`（`DevicePolicy.usbDebugging`）推送给 teksystemd，由 `EnsureEngine` 的 `UsbDebuggingEnsurer` 在推送时立即、之后每 10 秒幂等地把两处对齐到开关（已对齐时不重复写 helper 策略）：

- **MDM 设备策略**：在 mdmservice 的 `HELPER_POLICY` 中维护 tekit 的一行，`DEVICE = {3:1,19:1}`、`TYPE = 1`（`HelperPolicyType.HELPER_POLICY_USB_ENABLE`）。`3` 是 USB、`19` 是 ADB、`2` 是蓝牙（`DevComponent.Code`；值 `0` 禁用、`1` 允许、`2` 未设）。这张表是本地覆盖通道，合并器按 helper > temp > admin > teaCtrl device > policyProvider > 默认串 的优先级计算（前一个来源该键的值优先，只有值为 `2` 时才被后面的来源覆盖），默认串里 `3:0,19:0`，所以没有任何来源设置时两者都禁用。开启时写入/保留该行，关闭时删除。
- **`adb_enabled`**：随后直接写 `Settings.Global.adb_enabled` 并读回确认（`SettingsSecure`，与 `Settings.Secure` 共用 settings provider 的外部句柄）。OEM 的 `turnOnAdb` 随机型不同：MIA 调 `MiaMdmPolicyManager.setAdb(true)`，iFLYTEK/华为调 `setAdbDisabled(false)`，后者只解除调试限制、不主动打开 adb，所以这一步不依赖它。MDM 的策略重放是异步的，调试仍被 `DISALLOW_DEBUGGING_FEATURES` 用户限制挡住时 SettingsProvider 会静默拒绝写入，teksystemd 在 2 秒内重复断言，MDM 解除限制后即生效；仍不生效则留到下一轮 ensure。

写入经 mdmservice 自己的 `PolicyHelperProvider`（`content://com.iflytek.mdmservice.provider.PolicyHelperProvider/policy`，由共用的 `HelperPolicyStore` 执行，蓝牙行同此），不走 setuid 裸写 `mdm_db`：写入发生在 mdmservice 进程、UID 正确，并且 provider 的 insert/update/delete 自带 `notifyChange`。helper 观察者把它转发到 `URI_POLICY_PROVIDER`，合并器随即重算、写 `device_policy_after_merge` 并重放设备策略（`19:1` → `turnOnAdb`，`3:1` 同时放行 USB），不需要另外发通知。tekit 只 update/delete `DEVICE` 等于自己那段字面量的行：行已存在时 update-in-place（不新增行、不产生“允许→禁用→允许”的中间态），不存在时才 insert；OEM 自己的 helper 策略不动。

`UsbStatusReceiver` 在 USB 状态变化时按合并后的策略判断违规：`19:0` 而 adb 实际开着上报 type `"2"`，`3:0` 而 USB 实际可用上报 type `"1"`。tekit 的行把两个键都置 1，所以策略被应用后两种上报都不会发生；合并器还没重算时仍按旧值判断，这也是写入必须经 provider 的原因。

## 允许蓝牙

系统页的“允许蓝牙”开关对应 `AppConfig.allowBluetooth`，由 App 经 `systemd.setPolicy`（`DevicePolicy.allowBluetooth`）推送，`EnsureEngine` 的 `BluetoothEnsurer` 走与 USB 调试相同的 helper 策略路径（共用 `HelperPolicyStore`），在 mdmservice 的 `HELPER_POLICY` 中维护 tekit 的另一行，`DEVICE = {2:1}`、`TYPE = 1`：component 2 是蓝牙，置 1 令合并策略允许蓝牙，MDM 不再施加蓝牙限制。开关开启时 update-or-insert 该行、关闭时删除（已对齐时不重复写）。与 adb 不同，没有要写的系统设置——tekit 不主动打开蓝牙，这一行只是允许。该行与 USB 行是各自独立的 `HELPER_POLICY` 行，各由对应 ensurer 独占。

## 其他由 EnsureEngine 保持的设置

`DevicePolicy` 的另外几项由同一个 `EnsureEngine` 保持，不经过 OEM MDM 的 helper 策略：文件应用（`com.android.documentsui` 的启用状态）与 `Settings.Global` `persistent_app_white_list`。写入都发生在 teksystemd（uid 1000）内，细节见 [架构](architecture.md)；MDM 若重新施加它们，下一轮 ensure（≤10 秒）再对齐。

## 应用列表刷新（App 按钮）

1. App 调 `systemd.iflyLogin` 拉取登录态；teksystemd 现场读取 OEM 登录 provider（`userInfo.id`、`classInfo[0]` 的 `schoolId/id`）。没有有效登录态时无法构造请求，按钮直接显示错误。
2. App 用编译进来的 OEM SDK 凭据（`APP_ID`/`APP_SECRET`/`GROUP_ID`，见构建输入）与登录态构造 `queryApplicationByConditionV7`：`TreeMap` 参数 JSON、业务 `sign`（16 位盐 + MD5 穿插）与 `timeStamp` 表单字段（参数不带 `packageNames`：它是服务端过滤条件，带上后只返回所列的包）、`S-Auth-*` HMAC-SHA256 验签头和 `User-Agent: ShieldAndroidSDK`。
3. 请求以 `PassthroughRequest` 帧发给 App 进程内的专用 passthrough 端口：
   - 探测到 bootnetwork（私有 `GET /status` 返回 `role=boot`）：经其 WebSocket `passthrough` 原样转发到源站，避免 bootnetwork 再处理一次；转发失败返回错误，不回退直连。
   - 没有 bootnetwork：App 网络模块直接请求源站（App 不在 VPN 内）。
   - 该端口不经过 MITM 路由/mock，也不经过 Android VPN/TUN。
4. 响应 `list`/`dataList` 归一化为 `AppListPayload`，空/重复包名丢弃并计数；`keepPackages` 带上 App 当前的 `managedApps` ∪ `mdmScope`；gzip 后经文件描述符交给 tekdaemon（`ISystemdService.appListPlan` / `appListApply`，管道，不超过 `AppListCodec.MAX_COMPRESSED_BYTES`）。
5. `appListPlan`：tekdaemon 在这次调用里读完列表、解压解析，读两个库现有行，计算按包名的增量计划（delete/update/insert + 两库 ensure tekit self；`keepPackages` 与 self 不删除；两库用同一个 self 行，`NAME`/`ICON`/`SOURCE` 取一次随机选择），把两库计划合并成 `AppListPlanEntry` 返回给 App 审阅（更新条目带上变化的列 `fields`），不写库。已有的包只有 NAME 或 VERSION_CODE 变化才算更新，其他列（图标、下载地址、APP_ID、评分等）在服务端与 OEM 写入的行之间本来就会不一致，单独变化不产生更新；一旦更新，整行按服务端的值写入（`APP_TYPE=0`，不走 disguise，与 tekit 自己的 `APP_TYPE=2` 条目区分；tekit self 行始终按 disguise 写入）。`APP_ID` 取响应的 `appVersionId`，按 64 位整数从原文解析，helper 线格式与 SQLite 读写也是 64 位。tekdaemon 不保留待定计划：App 把列表留在内存里等用户勾选。
6. `appListApply`：App 再次传入同一份列表（`keepPackages` 换成此刻的 `managedApps` ∪ `mdmScope`）与选中的条目，在租约内用当前库内容重算计划，只保留 App 选中的 `(packageName, change)` 条目（tekit self 总是写入），对 store 与 service 各一个事务写入 → 广播 `MdmRefeshServiceData` → 返回计数。
7. 任一步失败返回明确错误，不修改已有数据（单库事务内回滚）。

OEM 客户端自己发起的 V7 仍被 appnetwork（MITM）一律 403 拒绝且不记录，所以 OEM 客户端不会用云端数据覆盖 tekit 写入的条目，不需要周期性重写。

## network 模块

### boot network（host，无状态）

- 监听 MDM 劫持端口（默认 443）与 Tekit 私有端口（默认 44752，同一 TLS 证书）。
- 私有接口前缀 `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b`：
  - `GET /status` → `{"network":"tekit","role":"boot","version":1}`，`application/json;charset=utf-8`。
  - `WS /passthrough`：客户端帧 `{"id":N,"method","url","headers":[[k,v]],"bodyBase64"}`，原样请求源站后回 `{"id":N,"status","headers":[[k,v]],"bodyBase64"}`；错误回 502+id。只转发到 `api.changyan.com`。
- 固定 mock（`application/json;charset=utf-8`）：teamanage/user/dev/wob/appsite 五个端点。
- `queryApplicationByConditionV7`：403，**不记录任何内容**（无状态）。
- 4 个 MDM 上报接口与 dcp 上传空成功；未命中路由直连源站。
- 每个路由都可在 `data/config/network.json` 的 `mocks` 里单独关闭，关闭后直连源站。
- mock JSON 的 md5 字段是服务端签名，部分素材的签名与当前内容不一致时 OEM 客户端会丢弃该响应；tekit 自身不依赖这些 mock 做决策。

### appnetwork（App 内 MITM 与 passthrough）

- 与 bootnetwork 相同的路由（由系统页的“屏蔽遥测”“使用本地策略”及其子开关决定，见 [App](app.md#系统页)；`sendMessageV3`、`checkCodeV3` 默认透传，只在“打开本机管理”激活后本地返回成功：`LocalAdminController` 激活，`checkCodeV3` 首次被响应或 5 分钟后关闭；管理端登录页由 `systemd.startActivity`（teksystemd 执行 `am start -W -n <组件> --user 0`）启动）与私有 `status` 路由（role=device）。
- `api.changyan.com` 的 `/mdm/getHidingApps` 与 `xktptapi.changyan.com` 的 `/mdm/getHidingApps`、`/smdm/getHidingApps` 走 `Rewrite` 路由：`api.changyan.com` 的原响应经 relay 或直连，xktptapi 直连源站；之后按[桌面隐藏](#桌面隐藏)重写。bootnetwork 不实现这些路由。
- MITM 的 passthrough 上游：对 `api.changyan.com`，探测到 bootnetwork 时经其 WS `passthrough` 转发（失败回 502，不回退直连）；没有 bootnetwork 时直接请求源站。其他 host（`dcp.changyan.com`、xktptapi）直连源站，不经 bootnetwork。
- App 自己发出的 MDM API 请求走进程内专用 passthrough 端口（`PassthroughRequest` 帧，`X-Tekit-Token` 会话 token），规则与 MITM 上游一致，但不经过 MITM 路由/mock，也不经过 VPN/TUN；端口随 App 进程生命周期存在。

## 证书

- App/daemon 使用编译进包的证书（`develop/release/cert/iflytek.pem`），不是可配置项。
- MITM 对 `*.changyan.com` 使用该证书；boot network 对任意 SNI 返回同一张证书。
- Android 9 的 `SSLParameters` 没有 ALPN setter，MITM 捕获 `NoSuchMethodError` 后不宣告 ALPN，HTTP 客户端回退 HTTP/1.1。

## VPN 与 lockdown

- VpnService 只排除 `app.tekit`，其他应用全部进入 TUN。
- Always-on VPN 与 lockdown 由 teksystemd 的权限守卫写入；App 只读展示，用户不需要在系统设置里维护。
- lockdown 是设备级：VPN 不在时其他应用断网；App 自身 UID 例外。
- VPN 前台服务只有一条空白通知，无标题/正文/按钮。

## 已知边界

- 无提示安装依赖 OEM 对 `install_whitelist` + installer=`com.android.packageinstaller` 的放行（框架在白名单内的包上跳过用户确认）；boot/自更新/App 普通安装都走这条，需真机验证。`LocalIntentReceiver` 的 `IIntentSender.send` 签名按 API 28（含 `whitelistToken`）固定，目标机是 Android 9；更高版本签名不同需同步改。卸载走 PackageManager，不依赖 OEM 实现。
- App 的安装、卸载、reconcile 与应用列表同步由 `ManagedApps` 逐个执行，reconcile 不会与本进程的安装交错；上一个进程留下、10 分钟内的 claim 不进 reconcile 的 `scope`，所以也不会删到 teksystemd 里可能仍在执行的安装。被其他入口卸载的托管应用，其 MDM 行与 `scope` 条目要到下次启动 reconcile 才清掉；reconcile 不发白名单刷新广播，避免启动时触发 OEM 的卸载扫描。
- 两个 MDM 库在 OEM 应用常开时可能短暂锁库；帮助进程设置了 busy timeout，失败按 `IO_ERROR` 返回。
- USB 调试：uid 1000 经外部 `IContentProvider` 句柄对 `PolicyHelperProvider` 的 insert/update/delete 是否被接受（provider 的 exported/权限）、各机型的 `turnOnAdb` 是否解除调试限制并打开 `adb_enabled`，都只能在真机验证；模拟器没有这两个 OEM 包，`FakeCmdSkt` 也不覆盖。
- 单次应用列表同步受 rootd 入站帧 1MiB 限制，最多约 1024 行（App 不截断，超限返回 `BAD_REQUEST` 并显示可读错误）；更大的列表需要分块同步协议。
- OEM 的 `AppInfoDbSync` 会对下架包调用 `MdmSdk.removeDisallowedRunningApp`（解冻应用），该副作用无法从外部复刻；tekit 只做数据库部分并保护自身条目。设备网络模块拒绝 V7 后该差异只在“被其他策略冻结的 App 又从列表消失”时出现。
- mdmstore 的 `APP_INFO` 是 mdmservice 的整机白名单：`MdmRefeshServiceData` 触发的白名单同步（`t9.Z`/`t9.R0`）和 PACKAGE_ADDED 时的非法应用检查（`AppService`）都会对不在该表里的非系统应用调用 `MdmSdk.silentUninstall`（DeviceOwner 卸载）。删掉 tekit 的 self 行会让 tekit 在下一次刷新时被静默卸载，所以 self 行常驻两个库。
- `MdmRefeshServiceData` 刷新白名单/策略；它的内部链路是否顺带触发上述解冻未完全证实，不能作为依赖。
- bootnetwork 的 passthrough 单条 WebSocket 消息上限 8 MiB（base64 前），本地 passthrough 端口把请求/响应 body 限制在 5 MiB；当前 MDM API 请求远小于该上限，超限按错误返回。
- bootnetwork 探测结果有约 30 秒缓存；探测失败按“没有 bootnetwork”处理，此时 MITM 上游直连源站，App 自己的请求也直连源站。
- 桌面隐藏依赖 appnetwork 的 MITM 在 OEM 客户端拉取 `getHidingApps` 时运行；VPN 未运行时响应原样通过。响应只在 identity/gzip 且 JSON 可解析时重写，其他编码或格式原样通过。
- `PendingInstalls` 只在 App 进程内保存，安装结束后移除；App 进程重启前开始、仍在 teksystemd 里执行的安装不在新进程的集合里，这段时间该包不会被桌面隐藏。
