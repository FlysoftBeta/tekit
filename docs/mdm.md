# MDM 接入、应用管理与代理

tekit 通过 OEM 的两个 MDM 应用接入设备应用列表：

- `com.iflytek.mdmstore`
- `com.iflytek.mdmservice`

eng 通过 cmdsrvpriv 以各自包 UID 读写 SQLite；App 通过固定 RPC 让 eng 写入/删除记录。MDM 应用的云端请求由 App 的整机 VPN + MITM 处理。

## 数据库

| 包 | 数据库 |
| --- | --- |
| `com.iflytek.mdmstore` | `/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db` |
| `com.iflytek.mdmservice` | `/data/user/0/com.iflytek.mdmservice/databases/mdm_db` |

两个库的 `APP_INFO` 表结构不完全相同：

- mdmstore 有 `INNER_URL`，`RATING` 是整数。
- mdmservice 没有 `INNER_URL`，`RATING` 是 REAL。
- 两边都使用 `PACKAGE_NAME` 作为应用主键。

写入流程：

1. eng 解析目标包 UID。
2. `cmdsrv.openPriv(package, uid)`，已存在则复用。
3. `cmdsrv.forward(package, priv.mdmUpsert/remove/list)`。
4. cmdsrvpriv 以目标包 UID 打开数据库，执行 SQL。
5. eng 合并两个库的结果。

跨两个库的写入不具备原子性：第一个成功、第二个失败时返回 `IO_ERROR`，并标明已完成部分。重试是幂等的：先按 `PACKAGE_NAME` 删除旧行，再插入新行。

## App 的应用模型

App 维护两类应用来源：

1. **catalog**：远程 manifest，可配置多个。
2. **本地 APK catalog**：用户通过 `+` 或 APK `ACTION_VIEW` 导入的 APK，位于 App 私有 `files/local-catalog/<md5>.apk`。

App 合并来源：

- 按 `packageName` 去重；
- 取最高 `versionCode`；
- 保留来源名、图标、APK URL、本地安装版本；
- 自有包 `app.tekit` 不在列表中显示。

应用按钮状态：

- 未接入 MDM：`接入`
- 已接入 MDM 且已安装 versionCode < catalog 最新：`更新`
- 已接入且已是最新/无需更新：`移除`

接入时：

- 远程应用：从 manifest `apkUrl` 下载，校验 size/md5，存入 `files/apps/<md5>.apk`。
- 本地应用：把本地 catalog 的 APK 复制到 `files/apps/<md5>.apk`。
- 生成 `MdmApp`：
  - `downloadUrl` 使用 `AppConfig.download` 前缀 + md5；
  - MDM 应用通过 VPN 从 MITM 取 APK；
  - 写入两个 MDM 数据库。

移除时调用 `eng.mdmRemove`，从两个库删除。App 显示的接管状态唯一来源是 `eng.mdmPackages`（两库交集）。

## 自动安装

App 自己完成下载和安装，不使用 `am`：

1. App 从 catalog 下载 APK（校验 size/md5），本地 APK 直接取文件。
2. App 复制到公开路径 `/data/local/tmp/tekit/apk/<md5>.apk`，权限 `0644`。
3. eng 写两个 `APP_INFO`；`REMOTE_APP_INFO` 作为 best-effort 元数据由 `eng.mdmRemote` 写入。
4. App 绑定导出的 `com.iflytek.mdmservice/com.iflytek.mdmservice.service.MdmSdkService`，通过 `IMdmInterface.silentInstall(path)`（transaction 6）交给 MDM 静默安装。
5. App 发送显式广播到 `MdmRefeshServiceData`：

```text
action = com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA
isOnlyWhiteList = true
syncApplist = 1
serviceSyncWhiteUrl = true
```

`MdmRefeshServiceData` 在目标 ROM 中 exported 且无权限限制，App 可直接 `sendBroadcast`，不需要 root/adb/am。移除应用后也发同一广播刷新白名单。

## 隐藏 tekit

- `HIDE_APP_DB`（mdmstore）写 `LEVEL=1, PACKAGE_NAME=app.tekit, HIDING_FLAG=1`；先删除同包 level 1 再插入，幂等。
- self `APP_INFO.SHOW_HIDING=1`。
- launcher 不再声明 `MAIN/LAUNCHER`，入口改为 system assistant；长按 Home 打开 `AssistantActivity`。
- eng 启动及 bootstrap App 安装后执行同样的幂等隐藏/assistant 设置，失败只记录。
- 不修改 launcher 的 `mdm_appInfo`；无 launcher 入口且商店隐藏已覆盖目标。

