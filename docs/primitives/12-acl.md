# 12. ACL：sprd_engineermode_app 的边界

起点是 `sprd_engineermode_app`（uid 1000），只关心它与两个域的关系：`shell`（adb 侧）和
`untrusted_app`（普通 App）。

SELinux 看**域**不看 uid：同样 uid 1000，入口不同就是不同域（`system_server` / `system_app` /
`cmd_services` / `sprd_engineermode_app`）。`acl/` 下的策略是 vendor 层参考，缺 base 规则、也没有
file_contexts，所以“行/不行”指 vendor 层可见的规则；设备上以 `adb shell dmesg | grep avc` 复核。

## 12.1 三个域

| 域 | 入口 | 典型 uid |
| --- | --- | --- |
| `sprd_engineermode_app` | 工程模式 App | 1000 |
| `shell` | adb shell（`tekit-adb` / `boot/installer` 的 adb） | 2000 |
| `untrusted_app` | 普通 App（含 `app.tekit`） | 应用 uid |

三者同属 `appdomain`，公共规则（binder、adbd socket、`zygote_exec`、`apk_data_file`）对三者都生效。

## 12.2 能执行什么

| 文件类型 | `sprd_engineermode_app` | `shell` | `untrusted_app` |
| --- | --- | --- | --- |
| `system_file`（`/system/bin`、`/system/framework`） | execute + read | 同左 | 同左 |
| `shell_exec`（`/system/bin/sh`） | execute_no_trans | 同左 | 同左 |
| `toolbox_exec` | execute_no_trans | 同左 | 同左 |
| `zygote_exec`（`app_process`） | execute_no_trans | 同左 | 同左 |
| `apk_data_file`（已安装 APK 及解压的 .so） | execute_no_trans + read | 只 read | execute_no_trans + read |
| `app_data_file`（应用私有目录） | 自己的 rwx，**无 execute** | rwx，无 execute；别人的仍受 DAC/MLS 限制 | 自己的 rwx + execute/execute_no_trans/execmod |
| `shell_data_file`（`/data/local/tmp`） | 只有 `getattr write`（读不到、不能执行） | execute_no_trans + 读写 | 只有 `getattr write`（读不到） |

结论：

- 工程模式进程 **不能执行自备 ELF**（自己目录无 execute，`/data/local/tmp` 读不到）。
- shell 可以在 `/data/local/tmp` 跑自备 ELF。
- app 可以在自己私有目录跑 ELF（vendor 策略显式放开了 exec/execmod）。
- 工程模式进程能读已安装 APK 和 APK 里解压出的 `.so`，所以 `tekit-daemon` 从 `apk_data_file`
  启动；不需要把 dex 放到 `/data/local/tmp`，也不需要动态 dex loader。

## 12.3 能读什么、怎么通

| 资源 | `sprd_engineermode_app` | `shell` | `untrusted_app` |
| --- | --- | --- | --- |
| `/data/local/tmp` | 读不到 | 读写执行 | 写得到、读不到 |
| 应用私有目录 | 自己的 rwx | rwx，无 execute；别人的仍受 DAC/MLS 限制 | 自己的 rwx+exec |
| 已安装 APK | read + execute | read | read + execute |
| adbd 的 unix socket | connect/read/write | 同左 | 同左 |
| binder | appdomain↔appdomain、→`binderservicedomain`、`servicemanager` call | 同左 | 同左 |

- binder 是通用通道，但 `service_manager` 的 `find` 是逐服务放行的：参考策略 c6 里工程模式进程
  的名单有 `activity`、`appops`、`audio`、`user` 等，**没有 `package`、`device_policy`**；shell
  的名单更长，含 `activity`、`package`。
- unix socket 跨域 `connectto` 基本不给：只有同域、以及工程模式进程 → `cmd_services`/`engpc`。
  不要拿 localabstract 当 App↔工程模式进程 通道。
- `/sdcard/tekit` 是三个域都能按存储权限读写的共享位置：`tekit-adb` 写 `row.sh`、`profile.sh`、
  `system-packages.txt`；页面脚本和 profile helper 写状态与结果文件；App 持有 `logbuffer`；工程模式
  进程从页面执行 bootstrap 的脚本。bootstrap 和 Status 页的 daemon 直连命令都不经过这个位置。
  `/data/local/tmp` 只有 shell 能读，不能当交换区。

## 12.4 启动与更新链路

