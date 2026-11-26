# 系统架构

tekit 是一个 Android 设备管理与玩机工具箱：Jetpack Compose App、一个 Kotlin 系统守护进程、一个静态 C root 守护进程、两个 setuid 数据库帮助进程，以及 host 侧部署工具。设备基线是 Android 9（minSdk 28），SELinux 为 Permissive，能力边界只来自 UID/DAC 与 Capability。

## 组件

| 组件 | 运行位置 | 身份 | 职责 |
| --- | --- | --- | --- |
| App | Android，应用 UID | 普通应用 | Compose UI、应用列表、VPN/MITM、权限页、自更新入口、应用安装（silentInstall） |
| `teksystemd` | `app_process`，uid 1000 | 由工程模式 shell 启动 | 决策与生命周期中心：App 桥、bootstrap/tekboot、MDM 编排、权限守卫、应用列表同步、自更新 |
| `tekrootd` | 静态 C，uid 0 | 由 teksystemd 经 `cmd_skt` 拉起 | 唯一 root 锚点：长期驻留、控制 socket、fork 子进程、固定 root 命令 |
| `tekfiled` | 静态 C，uid 2000 | tekrootd fork | `/data/local/tmp/tekit` 下的文件操作（teksystemd 无权直接写） |
| `tekmdmstored` | `app_process` JVM，mdmstore UID | tekrootd fork+setuid | `mdm_store.db`：`APP_INFO`、`HIDE_APP_DB` |
| `tekmdmserviced` | `app_process` JVM，mdmservice UID | tekrootd fork+setuid | `mdm_db`：`APP_INFO` |
| network（boot） | host Node.js | — | bootstrap 期间的 MDM mock/reject、Tekit 私有接口（status/passthrough） |
| VPN/MITM | App 进程 | — | 整机 VPN；MDM 接口 mock/reject 与 request body 记录；本地 Tekit 私有 status 接口 |
| catalog | host Node.js | — | 独立第三方应用源；catalogs 为空时 tekit 仍可用 |
| boot installer | host Node.js | — | 部署与首次安装；只在 bootstrap 期间使用 adb |

```text
App ──Binder── teksystemd ──frame socket── tekrootd ──fork/setuid── tekfiled / tekmdmstored / tekmdmserviced
  │                    │
  ├─ VpnService ── mihomo ── MITM ── boot network（bootstrap 阶段经 DNS/TLS 劫持）
  └─ catalog HTTP
```

## 特权通道

- teksystemd 以 uid 1000 运行，`/data/local/tmp` 归 root:shell，因此它**不直接写部署目录**。所有文件操作经 tekrootd 的 FILE 请求交给 `tekfiled`（uid 2000）执行，路径限定 `/data/local/tmp/tekit` 前缀。
- teksystemd 需要 uid 0 才能调用的系统接口（`settings put secure`、`cmd appops`、`am start`）以固定参数的 ROOT_OP 交给 tekrootd，由它 fork+exec 系统二进制完成，不经过 shell。
- MDM 数据库必须由包自己的 UID 打开，因此 tekrootd 按 role fork 一个 JVM 帮助进程并 setuid 到对应包 UID；teksystemd 与帮助进程之间是一条长度前缀 JSON 帧通道，tekrootd 只做透明转发。
- tekrootd 长期驻留：控制器断开不退出，teksystemd 崩溃或重启后用 `state/token` 重连；只有 SHUTDOWN 才退出。tekrootd 重启 teksystemd 用 ROOT_OP 预先排程（切版本后由旧进程触发）。

## 部署目录

```text
/data/local/tmp/tekit/
  current/
    tekit.apk        daemon 的 classpath，也是 silentInstall 的安装包
    tekrootd         静态 C root daemon
    teksystemd       启动脚本；App 激活与 installer 都只运行它
    version.json     ReleaseManifest（versionCode/versionName/apkMd5/signature）
  staging/           自更新包的落地区与解包区
  previous/          上一个版本；自更新失败时回滚
  state/
    bootstrap.json   installer 写入的部署配置
    state.json       teksystemd 写入的 bootstrap 状态，installer 轮询
    update.json      自更新状态
    token            tekrootd 控制 token（重启后重连用）
  ui.jar / ui.xml / bootstrap.sh     installer 辅助文件，bootstrap 完成后删除
```

`current/teksystemd` 脚本内容是固定的：

```sh
#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk \
    /system/bin --nice-name=teksystemd app.tekit.daemon.systemd.SystemdMain "$@"
```

App 激活（无障碍驱动工程模式）输入 `sh /data/local/tmp/tekit/current/teksystemd`；installer 输入同样的命令加 `--bootstrap`。

## 状态所有权

