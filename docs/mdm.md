# MDM 接入、应用管理与 network

tekit 通过 OEM 的两个 MDM 应用接入设备应用列表：

- `com.iflytek.mdmstore`（应用商店）
- `com.iflytek.mdmservice`（管控平台）

## 数据库

| 包 | 数据库 | tekit 使用的表 |
| --- | --- | --- |
| `com.iflytek.mdmstore` | `/data/user/0/com.iflytek.mdmstore/databases/mdm_store.db` | `APP_INFO`、`HIDE_APP_DB` |
| `com.iflytek.mdmservice` | `/data/user/0/com.iflytek.mdmservice/databases/mdm_db` | `APP_INFO` |

两个库的 `APP_INFO` 不同构：mdmstore 多 `INNER_URL` 且 `RATING` 是整数，mdmservice 的 `RATING` 是 REAL；表上没有唯一约束，`PACKAGE_NAME` 只是逻辑键。`HIDE_APP_DB(LEVEL,PACKAGE_NAME,HIDING_FLAG)` 只在 mdmstore：`HIDING_FLAG=1` 隐藏，`LEVEL=1` 是覆盖层，`LEVEL=1,HIDING_FLAG=0` 可以取消 `LEVEL=0` 的隐藏。

## 帮助进程

MDM 数据库只能由包自己的 UID 打开。tekrootd 按 role fork 一个 JVM 帮助进程：

- `tekmdmstored`：setuid 到 `com.iflytek.mdmstore`，维护 `APP_INFO` 与 `HIDE_APP_DB`。
- `tekmdmserviced`：setuid 到 `com.iflytek.mdmservice`，维护 `APP_INFO`，并执行应用列表的按值同步事务。

帮助进程用平台 SQLite API 打开数据库，事务语义：

