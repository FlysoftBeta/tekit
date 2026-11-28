# 系统架构

tekit 是一个 Android 设备管理与玩机工具箱：Jetpack Compose App、一个 Kotlin 系统守护进程、一个静态 C root 守护进程、一个 shell 侧 bootstrap 助手和若干 setuid 帮助进程，以及 host 侧部署工具。设备基线是 Android 9（minSdk 28），SELinux 为 Permissive，能力边界只来自 UID/DAC 与 Capability。

## 进程

`tek*d` 按权限级别划分；`teksystemd` 的职责按 entrypoint 划分。

| 组件 | 运行位置 | 身份 | 职责 |
| --- | --- | --- | --- |
| App | Android，应用 UID | 普通应用 | Compose UI、混合应用列表与 tekit 托管清单、VPN/MITM 网络模块、权限页/运行状态修复、自更新入口、silentInstall/卸载 |
| `teksystemd` | `app_process`，uid 1000 | 由工程模式 shell 启动 | 系统侧决策中心：所有 Android 权限操作、App 桥、部署（tekboot）、运行期（tekdaemon）、MDM 编排、应用列表落库、自更新 |
| `teksystemd` entry: `tekboot` | 同上 | 同上 | 部署期：网络校验、写 MDM、触发安装、启动 App、等待交接 |
| `teksystemd` entry: `tekdaemon` | 同上 | 同上 | 运行期：无状态决策（状态在 App）、权限守卫、MDM/列表/更新服务 |
| `tekrootd` | 静态 C，uid 0 | 由 teksystemd 经 `cmd_skt` 拉起，启动后 `setsid()` 脱离命令服务会话 | 唯一 root 锚点：长期驻留、控制 socket（只接受 uid 1000 的 teksystemd）、fork 子进程；**只做文件/DAC 工作** |
| `tekadbd` | `app_process`，uid 2000 | installer 用 `adb shell` 启动 | bootstrap 专用：用 Accessibility API（UiAutomation）驱动工程模式 UI，把 `teksystemd boot` 送进 Adb Shell |
| `tekfiled` | 静态 C，uid 2000 | tekrootd fork | `/data/local/tmp/tekit` 下的文件操作（teksystemd 无权直接写） |
| `tekmdmstored` | `tekrootd` 自身 fork+setuid，mdmstore UID | 同一静态二进制 `--priv 1 <uid>` | `mdm_store.db`：`APP_INFO`、`HIDE_APP_DB`（SQLite 直接链入 C） |
| `tekmdmserviced` | `tekrootd` 自身 fork+setuid，mdmservice UID | 同一静态二进制 `--priv 2 <uid>` | `mdm_db`：`APP_INFO`（SQLite 直接链入 C） |
| boot installer | host Node.js | — | 首次部署：推文件、写部署记录、启动 tekadbd、轮询状态 |
| boot network | host Node.js | — | bootstrap 期间的 MDM mock/reject、Tekit 私有接口（无状态） |
| VPN/MITM（appnetwork） | App 进程 | — | 整机 VPN；MDM mock/reject；V7 请求记录；本地 Tekit 私有 status |
| catalog | host Node.js | — | 独立第三方应用源；可为空 |

`tekmdmstored` / `tekmdmserviced` 是协议里的角色名；两者由 `tekrootd` fork 后 exec 同一静态二进制，
没有单独修改进程名，`ps` 中显示为 `tekrootd`。

```text
installer(adb) ──push/start── tekadbd(uid2000) ──accessibility── 工程模式 UI ──shell── tekboot(uid1000)
tekboot ──file/DAC── tekrootd(uid0) ──fork/setuid── tekfiled / tekmdmstored / tekmdmserviced
App ──Binder── tekdaemon(uid1000) ──同上── MDM 库 / 文件
App ──VpnService── mihomo ── MITM（mock/reject/V7 记录）
```

## 权限归属

- **Android Permission 相关工作全部在 teksystemd**：UID 1000 在 system_server 侧权限很大，使用 system Context + hidden API 完成：
  - 无障碍设置（`Settings.Secure`，通过 settings provider 的外部 `IContentProvider.call`）
  - AppOps `ACTIVATE_VPN`
  - always-on VPN 包与 lockdown（写 `Settings.Secure` 的 `always_on_vpn_app` / `always_on_vpn_lockdown`）
  - system assistant
  - 广播（含 OEM silent install 通知与白名单刷新；App 自己不发 OEM 广播）、启动 App（`/system/bin/am start -W`）、重启设备
- **tekrootd 只做文件/DAC**：FILE 操作、fork/setuid 出 filed 与 MDM helper、透明转发 helper 帧、SHUTDOWN。它不调用任何 Android 系统服务，也不执行 `settings/appops/am/reboot`。
- tekadbd 使用 shell UID 只做无障碍驱动与 `am start` 工程模式，不做权限写操作。

## 部署目录

