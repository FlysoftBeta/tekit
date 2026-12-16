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
| `shell` | adb shell | 2000 |
| `untrusted_app` | 普通 App | 应用 uid |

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
- 工程模式进程能读已安装 APK 和 APK 里解压出的 `.so`，所以 `app_process` 可以从 `apk_data_file`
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
  不要拿 localabstract 当 App↔工程模式进程的通道。
- `/sdcard/tekit` 是三个域都能按存储权限读写的共享位置；`/data/local/tmp` 只有 shell 能读/执行，
  不能当跨 uid 交换区。

## 12.4 纯 CLI

uid 2000 的 `app_process` 进程里，设置、AppOps、安装都走 Android API；还需要 CLI 的是 Activity
启动（没有 ProcessRecord 时 `Context.startActivity` 用不了）和等待进程时运行的 `pidof`。

| 命令 | SELinux 链 | 结论 |
| --- | --- | --- |
| `sh`、系统二进制 | `shell_exec` / `system_file` 的 execute_no_trans | 能跑；工程模式进程跑不了 `/data/local/tmp` 里的自备文件 |
| `app_process` | `zygote_exec` execute_no_trans | 能跑；dex 必须在可读位置：已安装 APK ✓、自己 app_data ✓、`/data/local/tmp` ✗ |
| `content` | `sh` → `app_process`；`activity_service` find ✓；provider binder ✓ | 可用；工程模式页面以 uid 1000 执行脚本时可调用 |
| `am` | 同上；`activity_service` find ✓ | 可用；`am start -W` 打开工程模式（不传 `--user`）和其他用户 Activity（`--user <id>`） |
| `pm` / `cmd package` / `service call package` | 需要 `package_service` 的 `service_manager find` | shell 有；工程模式域没有 `package_service` find |
| `pm grant` / `appops set` / `settings put` | 对应服务 find + 权限 | shell 有；对应 Android API 是 `IPackageManager.grantRuntimePermission`、AppOps `setMode`、settings provider |
| `pm install --installer` 全链路 | 读 APK + 找 PMS + `INSTALL_PACKAGES` + installer 白名单 | shell 可用；安装也可走 shell 自己的 PackageInstaller session |

## 12.5 与 adb 侧通信

- appdomain 可 `connectto/read/write` adbd 的 unix socket；`adbd_socket`（socket 文件）只有
  `system_server` 可写。
- TCP：`adb reverse tcp:P tcp:P` 后连 `127.0.0.1:P`。`shell`、`app` 在 `netdomain`（`name_connect`
  放行）；工程模式进程是否在 `netdomain` 随设备策略，以 audit 为准。
- adbd 能读写 `/data/local/tmp`，但读不到 app 私有目录（只有 dir search / sock write）→ adb 不能
  直接取 app 数据，除非 debuggable + `run-as`。

## 12.6 与 app 通信

- **binder**：appdomain ↔ appdomain 可 `call`/`transfer`。App 导出 ContentProvider，
  uid 1000 的进程用 `getContentProviderExternal` attach，App 在 reply 里把调用方自己 find 不到的
  系统服务 binder 交出来（[10](10-bridge.md)）。Android 层需要 `exported` 与调用者 uid 校验。
- **fd**：`appdomain appdomain:fd use`，可以传 fd；文件由 App 打开，另一个进程只收 fd，两侧各自关闭
  自己的副本，不通过 `/sdcard` 交换。
- **文件**：`/data/local/tmp` 不能当交换区（app 读不到，工程模式进程也读不到）；共享文件放 `/sdcard/tekit`。
- **unix socket**：跨域 `connectto` 不给，别用 localabstract 通信。连接结果仍能判断 abstract 名字是否
  有人监听：内核先查名字再过 SELinux，`Connection refused` 是没有监听者，`Permission denied` 是有。
- **profile owner**：参考策略 c6 里 `sprd_engineermode_app` 没有 `device_policy_service` 的
  `service_manager find`；AOSP 把 `device_policy_service` 归入 `app_api_service`，
  `untrusted_app_all` 有 `app_api_service` find。App 侧查询 `DevicePolicyManager.getProfileOwnerAsUser(int)`
  仍依赖隐藏 API 反射可用；任一层失败都是 owner 未知，不作为无 owner。

## 12.7 核对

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