1. **首次 bootstrap（shell 域，一次 adb）**：host `boot/installer` 把 APK（和可选 appConfig）推到
   `/data/local/tmp`，运行 `tekit-adb`（uid 2000）。`tekit-adb` 用系统 Context 的 `PackageManager`
   读 APK 元数据，`am start -W` 打开工程模式，写 `/sdcard/tekit/row.sh`，用 `UiAutomation` 驱动页面
   提交 `/system/bin/sh /sdcard/tekit/row.sh`，等 `/sdcard/tekit/row.status`；再用 settings provider
   （calling package `com.android.shell`）合并 `install_whitelist`，并用 **shell 自己的 PackageInstaller
   session**（installer `com.android.packageinstaller`）把 `app.tekit` 安装到主用户。随后它用系统
   `PackageManager` 枚举主用户的 `FLAG_SYSTEM` 包写入 `/sdcard/tekit/system-packages.txt`，写
   `/sdcard/tekit/profile.sh`，由工程模式页面以 uid 1000 运行已安装主 APK 的
   `ProfileSetupMain`，创建/采纳 managed profile 并写 `Settings.Global.tekit_managed_profile_user`；
   再开 shell session 把同一 APK 安装到该 managed 用户（复用全局白名单，不写行、不发 refresh），
   通过该用户的 package view 读 managed `sourceDir`，授予 managed App 存储权限和
   `android:activate_vpn` AppOp，用 `am start -W ... --user <id>` 启动 managed Primary（带 appConfig
   Base64 extra），在页面提交 `DaemonLaunch` 直连命令启动 target=managed 的 daemon 并等 `pidof`，
   最后配置主 Companion 的存储、`android:activate_vpn` AppOp 与无障碍设置。shell 只授予 AppOp，
   不直接授予 `VpnService.prepare` consent；managed App 自行检查 prepare consent intent。
   没有 `pm grant`、`appops set`、`settings` CLI，也没有 `su`/root。
2. **启动 daemon（Primary 手动 / Companion 自动 → uid 1000）**：Primary 的 Status 页激活区复制下面
   这条单行命令并打开工程模式，用户在 Adb Shell 里粘贴执行（无引号；`<userId>` 是当前 App 的用户）：

   ```text
   /system/bin/env CLASSPATH=<sourceDir> /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot <userId>
   ```

   首次 bootstrap 也提交同一条由 `DaemonLaunch` 生成的命令，`<userId>` 是 managed profile 用户，
   daemon target=managed。页面按 argv 执行，工程模式进程对 `apk_data_file` 有 read/execute，直接跑
   App 的 dex 和 APK 里解压出的 `.so`，无需 `/sdcard` 脚本。页面只负责启动；daemon 起来后通过
   bridge attach 到目标用户的 App。bootstrap 的 managed daemon 启动属于首次安装。

   主用户 Companion 的自动激活也通过同一页面和同一命令：target 取
   `Settings.Global.tekit_managed_profile_user`（只接受 1..99999；缺失、非法或读取失败不自动，也不
   回退 user 0），`sourceDir` 是 Companion 自己的已安装 APK。触发点是 App 启动后解锁、无障碍服务
   连接、`ACTION_USER_PRESENT` 和 daemon 死亡监听；它要求 Companion 角色、`AppConfig.autoActivation`
   开启、无障碍服务已连接、屏幕解锁、无 daemon、本 boot/package period 未尝试且本 boot 未被抑制。
   成功信号是 daemon 的 companion session attach，该 session 只在 primary session 建立后出现；
   没有 Companion 或自动条件不满足时，Primary 的手动工程模式命令仍可用。
   daemon 的 `system.stop` 在 shutdown 前把当前 `Settings.Global.BOOT_COUNT` 字符串写入
   `Settings.Global.tekit_auto_activation_suppressed_boot`；写入失败记录日志但仍 stop，
   `system.restart` 与 teardown 不写。Companion 与当前 `BOOT_COUNT` 比较，相等则本 boot 不自动，
   下一 boot 恢复，手动直启仍可用。
