# MDM 接入、应用管理与代理

tekit 通过目标机上的 MDM 应用（`com.iflytek.mdmstore`、`com.iflytek.mdmservice`）的数据库接入应用列表，并用 VPN MITM 拦截它们的云端请求。本文描述数据库写入、App 侧管理流程与代理配置。

## 权限链

```
工程模式 shell（root）
  └─ eng ──cmd_skt──> 工程模式命令服务（root）
       └─ cmdsrv（root） ──stdio──> cmdsrvpriv（setuid 到目标包 UID）
```

- `eng.mdmUpsert / eng.mdmRemove / eng.mdmPackages` 是 App 可用的方法；eng 编排：确保 cmdsrv 在线 → 对两个 MDM 包分别 `cmdsrv.openPriv(package)`（已存在则复用；cmdsrv 自己解析包 UID）→ `cmdsrv.forward(package, priv.mdm*)`。
- 一个 cmdsrvpriv 只 setuid 到某个 MDM 包，因此只能访问该包自己的数据库：`priv.mdmUpsert` 返回单库 `MdmRowResult`，`priv.mdmRemove` 返回单库 `MdmDeleteCount`，`priv.mdmPackages` 返回单库包名集合。eng 把两次调用合并成 `MdmWriteResult` / `MdmDeleteResult`，`eng.mdmPackages` 返回两库交集（已接入 = 两个数据库都有的包）。
- `cmdsrvpriv` 以目标应用的 UID 运行，但保留启动时的 SELinux 域；它只能读写目标应用已存在的文件，不能列出或创建文件。数据库操作沿用这个限制：不新建数据库，只打开现有数据库。
- 数据库访问用 framework 的 `SQLiteDatabase`，`PRAGMA locking_mode=EXCLUSIVE`；`-wal` 存在时保持 WAL，不存在时 `journal_mode=MEMORY` 避免创建临时日志文件。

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
- MITM 运行在 VPN 服务进程里，Always-on 保证开机后早于 MDM 应用下载即已就绪，因此下载不依赖 App UI 进程存活。
- 下载地址不指向 127.0.0.1：MDM 应用的下载请求走 VPN，必须命中 mihomo 的域名规则并被转到 MITM；因此用 server 配置里的 `download.host`（MDM 信任的域名）加路径前缀。
- MITM 证书来自 server 配置（`mitm.certs`），App 存在 `files/device.json`，VPN 启动时加载；没有证书时 VPN 启动失败并显示原因。

## 代理

被代理的包来自 server 的 `vpnPackages`（默认 `com.iflytek.mdmstore`、`com.iflytek.mdmservice`）：

- App 第一次保存 server 配置时，如果 VPN 分应用还是默认的"全部"，会把 `vpnPackages` 填成 ALLOW 名单；用户改过就不覆盖。App 自身在名单外或显式 disallowed，不受影响。
- 必须设置 Always-on，避免 VPN 未启动的空档期。设置经 `eng.setAlwaysOnVpn`（要求 uid 0 和签名权限），并先用 appops 授予 `ACTIVATE_VPN` 避免授权对话框；eng 以 shell 身份启动时返回 `PERMISSION_DENIED`，App 提供手动入口。
- mihomo 规则把 MITM 路由表里的域名全部转到 `tekit-mitm` 出站；MITM 按 `RouteTable` 处理：
  - MDM 控制接口：mock / reject / passthrough（见 `BuiltinMitm`）。
  - APK 下载路径：读本地文件返回。
- 未设置 Always-on 或 eng 权限不足时，App 显示手动入口（打开系统 VPN 设置页）。

## 数据流

```
MDM 应用 ──► TUN(VpnService) ──► mihomo ──命中域名规则──► tekit-mitm ──► MitmServer
                                                               ├─ mock/reject 控制接口
                                                               └─ <pathPrefix><md5>.apk → files/apps/<md5>.apk
```