## MDM 记录字段

`MdmApp` 当前写入：

```text
APP_ID, NAME, PACKAGE_NAME, DOWNLOAD_URL, APP_SIGNATURE, MD5, SIZE,
VERSION_CODE, VERSION_NAME, RATING
```

其余列使用固定值（`TYPE/SOURCE/CATEGORY/APP_TYPE/STATUS/... = 0`）。App/商店的名称优先使用 APK 的 `application android:label`（catalog 从 resources.arsc 解析，App 对已安装/本地 APK 用 PackageManager），解析失败才回退包名。

## bootstrap self 记录

installer 使用发布包内 `apk/tekit.apk` 生成本地 MDM 记录：

- `downloadUrl` 先指向 eng 本地 `http://127.0.0.1:18080/<md5>.apk`；
- App 完成 bootstrap 后，eng 把 self 记录切到正式 VPN 下载 URL；
- `SelfMdmWatchdog` 每 1000ms 读取两个 DB 的 mtime；
- mtime 变化时只重写 self 记录；
- 系统更新窗口开启期间周期改为 1ms；
- 失败不会推进 baseline，下一轮会重试。

watchdog 不重写 App 订阅的其他应用；订阅记录由 App 显式维护。

## 系统更新窗口

App 设置页“允许系统应用更新”：

- 只有 Daemon 已连接且 VPN Running 时可开；
- 固定 5 分钟，超时自动关闭；
- Daemon 或 VPN 掉线立即关闭；
- eng `SystemUpdateWindow` 是权威计时器，App `MdmUpdateWindow` 是 VPN 路由侧镜像；
- 窗口开启期间 eng watchdog 周期为 1ms。

MITM 对 `POST /mdm/dev/queryApplicationByConditionV7` 的处理：

- 窗口关闭：一律 403；
- 窗口开启且 URL-encoded form body **不含** `userId`：passthrough；
- 窗口开启且含 `userId`：403。

这样允许 mdmstore 的无用户查询通过，带 `userId` 的查询仍禁止。

## MITM 路由

`BuiltinMitm` 按 host + path glob，首个匹配生效：

- `api.changyan.com`：
  - `/mdm/sendMessageV3`、`/mdm/checkCodeV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4`：空成功体；
  - `/mdm/dev/queryApplicationByConditionV7`：上述窗口门控；
- `dcp.changyan.com`：
  - `/dcp-upload/upload`：大数据空成功体；
- APK 下载：
  - `AppConfig.download` host + pathPrefix + `<md5>.apk`；
  - 从 `files/apps/<md5>.apk` 流式返回；
  - 缺失返回 404。

mihomo 把 MITM 域名规则插到用户规则前，用户 profile 规则在其后执行。

## 证书

- AppConfig 可带多个 `MitmCert(hostPattern, pem)`。
- appConfig 未提供证书时，App 使用编译进 APK 的默认证书。
- MITM 按 SNI 选证书；未命中用第一个。
- 不支持 WebSocket Upgrade，返回 502。
- Android 9 的 `SSLParameters` 没有 ALPN setter，MITM 捕获 `NoSuchMethodError` 后不宣告 ALPN，HTTP 客户端回退 HTTP/1.1。

## VPN 与 lockdown

- VpnService 只排除 `app.tekit`，其他应用全部进入 TUN。
- App 自身 UID 被 Android 框架排除出 lockdown；路由上 disallow 自身是为了避免 mihomo/MITM 回环。
- Always-on VPN 和 Block connections 由用户在系统 VPN 设置手动开启；App 只读 `Settings.Secure` 检查。
- lockdown 是设备级：VPN 不在时其他应用断网；App 自身 UID 例外。
- VPN 前台服务只有一条空白通知，无标题/正文/按钮。

## 已知边界

- MDM 商店的展示字段没有在目标设备逐列核实；当前记录含包名、名称、版本、签名、大小。
- 两库写入非原子，重试依赖幂等。
- 旧 versionCode 的 MDM 记录需要 App 更新时重新 upsert。
- 应用列表变更是否需要重启取决于 OEM 白名单读取时机；UI 会提示重启。
