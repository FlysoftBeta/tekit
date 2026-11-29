# MDM 接入、应用管理与 network

tekit 通过 OEM 的三个包接入设备应用管理：

- `com.iflytek.mdmstore`（应用商店）
- `com.iflytek.mdmservice`（管控平台）
- `com.android.iflylauncher3`（桌面）：tekit 只写它的 `mdm_appInfo`，按登录用户隐藏 tekit 托管的应用

## 数据库

| 包 | 数据库 | tekit 使用的表 |
| --- | --- | --- |
| `com.iflytek.mdmstore` | `/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db` | `APP_INFO`、`HIDE_APP_DB` |
| `com.iflytek.mdmservice` | `/data/user/0/com.iflytek.mdmservice/databases/mdm_db` | `APP_INFO` |
| `com.android.iflylauncher3` | `/data/user/0/com.android.iflylauncher3/databases/stu_launcher.db` | `mdm_appInfo` |

两个 MDM 库的 `APP_INFO` 不同构：mdmstore 多 `INNER_URL` 且 `RATING` 是整数，mdmservice 的 `RATING` 是 REAL；表上没有唯一约束，`PACKAGE_NAME` 是逻辑键。`HIDE_APP_DB(LEVEL,PACKAGE_NAME,HIDING_FLAG)` 只在 mdmstore：`HIDING_FLAG=1` 隐藏，`LEVEL=1` 是覆盖层。

launcher 的 `mdm_appInfo` 按登录用户记录应用是否从桌面隐藏：

```sql
CREATE TABLE IF NOT EXISTS `mdm_appInfo` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  `userId` TEXT, `appName` TEXT, `packageName` TEXT, `hidingFlag` INTEGER NOT NULL)
```

`userId` 是 OEM 登录态里的 `userInfo.id`；tekit 写入的行 `hidingFlag=1`。表上没有唯一约束，逻辑键是 `(userId, packageName)`，`id` 必须保持稳定（有则 UPDATE，没有才 INSERT）。

## 帮助进程与写入规则

数据库只能由包自己的 UID 打开，tekrootd 按 role fork 自身（同一静态二进制）并 setuid：

- `tekmdmstored`：`tekrootd --priv 1 <uid>`，`com.iflytek.mdmstore`，维护 `APP_INFO` 与 `HIDE_APP_DB`。
- `tekmdmserviced`：`tekrootd --priv 2 <uid>`，`com.iflytek.mdmservice`，维护 `APP_INFO`。
- `teklauncherd`：`tekrootd --priv 3 <uid>`，`com.android.iflylauncher3`，维护 `mdm_appInfo`。

这三个名字是协议角色名；进程由 `tekrootd` fork 后 exec 同一个静态二进制，`ps` 中显示为 `tekrootd`。

SQLite 静态链接进 C，helper 直接打开数据库，不加载 APK；helper 帧为二进制（teksystemd 侧
`HelperWire`，UTF-8 字符串 + big-endian 整数）。

MDM 两库的写入规则：

- SELinux Permissive，允许创建文件，因此不需要规避 `-wal`/`-shm`。
- **一个事务 = 本次同步 + tekit 自己的条目**。
- **不 delete+insert 变化行**：按 `PACKAGE_NAME` 增量 `UPDATE`；新包 `INSERT`；服务端列表里没有的包 `DELETE`，但上传里的 `keepPackages`（tekit 安装的包）保留；tekit 自己的条目始终 update-or-insert（保 `_id` 稳定，不无限增大）。
- 每次同步对每个库各开一个事务；两个库之间仍非原子，第二个库失败返回 `IO_ERROR`，按包名的增量写使重试幂等。
- `HIDE_APP_DB` 只针对 `app.tekit`：先 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1 WHERE PACKAGE_NAME=?`，无行再插入。

launcher 的写入规则：

- 登录用户变化：App 拉取新登录态后，对**每个** managed app 在该 `userId` 下 update-or-insert，`hidingFlag=1`；这是全量兜底路径。
- 新增 App：App 只对当前登录用户尽力插入一行，失败只记录；下一次登录变化的全量写入会补齐。
- 卸载或托管清单丢弃包：只按 `packageName` 删除**所有** `userId` 的行，不依赖登录态；launcher 包或库/表不存在视为 0 行删除（成功），helper/rootd 暂时不可用返回错误，App 在下次 daemon 连接时重试。
- `CREATE TABLE IF NOT EXISTS` 在 helper 的事务内执行；库文件不存在时 ensure 返回 `NOT_FOUND`（App 尽力处理），remove 视为成功。
- App 持有 OEM 登录 provider 的 `ContentObserver`；teksystemd 每次按需现场读取登录态，不缓存。provider 数据缺失/无效（如登出）返回空状态，不抛错。

## tekit 自身的条目

tekit 在两个 MDM 库的 `APP_INFO` 都有条目，`SHOW_HIDING=1`，并在 mdmstore 的 `HIDE_APP_DB` 中隐藏。self 记录由 `current/version.json`（versionCode/versionName/apkMd5/signature）+ 固定常量（appId 1922656、name tekit、package app.tekit、rating 5）+ 编译进包的下载地址 `https://api.changyan.com/tekit/apk/<apkMd5>.apk` 推导，self 配置固化在包内常量中。bootstrap、每次列表同步和自更新都写同一行，所以 DOWNLOAD_URL 与 MD5 始终对应当前 APK。