```text
/data/local/tmp/tekit/
  current/
    tekit.apk        daemon 的 classpath，也是 silentInstall 的安装包
    tekrootd         静态 C root daemon
    teksystemd       boot|daemon 分发脚本
    version.json     ReleaseManifest（versionCode/versionName/apkMd5/signature）
  staging/           自更新落地区
  previous/          上一个版本；回滚用
  state/
    deploy.json      唯一部署记录：deploy（installer 配置种子）+ status（部署阶段）
    update.json      自更新临时状态（跨重启继续/回滚）
    token            tekrootd 控制 token
    rootd-launch.log 最近一次拉起 tekrootd 命令的输出（排障用，每次拉起覆盖）
    applist.tmp.gz   列表上传的临时文件（提交后删除）
    backup/          跨版本迁移前的原始状态备份
```

`state/` 只放部署状态、临时状态和通信凭据，**不保存配置**。teksystemd 与 tekadbd 直接写 `state/`（临时文件 → fsync → rename，记录文件 0644、目录 0777，不继承启动方的 umask）；installer 覆盖记录前先删除旧文件。`tekrootd` 启动时 `umask(022)`，tekfiled 写文件与 rename 后 fsync。配置由 installer 通过 `deploy.json` 的 `deploy` 段一次性交给 App；App 持久化到自己的 device-protected storage 之后成为唯一 source of truth，tekboot 在交接完成时把 `deploy` 段清空。

`current/teksystemd` 脚本：

```sh
#!/system/bin/sh
main=app.tekit.daemon.daemon.TekdaemonMain
[ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }
exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk \
    /system/bin --nice-name=teksystemd "$main" "$@"
```

## bootstrap

见 [引导安装](bootstrap.md)。要点：installer 推 `current/` 与 `state/` 后启动 `tekadbd`；tekadbd 用 UiAutomation 驱动工程模式 UI，把 `sh .../teksystemd boot` 送进 Adb Shell；tekboot 先做 bootnetwork 证书固定校验，再写两个 MDM 库、广播刷新、`silentInstall`、启动 App；App 采纳配置后调 `systemd.deployComplete` 收尾。

## App 与 teksystemd

teksystemd 通过 App 的 `app.tekit.bridge` ContentProvider 把自己的 binder 交给 App（provider 只接受 uid 1000 的 attach，binder 只接受 App UID 的调用），`ISystemdService.call(method, paramsJson)` 传输 `protocol` 的 JSON RPC 帧。方法清单在 `protocol/Methods.kt`。

App 是运行期状态的 source of truth：配置、tekit 安装的 App 清单、V7 请求记录、mihomo profile 等都在 App 的 device-protected storage。配置和托管清单放在同一个 `files/app-state.json`，由 `ProductRuntime` 统一读写；0.16.15 的 `device.json`/`subscriptions.json` 在 `app-state.json` 不存在时合并一次并移到 `files/backup/`。tekdaemon 不持久化状态（仅自更新临时状态与部署状态文件）。

## 权限门禁与守卫

- 冷启动时权限页要求四项全绿才进入主界面：无障碍服务、AppOps `ACTIVATE_VPN`、always-on VPN 包、lockdown。
- 进入主界面后运行状态由首页卡片表达：工作中 / 状态异常。状态异常包含权限缺失、Daemon 未连接、rootd 缺失、VPN Failed/Stopped；点击进入运行状态修复页，统一提供权限检查、Daemon 激活入口和 VPN 重试。
- teksystemd 的 `PermissionGuard` 每 10 秒轮询并补齐四项权限；未解锁时不做修复。App 被 force-stop 后无障碍服务会被系统移除，轮询在下一次检查时恢复（≤10 秒）。guard 不使用 `registerReceiver`：teksystemd 的 system Context 不是经 AMS 注册的应用进程，Android 9 上注册接收器会抛 `SecurityException`。
- directBootAware 组件在解锁前不执行激活/VPN/守卫流程；App 在 `BOOT_COMPLETED` 后等待 `ACTION_USER_UNLOCKED` 再开始。
- 用户进入主界面后不暴露 VPN/always-on 等内部状态的编辑入口。

## 应用列表

- 数据源：应用目录（catalog，可空，按包名取最高 versionCode）、本地导入 APK、App 自己维护的 `managedApps` 包名清单。**不读 MDM 数据库**，也不枚举其他已安装应用。
- PackageManager 只用于查询 `managedApps` 里的包是否仍存在、实际安装版本、名称和图标；不存在的条目在刷新时清理。
- 已安装且可用 versionCode 更高时同时显示“更新”和“卸载”；没有更高版本时只显示“卸载”。未托管的可用条目显示“安装”。
- “更新应用列表”按钮：appnetwork 先探测 bootnetwork；存在时通过其 WebSocket `passthrough` 原样取回真实源站响应（避免 bootnetwork 的二次处理、尊重 App 本地设置），不存在或返回无效数据则视为无 bootnetwork 直接访问源站。响应归一化后 gzip 上传给 tekdaemon，由一个 SQLite 事务（两个库各一个事务）按包名增量同步 `APP_INFO` 并保留 tekit 自己的条目，然后广播刷新。该操作不改变 App 的托管清单。
- 卸载按钮：从 MDM 移除记录并调用 `systemd.uninstall`（teksystemd 用 PackageManager 删除包），成功后从 `managedApps` 移除。