3. **拿系统服务**：App 用 `ActivityThread` 反射取 `IPackageManager`，用 `ServiceManager` 反射取
   `window`、`usagestats` 和 Android 10+ 的 `activity_task`，通过 `app.tekit.bridge` 把这些 binder
   交给 uid 1000 的 `tekit-daemon`（appdomain 之间 `call`/`transfer` 放行；之后对 `system_server` 的
   `call` 也放行），由它按 uid 1000 调服务。session 的归属与 uid 判定见
   [03.8](03-install.md#38-谁在装身份与-session-归属)。
4. **自更新**：更新就是**安装新版本的 `app.tekit` APK**（dex + native 都在里面），由主用户目标的
   uid 1000 `tekit-daemon` 用 App 交来的 `IPackageInstaller` 在主用户里完成（`INSTALL_PACKAGES`、
   `install_whitelist`、installer 见 [03](03-install.md)）；非主用户目标的 daemon 拒绝
   `update.install`。装完由 `update.install` 调度从新的 `sourceDir` 重启 `app_process`。

不需要动态 dex loader，也不需要从 `shell_data_file` 借道。bootstrap 的 APK 和 appConfig 可以放在
`/data/local/tmp`，但 bootstrap 的 row/profile 脚本和结果文件必须放在 `/sdcard/tekit`；bootstrap 与
Status 页的 daemon 启动只用 `env` 和 `app_process`，不经过共享脚本。

## 12.5 纯 CLI（bootstrap 用）

`tekit-adb` 是 uid 2000、跑在 `app_process` 里的进程：设置、AppOps、安装都走 Android API；
还需要 CLI 的是 Activity 启动（没有 ProcessRecord 时 `Context.startActivity` 用不了）和等待
daemon 时运行的 `pidof`。`row.sh` 里的 `content` 和 `profile.sh` 里的 `app_process` 都由工程模式
页面以 uid 1000 执行，不是 bootstrap 的 CLI。

| 命令 | SELinux 链 | 结论 |
| --- | --- | --- |
| `sh`、系统二进制 | `shell_exec` / `system_file` 的 execute_no_trans | 能跑；工程模式进程跑不了 `/data/local/tmp` 里的自备文件 |
| `app_process` | `zygote_exec` execute_no_trans | 能跑；dex 必须在可读位置：已安装 APK ✓、自己 app_data ✓、`/data/local/tmp` ✗；`profile.sh` 和 daemon 直连命令都从已安装 APK 启动 |
| `content` | `sh` → `app_process`；`activity_service` find ✓；provider binder ✓ | 可用；但只在 `/sdcard/tekit/row.sh` 里由 uid 1000 页面执行；bootstrap 不直接调 |
| `am` | 同上；`activity_service` find ✓ | bootstrap 实际用的一条 CLI；`am start -W` 打开工程模式（不传 `--user`）和 managed `SettingsActivity`（`--user <id>`） |
| `pm` / `cmd package` / `service call package` | 需要 `package_service` 的 `service_manager find` | shell 有，但 bootstrap 不用：安装走 PackageInstaller session |
| `pm grant` / `appops set` / `settings put` | 对应服务 find + 权限 | bootstrap 不用；分别用 `IPackageManager.grantRuntimePermission`、AppOps `setMode`、settings provider |
| `pm install --installer` 全链路 | 读 APK + 找 PMS + `INSTALL_PACKAGES` + installer 白名单 | bootstrap 不用；安装走 shell 自己的 PackageInstaller session |

## 12.6 与 adb 侧通信

- appdomain 可 `connectto/read/write` adbd 的 unix socket；`adbd_socket`（socket 文件）只有
  `system_server` 可写。
- TCP：`adb reverse tcp:P tcp:P` 后连 `127.0.0.1:P`。`shell`、`app` 在 `netdomain`（`name_connect`
  放行）；工程模式进程是否在 `netdomain` 随设备策略，以 audit 为准。
- adbd 能读写 `/data/local/tmp`，但读不到 app 私有目录（只有 dir search / sock write）→ adb 不能
  直接取 app 数据，除非 debuggable + `run-as`。

## 12.7 与 app 通信

- **binder**：appdomain ↔ appdomain 可 `call`/`transfer`。App 导出 `app.tekit.bridge` provider，
  `tekit-daemon` 用 `getContentProviderExternal` attach，App 在 reply 里把 daemon 自己 find 不到的
  系统服务 binder 交给 uid 1000 进程使用（[10](10-bridge.md)）。`attach`、`profileOwner` 和
  `resolveOwner` 都只接受 uid 1000 的调用者；Android 层需要 `exported` 与 uid 校验。
- **Companion bridge**：目标不是主用户时，daemon 还会打开主用户 provider 得到独立的 companion
  session。它的 generic RPC 白名单是 `system.hello`、`system.status`；其他 generic 方法、generic
  文件调用、`openTaskSnapshot` 和日志流拒绝 `PERMISSION_DENIED`。typed companion TUN 三个方法是
  白名单的显式 fd 例外：`offerCompanionTun(String token, in PFD, callback)` 只允许 companion，参数
  顺序固定 token 在前、fd 在后；`takeCompanionTun(out PFD[])` 只允许 primary，成功 frame result
  为 `CompanionTunTake(token)`；`withdrawCompanionTun` 允许两者，且不带 token。它们不经过 generic
  dispatcher 或 exclusive gate。daemon 对同 token 的重复 offer 关闭新 duplicate 并保留已持有的
  fd/token；不同 token 替换并关闭旧 fd。managed target
  下主用户的 `system.policy`/`system.permissions`/`system.repair` 由 `mainEnsureEngine` 服务，
  由 primary session 调用；Companion 不推 policy、不读 permissions。VPN 的配置、规则、rewriter、
  开关和单 core 归 Managed Primary；Companion 是主用户里的 daemon-like role，只运行 forwarder：
  按主用户 always-on selection 建立主用户 TUN，生成 UUID token 并 offer fd 与 token，不拥有独立
  VPN 配置或开关，不运行完整本地 VPN/rewriter；core 对同 token 丢弃新 duplicate，对不同 token
  替换第二个 TUN。managed target 下 primary session 可以调用 `vpn.restore`，它作用于主用户；
  `MainScopedMethods` 只包含 `teardown` 和 `update.install`
  （[contracts](../contracts.md#main-user-target-scope)）。display 四个方法不受 target 限制，由
  primary session 调用：target=main 选 target display，其他 target 选主用户 display（userId 0）；
  真机主用户 display 的密度修改未验证。typed `resolveCompanionOwner` 是
  primary-only 的 owner 查询，且需要 companion session：daemon 打开主用户（userId 0）App 的
  `BridgeProvider` 调 `resolveOwner`，由 uid 1000 在 Companion 主 App 进程里用主用户 Context 的
  `ConnectionOwners` 解析并返回 package；拒绝、无 companion 或无结果返回 null，不经过 generic
  dispatcher 或 exclusive gate。Managed Primary 的四参 `ConnectionOwners` 对 `companion-tun` 走这条
  通道，未安装 bridge 或 null 不回退本用户解析；每次查询是同步 provider open/call，不是表快照。
  双端状态合并/UI 未实现；真机 token 替换、daemon 重连、fd 生命周期、真实设备跨用户
  provider/owner、`ConnectivityManager`/`/proc/net` 与整体路径未验证。
- **profile owner**：参考策略 c6 里 `sprd_engineermode_app` 没有 `device_policy_service` 的
  `service_manager find`；AOSP 把 `device_policy_service` 归入 `app_api_service`，
  `untrusted_app_all` 有 `app_api_service` find。daemon 的本地 DPM 查询失败时，经 bridge 的
  `profileOwner` 方法让 App 用自己的 `DevicePolicyManager` 反射 `getProfileOwnerAsUser(int)`；
  App 的查询仍依赖隐藏 API 反射可用。任一层失败都是 owner 未知，不作为无 owner。
- **fd**：`appdomain appdomain:fd use`，可以传 fd；文件由 App 打开，daemon 只收 fd。安装包、
  应用列表和 companion TUN 都用这条路径，不通过 `/sdcard` 交换。companion TUN 的 fd 与 token 由
  companion 通过 typed `offerCompanionTun` 交给 daemon，primary 通过 `takeCompanionTun` 取新的
  duplicate 和 `CompanionTunTake(token)`；daemon 保留自己的句柄，两侧各自关闭自己的副本
  （[contracts](../contracts.md#companion-tun-descriptor)）。
- **文件**：`/data/local/tmp` 不能当交换区（app 读不到，工程模式进程也读不到）；共享文件放
  `/sdcard/tekit`，只用于 bootstrap 的脚本/标记和 App 自有的日志缓冲区，不用于进程间传递数据。
- **unix socket**：跨域 `connectto` 不给，别用 localabstract 通信。连接结果仍能判断 abstract 名字是否
  有人监听：内核先查名字再过 SELinux，`Connection refused` 是没有监听者，`Permission denied` 是有。

## 12.8 核对

两份参考策略：[policy-c6](acl/policy-c6)、[policy-c8](acl/policy-c8)，下面命令任选其一。

```bash
P=acl/policy-c8
sesearch -A $P -s sprd_engineermode_app -c file -p execute
sesearch -A $P -s sprd_engineermode_app -c service_manager -p find
sesearch -A $P -s shell -t package_service -c service_manager
seinfo $P -a appdomain -x
```

注意三点：策略是 vendor 层、缺 base 规则；没有 file_contexts，`app_process`/`/data/app/.../lib` 的
实际标签要设备上确认；uid 决定的是 Android 权限，域决定 SELinux，两者独立。