- **bootstrap**：`state/bootstrap.json` 由 installer 写；`state/state.json` 由 teksystemd 写，installer 只读。阶段：`starting / network_checked / mdm_written / installing / app_installed / complete / failed`。
- **自更新**：`state/update.json` 是唯一更新状态，App 只轮询。
- **App 配置**：App 是 source of truth，持久化在 device-protected storage 的 `files/device.json`；bootstrap 配置里的 `appConfig` 只在本地没有配置时采纳。
- **权限**：teksystemd 的 `PermissionGuard` 是执行者，App 权限页只展示 `systemd.permissions` 的结果并引导用户。
- **VPN**：`VpnController` 是 App 侧唯一所有者；daemon 不直接管理 TUN。

## bootstrap

见 [引导安装](bootstrap.md)。要点：installer 推送 `current/` 与 `state/` 后经工程模式启动 `teksystemd --bootstrap`；teksystemd 先验证 bootnetwork（`https://api.changyan.com:44752/edeb…/status` 返回 `network=tekit`），再写两个 MDM 数据库、广播刷新白名单、通过 `IMdmInterface.silentInstall` 安装 tekit、轮询安装结果，最后由 App 调用 `systemd.bootstrapComplete` 收尾。

## App 与 teksystemd

App 通过 `app.tekit.bridge` ContentProvider 反连 teksystemd：

- teksystemd 只能把 Binder 推给 root/system/shell UID 的调用方，App 侧校验 attach 的 binder 类型。
- `ISystemdService.call(method, paramsJson)` 传输 `protocol` 的 JSON RPC 帧；方法清单在 `protocol/Methods.kt`。
- App 连接后轮询 `systemd.status`；bootstrap 未完成时先取 `systemd.bootstrapConfig` 采纳配置，进入主界面前调用 `systemd.repairPermissions`。

## 权限

- 权限页要求四项全部满足才进入主界面：无障碍服务、AppOps `ACTIVATE_VPN`、always-on VPN 包、lockdown。
- teksystemd 在启动、每 60 秒、以及收到 `ACTION_PACKAGE_RESTARTED`（App 被 force-stop 后无障碍被系统移除）时重新写入这四项；无障碍恢复后系统会重新拉起 App 的无障碍进程。
- 用户进入主界面后，VPN/always-on 等内部状态不再暴露可编辑入口；问题只在权限页解决。

## 应用列表与 network

- 列表数据源并集：catalog（可为空）、本地 APK、`systemd.mdmApps`（mdmservice `APP_INFO`）、已安装应用。
- “更新应用列表”按钮：App 的网络模块记录 OEM 对 `queryApplicationByConditionV7` 的原始 form body（仅本地）；点击后 App 用该 body 直接请求源站，把响应归一化成 `AppListPayload` 交给 teksystemd；teksystemd 在一个 SQLite 事务里按值比对同步 `mdmservice.APP_INFO`，全量替换 `mdmstore.APP_INFO`，补回 tekit 自己的条目，然后广播 `MdmRefeshServiceData`。
- 设备侧网络模块在 MITM 中提供同一组 mock（可在 App 设置逐项关闭）、Tekit 私有 `status` 路由，并记录 V7 body；host boot network 在 bootstrap 阶段提供同一私有接口与 mock。

## 构建

```bash
node build.js android   # APK（含 tekrootd 静态二进制 assets、引导脚本）
node build.js boot      # catalog/network/installer Vite bundle + uiautomator jar
node build.js package   # tekit.tar.zst（host 部署包）+ tekit-update.tar.zst（App 自更新包）
node build.js all
```

- APK 签名来自 `develop/release/keystore`。
- `tekit-update.tar.zst` 顶层是 `tekit/current/`，只含 `tekit.apk / tekrootd / teksystemd / version.json`。

## 错误模型

所有进程共用 `protocol` 的 `ErrorCode`：

- `BAD_REQUEST`：参数/状态错误，未执行。
- `PERMISSION_DENIED`：权限不足，未执行。
- `UNAVAILABLE/DISCONNECTED/TIMEOUT`：链路不可用，结果未知。
- `IO_ERROR`：可能已执行，例如两个 MDM 库写入中途失败。
- `INTERNAL`：内部错误。

跨两个 MDM 数据库的写入不是原子的；第二个库失败时返回 `IO_ERROR`。重试必须幂等（upsert 按包名覆盖）。

## 文档索引

- [App](app.md)：UI、权限页、应用列表、自更新。
- [引导安装](bootstrap.md)：installer、tekboot、state.json。
- [MDM 接入与代理](mdm.md)：数据库、帮助进程、安装、mock、network。
- [catalog](catalog.md)：manifest、APK 源。
- [assistant](assistant.md)：assistant 抽屉与隐藏入口。

## 约束

- Android 9（SDK 28）是 minSdk 和目标兼容基线；隐藏 API 按 API 级别分支。
- 只依赖 UID/DAC 与 Capability；不写 SELinux 策略，也不依赖 SELinux 的放行或拦截。
- 设备端不保留 adb daemon；adb 只用于 bootstrap 期间的 installer。
- 部署文件只在 `/data/local/tmp/tekit/` 下；bootstrap 状态只在 `state/state.json`，更新状态只在 `state/update.json`。