## network 模块

- 私有接口固定为 `https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/`：
  - `GET /status` → `{"network":"tekit","role":"boot"|"device","version":1}`
  - `WS /passthrough`（bootnetwork）：客户端帧 `{id,method,url,headers,bodyBase64}` → 原样请求源站 → `{id,status,headers,bodyBase64}`（`protocol.PassthroughRequest/Response`）。只转发到 `api.changyan.com`，其他 host 回 502。bootnetwork 无状态，只用于“绕过它的 mock 逻辑取真实数据”。
- bootnetwork 固定 mock（可逐项开关，`application/json;charset=utf-8`）：teamanage/user/dev/wob/appsite 五个端点；`queryApplicationByConditionV7` 一律 403 且不记录任何内容。
- appnetwork（App MITM）提供同样的 mock（App 设置开关）、同路径 `status`（role=device）、V7 记录（仅本地，供列表刷新重放）。

## 自更新

- App 选择 `tar.zst`，在 App 内解包校验后把 `current/` 四个文件分块交给 tekdaemon；tekdaemon 负责 staging 校验（APK md5、PackageManager 解析出的包名/versionCode/签名证书 MD5，v1/v2/v3 签名均可）、`current`/`previous` 切换（第二步失败时撤回第一步）、重启自己、`silentInstall` 新 APK；App 安装失败或超时先复查版本，未升级才回滚 daemons。App 失败不影响已切换 daemons 的一致性。
- 新 APK 装好后，tekdaemon 按新 `version.json` 重写两个库里 tekit 自己的 `APP_INFO` 行并广播刷新，再让旧 tekrootd 执行 SHUTDOWN、从新的 `current/tekrootd` 重新拉起；这两步失败只写进 `complete` 状态的 detail。
- 每个阶段先写入 `update.json` 再执行；写不进状态时更新中止。校验失败结束本次会话并记 `failed`；新的 `updateBegin` 会丢弃未完成的上传会话（应用列表上传同理）。
- 版本与状态格式变化：`deploy.json`/`update.json` 带 version；旧版本先备份到 `state/backup/`，`update.json` 处于切换中则必须按备份继续或回滚，不允许静默重置。
- 从 0.15 升级到 0.16 时，0.15 的 tekrootd（协议 v2）可能仍占着抽象 socket：新 daemon 首次连接失败会识别版本不匹配，用 v2 的 shutdown 命令让旧 rootd 退出，再用同一 token 拉起 v3 rootd。这是唯一保留的旧协议路径，服务于真实升级场景。
- 自更新失败/中断后，`state/update.json` 保留现场；daemon 重启按它继续或回滚。

## 构建

```bash
node build.js android   # APK（不含 native 二进制）
node build.js boot      # catalog/network/installer Vite bundle
node build.js update    # tekit-update.tar.zst（设备更新包）
node build.js package   # tekit-update.tar.zst + host 包 tekit.tar.zst
node build.js all
```

- `tekrootd` 静态二进制只存在于 `android/daemon/build/native/<abi>/tekrootd`，由 `tools/release/update-package.js`
  与 APK 一起打进设备更新包的 `tekit/current/`。
- host 包只有内嵌的 `data/installer/update.tar.zst` 作为设备载荷，没有单独的 `apk/` 目录；
  它与独立发布的 `tekit-update.tar.zst` 是同一个文件。
- 发布物包含两个压缩包（`tekit.tar.zst`、`tekit-update.tar.zst`）；APK 作为更新包的一部分发布。

## 错误模型

所有进程共用 `protocol` 的 `ErrorCode`：`BAD_REQUEST`（未执行）、`PERMISSION_DENIED`（未执行）、`UNAVAILABLE/DISCONNECTED/TIMEOUT`（结果未知）、`IO_ERROR`（可能已执行）、`INTERNAL`。两个 MDM 库的写入仍非原子；第二个失败返回 `IO_ERROR`，按包名的增量写入使其幂等。

## 文档索引

- [App](app.md)：UI、权限页/运行状态修复、应用列表/安装/更新/卸载、自更新。
- [引导安装](bootstrap.md)：installer、tekadbd、tekboot、deploy.json。
- [MDM 接入与代理](mdm.md)：数据库、增量写、列表刷新、network。
- [catalog](catalog.md)：manifest、APK 源。
- [assistant](assistant.md)：assistant 抽屉与激活可靠性。

## 约束

- Android 9（SDK 28）是 minSdk 和目标兼容基线；隐藏 API 按 API 级别分支。
- 只依赖 UID/DAC 与 Capability；不写 SELinux 策略，也不依赖 SELinux 的放行或拦截。
- 部署文件只在 `/data/local/tmp/tekit/` 下；`state/` 只含部署状态、临时状态与通信凭据。