- 单行 upsert：`DELETE ... WHERE PACKAGE_NAME=?` + `INSERT`，同一事务。
- `HIDE_APP_DB`：先 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1 WHERE PACKAGE_NAME=?`（原地覆盖，不删除已有行），没有行时再插入。
- mdmstore `APP_INFO` 全量替换：`DELETE FROM APP_INFO` + 批量插入，同一事务（与 OEM 商店客户端一致）。
- mdmservice `APP_INFO` 按值同步：值未变的行保留，变化/新增的行插入，新列表里不存在的行按 `_id` 删除，tekit 自己的条目始终重新断言；全部在一个事务里。

两个库的写入是顺序执行、非原子的：第二个库失败返回 `IO_ERROR`，已完成的写入在错误信息里标明；重试按包名覆盖，幂等。

## tekit 自身的条目

tekit 在两个库的 `APP_INFO` 都有条目，`SHOW_HIDING=1`，并在 mdmstore 的 `HIDE_APP_DB` 中隐藏（`LEVEL=1,HIDING_FLAG=1`）。写入发生在 bootstrap 阶段；之后的任何同步都会重新断言 tekit 条目且绝不删除它。

## 安装应用

`silentInstall` 是 OEM 的导出 Binder 服务 `com.iflytek.mdmservice/.service.MdmSdkService`（`IMdmInterface` transaction 6），不需要特殊权限：

1. 由 App 或 teksystemd 把 APK 放到 `com.iflytek.mdmservice` 可读的位置（App 用 `/data/local/tmp/tekit/apk/<md5>.apk`，权限 0644；自更新用 `current/tekit.apk`）。
2. 绑定 `MdmSdkService`，调用 `silentInstall(path)`。
3. 接口同步返回、没有结果回调，调用方轮询 `PackageManager` 直到目标 versionCode 出现（自更新超时 180s，与 OEM 客户端基线一致）。

App 订阅其他应用时：先经 `systemd.mdmUpsert` 写两个库，再把 APK 复制到 `/data/local/tmp/tekit/apk/<md5>.apk`，调用 `silentInstall`，最后广播刷新白名单。

## 白名单刷新

teksystemd 用系统 Context 发送显式广播：

```text
component = com.iflytek.mdmservice/com.iflytek.mdmservice.receiver.MdmRefeshServiceData
action    = com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA
extras    = isOnlyWhiteList=true, syncApplist=1, serviceSyncWhiteUrl=true
```

广播是导出的且无权限限制。bootstrap 写库后、应用列表同步后各发一次。

## 应用列表刷新

App 的“更新应用列表”按钮（不是开关）：

1. 设备网络模块（MITM）平时会把 OEM 的 `POST /mdm/dev/queryApplicationByConditionV7` 一律 403 并记录最近若干条原始 form body（仅本机 device-protected storage，不上传）。
2. 点击按钮时 App 读取最新一条 body，直接向源站重放该请求（App 自身不在 VPN 内，不经过自己的 reject）。
3. 响应里的 `list` 被归一化成 `AppListPayload`，写入 device-protected storage 后交给 `systemd.appListSync`。
4. teksystemd 读取 payload，按 `AppInfoDbSync` 的值比对语义同步 `mdmservice.APP_INFO`，全量替换 `mdmstore.APP_INFO`，补回 tekit 条目，然后广播 `MdmRefeshServiceData`。
5. 返回同步计数；任一步失败返回明确错误，不修改已有数据（单库事务内失败回滚，跨库部分完成返回 `IO_ERROR`）。

因为 device 网络模块拒绝所有 OEM 发起 V7 请求，OEM 客户端不会用云端数据覆盖 tekit 写进去的条目，所以不需要周期性重写（旧版 `SelfMdmWatchdog` 已删除）。

## network 模块

### boot network（host）

- 监听 MDM 劫持端口（默认 443）与 Tekit 私有端口（默认 44752，同一 TLS 证书）。
- 私有接口前缀 `/edeb7378-8a9a-4d61-9ab3-569b84d9d37b`：
  - `GET /status` → `{"network":"tekit","role":"boot","version":1}`；teksystemd 的 bootstrap 用它验证对端是 network。
  - `WS /passthrough`：设备本地已有 network 时，把请求原样转发到该 WS，由 boot network 处理。
- 固定 mock（`application/json;charset=utf-8`，可逐项关闭）：
  - `POST /mdm/teaManage/getTeaManageData` → teamanage mock
  - `POST /mdm/getUserStrategyListV4` → user mock
  - `POST /mdm/getDevStrategyListV4` → dev mock
  - `POST /mdm/site/getLatestWOBSiteListV6` → wob mock
  - `POST /mdm/site/getAppSiteV1` → appsite mock
- 其余既有 MDM 路由保持空成功；`queryApplicationByConditionV7` 一律 403 并把 body 记录到 host 本地；未命中路由直连源站。
- mock JSON 的 md5 字段是服务端签名，部分素材的签名与当前内容不一致时 OEM 客户端会丢弃该响应；tekit 自身不依赖这些 mock 做决策。

### device network（App 内 MITM）

- 在 VPN MITM 中提供同样的 5 个 mock（App 设置逐项开关）与私有 `status` 路由（role=device）。
- 记录 V7 请求 body 供“更新应用列表”重放；记录只写本机 device-protected storage。
- catalogs 为空不影响 VPN 与 network 模块，只影响应用列表里的远程条目。

## 系统更新窗口

已删除。旧版本用“允许系统应用更新”窗口放行带 userId 的 V7 请求；新设计一律拒绝并改由 tekit 主动同步，因此 App 设置里不再有该开关。

## 证书

- AppConfig 可带多个 `MitmCert(hostPattern, pem)`；缺省时 App 使用编译进 APK 的默认证书。
- MITM 按 SNI 选证书；boot network 对任意 SNI 返回同一张证书。
- Android 9 的 `SSLParameters` 没有 ALPN setter，MITM 捕获 `NoSuchMethodError` 后不宣告 ALPN，HTTP 客户端回退 HTTP/1.1。

## VPN 与 lockdown

- VpnService 只排除 `app.tekit`，其他应用全部进入 TUN。
- Always-on VPN 与 lockdown 由 teksystemd 的权限守卫写入，用户不需要在系统设置里维护；权限页只在写入失败时引导用户。
- lockdown 是设备级：VPN 不在时其他应用断网；App 自身 UID 例外。
- VPN 前台服务只有一条空白通知，无标题/正文/按钮。

## 已知边界

- OEM `silentInstall` 的厂商实现随 ROM 分支不同；目标机需要真机验证。
- 两个 MDM 库在 OEM 应用常开时可能短暂锁库；帮助进程设置了 busy timeout，失败按 `IO_ERROR` 返回。
- MDM 商店缓存刷新是否立即生效取决于 OEM 应用自身的同步时机。
- `AppInfoDbSync` 中 `MdmSdk.removeDisallowedRunningApp` 的副作用无法从外部复刻，tekit 只做数据库部分并显式保护自身条目。
