# 12. ACL：sprd_engineermode_app 的边界

Android 权限检查使用 uid，SELinux 使用进程所在的安全域。uid 1000 可对应多个域，包括
`system_server`、`system_app`、`cmd_services` 和 `sprd_engineermode_app`。

以下比较工程模式、adb shell 和普通 App 的授权。`acl/` 中的 vendor 参考策略缺少 base 规则及
`file_contexts`，表格描述参考策略中可见的权限。设备上的拒绝记录可通过
`adb shell dmesg | grep avc` 核对。

## 12.1 三个域

| 域 | 入口 | 典型 uid |
| --- | --- | --- |
| `sprd_engineermode_app` | 工程模式 App | 1000 |
| `shell` | adb shell | 2000 |
| `untrusted_app` | 普通 App | 应用 uid |

三个域都有 `appdomain` 属性，Binder、adbd socket、`zygote_exec` 和 `apk_data_file` 受相应的公共规则约束。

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

`execute_no_trans` 表示执行后延续调用进程的域。执行 ELF 要求目标文件有执行授权，读取 APK 中的 dex
则要求对应文件可读。工程模式域可读 `apk_data_file`，但对自身私有目录缺少 ELF 执行权限，对
`/data/local/tmp` 缺少读取及执行权限。shell 对 `shell_data_file` 有执行权限，普通 App 对自有的
`app_data_file` 有参考策略中的 execute、execute_no_trans 和 execmod 授权。

## 12.3 能读什么、怎么通

| 资源 | `sprd_engineermode_app` | `shell` | `untrusted_app` |
| --- | --- | --- | --- |
| `/data/local/tmp` | 读不到 | 读写执行 | 写得到、读不到 |
| 应用私有目录 | 自己的 rwx | rwx，无 execute；别人的仍受 DAC/MLS 限制 | 自己的 rwx+exec |
| 已安装 APK | read + execute | read | read + execute |
| adbd 的 unix socket | connect/read/write | 同左 | 同左 |
| binder | appdomain↔appdomain、→`binderservicedomain`、`servicemanager` call | 同左 | 同左 |

- Binder `call` 和 `service_manager find` 是独立权限。参考策略 c6 中，工程模式域可查找
  `activity`、`appops`、`audio`、`user` 等服务，对 `package` 和 `device_policy` 缺少查找授权。
  shell 可查找 `activity` 和 `package`。
- UNIX socket 的 `connectto` 按源域与目标域授权。参考策略包含同域访问，以及工程模式域访问
  `cmd_services` 和 `engpc`，缺少普通 App 与工程模式域的授权。
- 三个域可按存储权限读写共享目录 `/sdcard/tekit`。`/data/local/tmp` 的读或执行权限只对 shell 可用。

## 12.4 纯 CLI

CLI 调用同时依赖可执行文件授权和下游服务授权。下表列出系统命令的主要检查。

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

- `appdomain` 对 adbd 的 UNIX socket 有 `connectto/read/write` 权限。`adbd_socket` 文件的写权限
  属于 `system_server`。
- `adb reverse tcp:P tcp:P` 的设备侧入口为 `127.0.0.1:P`。连接受 `name_connect` 约束，
  `shell` 和普通 App 属于 `netdomain`，工程模式域的属性以设备策略和 audit 为准。
- adbd 可读写 `/data/local/tmp`，访问 App 私有目录只有目录搜索及 socket 写入权限。
  debuggable 应用可通过 `run-as` 访问对应的应用数据。

## 12.6 与 app 通信

- **Binder**。两个 `appdomain` 域之间可 `call` 和 `transfer`。Provider 使用 Android 的导出规则和调用者
  uid 校验。见 [Binder 桥](10-bridge.md)。
- **fd**。`appdomain appdomain:fd use` 允许接收方使用经 Binder 传递的描述符，两侧分别管理自己的副本。
- **文件**。共享读取依赖共享存储授权。工程模式域和普通 App 对 `/data/local/tmp` 缺少读取权限。
- **UNIX socket**。普通 App 和工程模式域缺少跨域 `connectto` 权限。对于 abstract socket，内核先查找
  地址，再执行 SELinux 检查。参考表现为无监听者时 `Connection refused`，连接拒绝时 `Permission denied`。
- **Profile owner**。参考策略 c6 里 `sprd_engineermode_app` 没有 `device_policy_service` 的
  `service_manager find`；AOSP 把 `device_policy_service` 归入 `app_api_service`，
  `untrusted_app_all` 有 `app_api_service` find。App 侧查询 `DevicePolicyManager.getProfileOwnerAsUser(int)`
  也依赖隐藏 API 的反射可用性。服务不可达或反射失败时，owner 状态为未知。

## 12.7 核对

在本目录运行查询，`P` 可指定 [policy-c6](acl/policy-c6) 或 [policy-c8](acl/policy-c8)。

```bash
P=acl/policy-c8
sesearch -A $P -s sprd_engineermode_app -c file -p execute
sesearch -A $P -s sprd_engineermode_app -c service_manager -p find
sesearch -A $P -s shell -t package_service -c service_manager
seinfo $P -a appdomain -x
```

参考文件没有 file_contexts。核对设备时确认 `app_process` 和 `/data/app/.../lib` 的实际文件标签，
并分别检查 Android 权限和 SELinux 域。