## 安装与卸载

- `silentInstall`（boot、自更新与 App 普通安装）：teksystemd 先把 `current/tekit.apk` 复制到 `/sdcard/Download/tekit.apk`，再向导出的 `com.iflytek.mdmservice/.receiver.MdmSilentInstallReceiver` 发显式广播，action `com.iflytek.mdm.intent.ACTION_SILENT_INSTAll`，extras `package=com.iflytek.mdmstore`（receiver 的 trusted 包，不校验 `sign`）、`path=/sdcard/Download/tekit.apk`、`installPkg=app.tekit`（iFLYTEK 品牌必填）；`PackageManager` 检测到目标版本后删除该 APK。teksystemd 是 `app_process`，没有 AMS `ProcessRecord`，不能绑定 OEM 服务。App 的普通安装先把 APK 放在 `/sdcard/Android/data/app.tekit/files/tekit/<md5>.apk`，再调 `systemd.mdmInstall` 复用同一条广播路径。
- 卸载由 `systemd.uninstall` 完成：teksystemd 用 `IPackageManager.deletePackageAsUser` 删除目标包，不经过 OEM 服务。App 随后从 `managedApps` 移除该包，launcher 同步按包名删除所有用户的隐藏行。
- App 的 tekit 安装清单（`AppState.managedApps`）由 App 自己在 device-protected storage 维护，MDM 库与 launcher 库只作为 OEM 侧的执行载体，不作为 App 列表的数据源。

## 白名单刷新

teksystemd 用系统 Context 发显式广播：

```text
component = com.iflytek.mdmservice/com.iflytek.mdmservice.receiver.MdmRefeshServiceData
action    = com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA
extras    = isOnlyWhiteList=true, syncApplist=1, serviceSyncWhiteUrl=true
```

bootstrap 写库后、应用列表同步后、自更新写 self 行后、`systemd.mdmInstall` 安装完成后、`systemd.uninstall` 卸载后各发一次。App 不直接发这条广播。

## 应用列表刷新（App 按钮）

1. App 调 `systemd.iflyLogin` 拉取登录态；teksystemd 现场读取 OEM 登录 provider（`userInfo.id`、`classInfo[0]` 的 `schoolId/id`）。没有有效登录态时无法构造请求，按钮直接显示错误。
2. App 用编译进来的 OEM SDK 凭据（`APP_ID`/`APP_SECRET`/`GROUP_ID`，见构建输入）与登录态构造 `queryApplicationByConditionV7`：`TreeMap` 参数 JSON、业务 `sign`（16 位盐 + MD5 穿插）与 `timeStamp` 表单字段（参数不带 `packageNames`：它是服务端过滤条件，带上后只返回所列的包）、`S-Auth-*` HMAC-SHA256 验签头和 `User-Agent: ShieldAndroidSDK`。
3. 请求以 `PassthroughRequest` 帧发给 App 进程内的专用 passthrough 端口：
   - 探测到 bootnetwork（私有 `GET /status` 返回 `role=boot`）：经其 WebSocket `passthrough` 原样转发到源站，避免 bootnetwork 再处理一次；转发失败返回错误，不回退直连。
   - 没有 bootnetwork：App 网络模块直接请求源站（App 不在 VPN 内）。
   - 该端口不经过 MITM 路由/mock，也不经过 Android VPN/TUN。
4. 响应 `list`/`dataList` 归一化为 `AppListPayload`，空/重复包名丢弃并计数；`keepPackages` 带上 App 当前的 `managedApps`；gzip 后分块上传给 tekdaemon（`systemd.appListBegin/Chunk`）。
5. `systemd.appListPlan`：tekdaemon 解压解析，读两个库现有行，计算按包名的增量计划（delete/update/insert + ensure tekit self；`keepPackages` 与 self 不删除），把两库计划合并成 `AppListPlanEntry` 返回给 App 审阅（更新条目带上值不同的列 `fields`），不写库。比较的列是 APP_ID、NAME、ICON、PACKAGE_NAME、DOWNLOAD_URL、APP_SIGNATURE、MD5、SIZE、VERSION_CODE、VERSION_NAME、RATING、SHOW_HIDING、SOURCE；`APP_ID` 取响应的 `appVersionId`，按 64 位整数从原文解析，helper 线格式与 SQLite 读写也是 64 位；mdmstore 的 `RATING` 是 INTEGER 列，比较前把期望值截断成整数。待定计划只在内存里，下一次 `appListBegin` 丢弃。
6. `systemd.appListApply`：用当前库内容重算计划，只保留 App 选中的 `(packageName, change)` 条目（tekit self 总是写入），对 store 与 service 各一个事务写入 → 广播 `MdmRefeshServiceData` → 返回计数。无论成败，待定计划都被消费。
7. 任一步失败返回明确错误，不修改已有数据（单库事务内回滚）。

