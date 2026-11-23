# MDM 接入、应用管理与代理

tekit 通过目标机上的 MDM 应用（`com.iflytek.mdmstore`、`com.iflytek.mdmservice`）的数据库接入应用列表，并用 VPN MITM 拦截它们的云端请求。本文描述数据库写入、App 侧管理流程与代理配置。

## 权限链

```
工程模式 shell（root）
  └─ eng ──cmd_skt──> 工程模式命令服务（root）
       └─ cmdsrv（root，静态 C） ──fork/exec──> cmdsrvpriv（setuid 到目标包 UID，静态 C）
```

- `eng.mdmUpsert / eng.mdmRemove / eng.mdmPackages` 是 App 可用的方法；eng 编排：确保 cmdsrv 在线 → 对两个 MDM 包分别解析 UID、`OPEN(package, uid)`（已存在则复用）→ `FORWARD(package, priv.mdm*)`。
- 一个 cmdsrvpriv 只 setuid 到某个 MDM 包，因此只能访问该包自己的数据库：`priv.mdmUpsert` 返回单库 `MdmRowResult`，`priv.mdmRemove` 返回单库 `MdmDeleteCount`，`priv.mdmPackages` 返回单库包名集合。eng 把两次调用合并成 `MdmWriteResult` / `MdmDeleteResult`，`eng.mdmPackages` 返回两库交集（已接入 = 两个数据库都有的包）。
- `cmdsrvpriv` 以目标应用的 UID 运行，但保留启动时的 SELinux 域；它只能读写目标应用已存在的文件，不能列出或创建文件。数据库操作沿用这个限制：不新建数据库，只打开现有数据库。
- 数据库访问用静态链接的 sqlite3，`PRAGMA locking_mode=EXCLUSIVE`；`-wal` 存在时保持 WAL，不存在时 `journal_mode=MEMORY` 避免创建临时日志文件。

## 数据库

| 目标 | 包名 | 数据库 |
| --- | --- | --- |
| 商店 | `com.iflytek.mdmstore` | `/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db` |
| 服务 | `com.iflytek.mdmservice` | `/data/user/0/com.iflytek.mdmservice/databases/mdm_db` |

`APP_INFO` 表的差异：`mdm_store` 有 `INNER_URL` 列、`RATING` 为 INTEGER；`mdm_db` 无 `INNER_URL`、`RATING` 为 REAL。两个库都要写同样的应用记录：

写入流程（每个库独立事务）：`DELETE FROM APP_INFO WHERE PACKAGE_NAME=?` → `INSERT`，列：`APP_ID, NAME, PACKAGE_NAME, DOWNLOAD_URL, TYPE=0, SOURCE=0, APP_SIGNATURE, MD5, SIZE, VERSION_CODE, VERSION_NAME, RATING, CATEGORY=0, APP_TYPE=0, FORCE_INSTALL=0, FORCE_INSTALL_RANK=0, FIREWALL=0, STATUS=0, IS_DYNAMIC_AUTHORIZE=0, IS_RECOMMEND=0, AUTH_SCOPE=0, COMMENT_COUNT=0, DOWNLOAD_COUNT=0, SHOW_HIDING=0`（store 额外 `INNER_URL=NULL`）。

跨两个库没有原子性：第二个库失败时返回 `IO_ERROR`（可能已执行），重试是幂等的（先删后插）。

`DOWNLOAD_URL` 指向 MITM 提供的地址：`scheme://<download.host><download.pathPrefix><md5>.apk`。

## 应用管理流程（App）

