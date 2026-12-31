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

- binder 是通用通道，但 `service_manager` 的 `find` 是逐服务放行的：工程模式进程的名单里只有
  `activity`、`appops`、`audio` 等，**没有 `package`**；shell 的名单更长，含 `activity`、
  `package`。
- unix socket 跨域 `connectto` 基本不给：只有同域、以及工程模式进程 → `cmd_services`/`engpc`。
  不要拿 localabstract 当 App↔工程模式进程 通道。
- `/sdcard/tekit` 是三个域都能按存储权限读写的共享位置：`tekit-adb` 写 `row.sh`，工程模式进程
  从页面执行它；App 持有 `logbuffer`。daemon 的启动命令由工程模式页面以 argv 直接执行，不写脚本
  文件。`/data/local/tmp` 只有 shell 能读，不能当交换区。

## 12.4 启动与更新链路

1. **bootstrap（shell 域，一次 adb）**：host `boot/installer` 把 APK 推到 `/data/local/tmp`，
   运行 `tekit-adb`（uid 2000）。`tekit-adb` 用系统 Context 的 `PackageManager` 读 APK 元数据，
   `am start -W` 打开工程模式，写 `/sdcard/tekit/row.sh`，用 `UiAutomation` 驱动页面提交
   `/system/bin/sh /sdcard/tekit/row.sh`，等 `/sdcard/tekit/row.status`。之后它用 **shell 自己的
   PackageInstaller session**（installer `com.android.packageinstaller`）安装 `app.tekit`；
   用 `IPackageManager.grantRuntimePermission` 授予存储权限；用 settings provider（calling package
   `com.android.shell`）合并 `install_whitelist` 和无障碍设置，用 `com.android.shell` package Context
   写 `android:activate_vpn` 的 AppOps，最后 `am start` App。没有 `pm grant`、`appops set`、
   `settings` CLI，也没有 `su`/root。
2. **激活（App → uid 1000）**：App 用无障碍服务打开工程模式，把 `app_process` 命令行直接提交到
   Adb Shell：`/system/bin/app_process -cp <sourceDir> /system/bin
   --nice-name=tekit-daemon app.tekit.daemon.DaemonMain`（不带选项；Companion 用同一条命令行加
   `--replace --jump-engineermode --open-companion`，安装器替换加 `--replace`）。页面按空白拆 argv、不经过 shell；
   工程模式进程对 `apk_data_file` 有 read/execute，直接跑 App 的 dex 和 APK 里解压出的 `.so`。
   页面只负责启动，完成信号是 daemon 通过 bridge attach。managed profile 的页面进程是 uid 101000；
   带 `--jump-engineermode` 的 app-ID-1000 进程调用 `IActivityManager.startActivityAsUser` 打开
   user 0 的工程模式后退出，不取锁、不建 bridge、不改状态；在 user 0 里 uid 1000 进程忽略该 flag
   并启动 daemon。
3. **拿系统服务**：App 用 `ActivityThread` 反射取 `IPackageManager`，用 `ServiceManager` 反射取
   `window`、`usagestats` 和 Android 10+ 的 `activity_task`，通过 `app.tekit.bridge` 把这些 binder
   交给 uid 1000 的 `tekit-daemon`（appdomain 之间 `call`/`transfer` 放行；之后对 `system_server` 的
   `call` 也放行），由它按 uid 1000 调服务。session 的归属与 uid 判定见
   [03.8](03-install.md#38-谁在装身份与-session-归属)。
4. **自更新**：更新就是**安装新版本的 `app.tekit` APK**（dex + native 都在里面），由 uid 1000 的
   `tekit-daemon` 用 App 交来的 `IPackageInstaller` 完成（`INSTALL_PACKAGES`、`install_whitelist`、
   installer 见 [03](03-install.md)）；装完 `system.restart` 用新的 `sourceDir` 重启 `app_process`。

不需要动态 dex loader，也不需要从 `shell_data_file` 借道。bootstrap 的 APK 和 appConfig 可以放在
`/data/local/tmp`，但 `row.sh` 和完成标记必须放在 `/sdcard/tekit`。

## 12.5 纯 CLI（bootstrap 用）

`tekit-adb` 是 uid 2000、跑在 `app_process` 里的进程：设置、AppOps、安装都走 Android API；
唯一还需要 CLI 的是 Activity 启动（没有 ProcessRecord 时 `Context.startActivity` 用不了）。
`row.sh` 里的 `content` 是工程模式页面以 uid 1000 执行的，不是 bootstrap 的 CLI。

| 命令 | SELinux 链 | 结论 |
| --- | --- | --- |
| `sh`、系统二进制 | `shell_exec` / `system_file` 的 execute_no_trans | 能跑；工程模式进程跑不了 `/data/local/tmp` 里的自备文件 |
| `app_process` | `zygote_exec` execute_no_trans | 能跑；dex 必须在可读位置：已安装 APK ✓、自己 app_data ✓、`/data/local/tmp` ✗ |
| `content` | `sh` → `app_process`；`activity_service` find ✓；provider binder ✓ | 可用；但只在 `/sdcard/tekit/row.sh` 里由 uid 1000 页面执行；bootstrap 不直接调 |
| `am` | 同上；`activity_service` find ✓ | bootstrap 实际用的一条 CLI；`am start -W` 打开工程模式和 App |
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
  系统服务 binder 交给 uid 1000 进程使用（[10](10-bridge.md)）。Android 层需要 `exported` 与 uid 校验。
- **fd**：`appdomain appdomain:fd use`，可以传 fd；文件由 App 打开，daemon 只收 fd。安装包和
  应用列表都用这条路径，不通过 `/sdcard` 交换。
- **文件**：`/data/local/tmp` 不能当交换区（app 读不到，工程模式进程也读不到）；共享文件放
  `/sdcard/tekit`，只用于 `row.sh`、日志与标记（含 App 的 `logbuffer`），不用于大 payload。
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