OEM 客户端自己发起的 V7 仍被 appnetwork（MITM）一律 403 拒绝且不记录，所以 OEM 客户端不会用云端数据覆盖 tekit 写入的条目，不需要周期性重写。

## network 模块

### boot network（host，无状态）

- 监听 MDM 劫持端口（默认 443）与 Tekit 私有端口（默认 44752，同一 TLS 证书）。
- 私有接口前缀 `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b`：
  - `GET /status` → `{"network":"tekit","role":"boot","version":1}`，`application/json;charset=utf-8`。
  - `WS /passthrough`：客户端帧 `{"id":N,"method","url","headers":[[k,v]],"bodyBase64"}`，原样请求源站后回 `{"id":N,"status","headers":[[k,v]],"bodyBase64"}`；错误回 502+id。只转发到 `api.changyan.com`。
- 固定 mock（`application/json;charset=utf-8`，可逐项关闭）：teamanage/user/dev/wob/appsite 五个端点。
- `queryApplicationByConditionV7`：一律 403，**不记录任何内容**（无状态）。
- 其余既有 MDM 路由空成功；未命中路由直连源站。
- mock JSON 的 md5 字段是服务端签名，部分素材的签名与当前内容不一致时 OEM 客户端会丢弃该响应；tekit 自身不依赖这些 mock 做决策。

### appnetwork（App 内 MITM 与 passthrough）

- 同样的 5 个 mock（App 设置逐项开关）与私有 `status` 路由（role=device）。
- MITM 的 passthrough 上游：对 `api.changyan.com`，探测到 bootnetwork 时经其 WS `passthrough` 转发（失败回 502，不回退直连）；没有 bootnetwork 时直接请求源站。`dcp.changyan.com` 的请求永远不会转发出去。
- App 自己发出的 MDM API 请求走进程内专用 passthrough 端口（`PassthroughRequest` 帧，`X-Tekit-Token` 会话 token），规则与 MITM 上游一致，但不经过 MITM 路由/mock，也不经过 VPN/TUN；端口随 App 进程生命周期存在。
- catalogs 为空不影响 VPN 与 network 模块。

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

- OEM `silentInstall` 的厂商实现随 ROM 分支不同；boot/自更新/App 普通安装依赖 `MdmSilentInstallReceiver` 的 trusted package 行为和 `/sdcard/Download/tekit.apk` 对 mdmservice 可读，需真机验证。卸载走 PackageManager，不依赖 OEM 实现。
- 两个 MDM 库在 OEM 应用常开时可能短暂锁库；帮助进程设置了 busy timeout，失败按 `IO_ERROR` 返回。
- 单次应用列表同步受 rootd 入站帧 1MiB 限制，最多约 1024 行（App 不截断，超限返回 `BAD_REQUEST` 并显示可读错误）；更大的列表需要分块同步协议。
- OEM 的 `AppInfoDbSync` 会对下架包调用 `MdmSdk.removeDisallowedRunningApp`（解冻应用），该副作用无法从外部复刻；tekit 只做数据库部分并保护自身条目。设备网络模块拒绝 V7 后该差异只在“被其他策略冻结的 App 又从列表消失”时出现。
- `MdmRefeshServiceData` 刷新白名单/策略；它的内部链路是否顺带触发上述解冻未完全证实，不能作为依赖。
- bootnetwork 的 passthrough 单条 WebSocket 消息上限 8 MiB（base64 前），本地 passthrough 端口把请求/响应 body 限制在 5 MiB；当前 MDM API 请求远小于该上限，超限按错误返回。
- bootnetwork 探测结果有约 30 秒缓存；探测失败按“没有 bootnetwork”处理，此时 MITM 上游直连源站，App 自己的请求也直连源站。
- OEM launcher 的 `mdm_appInfo` 是否被 launcher 自身重建、以及写库后是否需要额外刷新信号，需真机验证；tekit 在每次登录变化和 daemon 可用（连接建立、tekrootd 替换）时重新全量 ensure 作为兜底。
- 自更新交接期间新 daemon 可能先对着旧 `tekrootd` 运行：launcher helper 的请求在旧二进制上返回 `BAD_REQUEST`，rootd 换新后 App 的 daemon 可用触发会自动重试全量 ensure。
