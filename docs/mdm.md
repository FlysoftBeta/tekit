# MDM 接入、应用管理与 network

tekit 通过 OEM 的两个 MDM 应用接入设备应用列表与应用安装：

- `com.iflytek.mdmstore`（应用商店）
- `com.iflytek.mdmservice`（管控平台）

## 数据库

| 包 | 数据库 | tekit 使用的表 |
| --- | --- | --- |
| `com.iflytek.mdmstore` | `/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db` | `APP_INFO`、`HIDE_APP_DB` |
| `com.iflytek.mdmservice` | `/data/user/0/com.iflytek.mdmservice/databases/mdm_db` | `APP_INFO` |

两个库的 `APP_INFO` 不同构：mdmstore 多 `INNER_URL` 且 `RATING` 是整数，mdmservice 的 `RATING` 是 REAL；表上没有唯一约束，`PACKAGE_NAME` 是逻辑键。`HIDE_APP_DB(LEVEL,PACKAGE_NAME,HIDING_FLAG)` 只在 mdmstore：`HIDING_FLAG=1` 隐藏，`LEVEL=1` 是覆盖层。

## 帮助进程与写入规则

数据库只能由包自己的 UID 打开，tekrootd 按 role fork 自身（同一静态二进制）并 setuid：

- `tekmdmstored`：`tekrootd --priv 1 <uid>`，`com.iflytek.mdmstore`，维护 `APP_INFO` 与 `HIDE_APP_DB`。
- `tekmdmserviced`：`tekrootd --priv 2 <uid>`，`com.iflytek.mdmservice`，维护 `APP_INFO`。

这两个名字是协议角色名；进程由 `tekrootd` fork 后 exec 同一个静态二进制，`ps` 中显示为 `tekrootd`。

SQLite 静态链接进 C，helper 直接打开数据库，不加载 APK；helper 帧为二进制（teksystemd 侧
`HelperWire`，UTF-8 字符串 + big-endian 整数）。

写入规则：

- SELinux Permissive，允许创建文件，因此不需要规避 `-wal`/`-shm`。
- **一个事务 = 本次同步 + tekit 自己的条目**。
- **不 delete+insert 变化行**：按 `PACKAGE_NAME` 增量 `UPDATE`；新包 `INSERT`；消失的包 `DELETE`；tekit 自己的条目始终 update-or-insert（保 `_id` 稳定，不无限增大）。
- 每次同步对每个库各开一个事务；两个库之间仍非原子，第二个库失败返回 `IO_ERROR`，按包名的增量写使重试幂等。
- `HIDE_APP_DB` 只针对 `app.tekit`：先 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1 WHERE PACKAGE_NAME=?`，无行再插入。

## tekit 自身的条目

tekit 在两个库的 `APP_INFO` 都有条目，`SHOW_HIDING=1`，并在 mdmstore 的 `HIDE_APP_DB` 中隐藏。self 记录由 `current/version.json`（versionCode/versionName/apkMd5/signature）+ 固定常量（appId 1922656、name tekit、package app.tekit、rating 5）+ 编译进包的下载地址 `https://api.changyan.com/tekit/apk/<apkMd5>.apk` 推导，self 配置固化在包内常量中。bootstrap、每次列表同步和自更新都写同一行，所以 DOWNLOAD_URL 与 MD5 始终对应当前 APK。

## 安装与卸载

- `silentInstall`（boot、自更新与 App 普通安装）：teksystemd 先把 `current/tekit.apk` 复制到 `/sdcard/Download/tekit.apk`，再向导出的 `com.iflytek.mdmservice/.receiver.MdmSilentInstallReceiver` 发显式广播，action `com.iflytek.mdm.intent.ACTION_SILENT_INSTAll`，extras `package=com.iflytek.mdmstore`（receiver 的 trusted 包，不校验 `sign`）、`path=/sdcard/Download/tekit.apk`、`installPkg=app.tekit`（iFLYTEK 品牌必填）；`PackageManager` 检测到目标版本后删除该 APK。teksystemd 是 `app_process`，没有 AMS `ProcessRecord`，不能绑定 OEM 服务。App 的普通安装先把 APK 放在 `/sdcard/Android/data/app.tekit/files/tekit/<md5>.apk`，再调 `systemd.mdmInstall` 复用同一条广播路径。
- 卸载由 `systemd.uninstall` 完成：teksystemd 用 `IPackageManager.deletePackageAsUser` 删除目标包，不经过 OEM 服务。
- App 的 tekit 安装清单（`AppState.managedApps`）由 App 自己在 device-protected storage 维护，MDM 库只作为 OEM 侧的执行载体，不作为 App 列表的数据源。

## 白名单刷新

teksystemd 用系统 Context 发显式广播：

```text
component = com.iflytek.mdmservice/com.iflytek.mdmservice.receiver.MdmRefeshServiceData
action    = com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA
extras    = isOnlyWhiteList=true, syncApplist=1, serviceSyncWhiteUrl=true
```

bootstrap 写库后、应用列表同步后、自更新写 self 行后、`systemd.mdmInstall` 安装完成后、`systemd.uninstall` 卸载后各发一次。App 不直接发这条广播。

## 应用列表刷新（App 按钮）

1. appnetwork（App 的 MITM）平时把 OEM 的 `POST /mdm/dev/queryApplicationByConditionV7` 一律 403，并把最近若干条原始 form body 记录在 device-protected storage（仅本地，不上传）。
2. 点击按钮时 App 先探测 bootnetwork：证书固定 TLS 请求 `GET https://api.changyan.com:44752/<uuid>/status`。
   - 返回合法 `NetworkStatus` 且 `role=boot`：通过 `wss://.../passthrough` 把 V7 请求原样转发给 bootnetwork，由它直连源站取回真实响应（绕过 bootnetwork 自己的 mock/reject 逻辑，避免二次处理，尊重 App 本地设置）。
   - 没有合法数据（连接失败/帧非法/非 2xx）：视为 bootnetwork 不存在，App 直接请求源站（App 不在 VPN 内）。
3. 响应 `list`/`dataList` 归一化为 `AppListPayload`，空/重复包名丢弃并计数；gzip 后分块上传给 tekdaemon（`systemd.appListBegin/Chunk/Commit`）。
4. tekdaemon 解压解析后：读两个库现有行 → 计算按包名的增量计划（delete/update/insert + ensure tekit self）→ 对 service 与 store 各一个事务写入 → 广播 `MdmRefeshServiceData` → 返回计数。
5. 任一步失败返回明确错误，不修改已有数据（单库事务内回滚）。

因为 appnetwork 拒绝所有 OEM 发起的 V7，OEM 客户端不会用云端数据覆盖 tekit 写入的条目，所以不需要周期性重写。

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

### appnetwork（App 内 MITM）

- 同样的 5 个 mock（App 设置逐项开关）与私有 `status` 路由（role=device）。
- V7 请求记录（仅本地）供列表刷新重放。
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
- 从 0.15 升级时旧 tekrootd（协议 v2）由新 daemon 用 v2 shutdown 命令关闭后重新拉起；这是唯一保留的旧协议路径。