1. App 先取得 `DeviceConfig`：bootstrap 安装的设备从 `eng.bootstrapConfig` 接管；否则用户在「应用」页输入 server 地址，App 用 `eng.deviceInfo` 的 SN 调 `POST /api/v1/devices` 注册，再拉 `GET /api/v1/devices/{sn}/config`。配置持久化到 `files/device.json`。
2. App 从 server 拉应用目录（`GET /api/v1/catalog`），展示包名、版本、大小、是否已安装、是否已接入。已接入集合的唯一来源是 `eng.mdmPackages`。
3. 用户勾选一个应用 → App 下载 APK（`GET /api/v1/catalog/{pkg}/apk`）到 `files/apps/<md5>.apk`，校验 md5 与大小。
4. App 组装 `MdmApp`（元数据来自目录，`downloadUrl` 指向 config 的 download 前缀），调用 `eng.mdmUpsert`；成功后该包出现在两个 MDM 数据库里。
5. 用户取消勾选 → `eng.mdmRemove`，从数据库删除记录。
6. 应用列表（选中的包集合）变化后提示"需要重启生效"：OEM 在启动时读数据库加载基于包名的白名单。版本升级不改变包集合，不需要重启；但需要重新 upsert 以更新数据库里的版本与 MD5。
7. App 启动或 eng 重新连接后用 `eng.mdmPackages` 读回状态。

## APK 服务

- APK 文件由 App 保存在 `files/apps/<md5>.apk`，进程内 MITM 的 `ApkFiles` 按路径里的 MD5 取文件返回。
- MITM 运行在 VPN 服务进程里；用户手动开启 Always-on 后，开机后 VPN 早于 MDM 应用下载即已就绪，因此下载不依赖 App UI 进程存活。
- 下载地址不指向 127.0.0.1：MDM 应用的下载请求走 VPN，必须命中 mihomo 的域名规则并被转到 MITM；因此用 server 配置里的 `download.host`（MDM 信任的域名）加路径前缀。
- MITM 证书由 server 编译进 `DeviceConfig`，App 存在 `files/device.json`，VPN 启动时加载；没有证书时 VPN 启动失败并显示原因。

## 代理

VPN 接管整机流量：除 App 自身外，所有应用都进入 TUN。App 自身用 `addDisallowedApplication(app.tekit)` 排除，避免 mihomo/MITM 的 socket 回环；没有 `addAllowedApplication` 名单。

- 必须由用户在系统 VPN 设置里手动开启 Always-on VPN 与 Block connections；App 只读 `Settings.Secure` 检查并引导，不调用 `IVpnManager`。
- lockdown 是设备级：VPN 不在时整机断网，这是刻意选择，不再声称“只影响两个 MDM 应用”。
- Android 框架会把 VPN 应用自身 UID 从 lockdown 封锁集合中排除；因此 App 的 server 请求不会因为 lockdown 被切断。路由上仍显式 `addDisallowedApplication(app.tekit)`，不依赖这个框架豁免来避免回环。
- mihomo 规则把 MITM 路由表里的域名全部转到 `tekit-mitm` 出站；MITM 按 `RouteTable` 处理：
  - MDM 控制接口：mock / reject / passthrough（见 `BuiltinMitm`）。
  - APK 下载路径：读本地文件返回。
- 系统更新窗口打开时，`queryApplicationByConditionV7` 仅当 POST 表单不含 `userId` 字段时放行；窗口关闭或含 `userId` 时仍 403。

## 系统更新窗口

Home 的“允许更新系统应用”开关只在 eng 已连接且 VPN 运行时可用，固定 5 分钟后自动关闭，eng 或 VPN 掉线时立即关闭。

- `eng.setSystemUpdateWindow(true)` 让 eng 的 `SelfMdmWatchdog` 从 1000ms 切到 1ms，持续 5 分钟。
- App 的 `MdmUpdateWindow` 保持同一窗口，VPN MITM 用它决定 queryApplication 是否放行。
- 窗口开启期间，mdmstore 的不带 `userId` 的查询会 passthrough，允许系统应用更新；带 `userId` 的查询和 mdmservice 的查询仍返回 403。
- 窗口结束后恢复 1000ms 周期和默认 reject。

## 数据流

```
MDM 应用 ──► TUN(VpnService) ──► mihomo ──命中域名规则──► tekit-mitm ──► MitmServer
                                                               ├─ mock/reject 控制接口
                                                               └─ <pathPrefix><md5>.apk → files/apps/<md5>.apk
```
