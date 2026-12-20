# 安装、卸载与更新

Primary (Managed Profile) 提供域内安装，并管理域外目录和安装请求。域内流程由 Android 的公开 `PackageInstaller` 处理。域外流程由 Daemon 操作 Main User 的目录和软件包。各用户的包查询提供对应用户的安装事实，Android 可在用户之间共享同包名应用的版本。请求版本、目录版本和观测版本各有独立语义。

首次部署由 Bootstrap 在指针指定的工作资料中安装单个基准 APK，等待 Primary 页面就绪回执。新资料创建成功即写入指针。流程见 [Bootstrap 实现](bootstrap-helper.md)。目录字段和刷新见 [mdm.md](mdm.md)，RPC 数据形状见 [protocol.md](protocol.md)，Companion 和资料的移除见 [removal.md](removal.md)。

## 导入软件包

`InstallPackages.prepare` 读取 APK、APKS、APKM 或 XAPK。普通文件按路径读取，内容 URI 通过可定位的描述符读取。普通 APK 的根目录包含 `AndroidManifest.xml`，归档按 APK、OBB 和图标条目解析，bundletool 的 `splits/` 和 `asset-slices/` 取首个变体。基准 APK 的清单没有 `split` 字段。默认拆分选择考虑设备 ABI 和密度，域内流程也参考当前资料中已安装的拆分。`PreparedInstall` 保存读取器、大小、MD5 和拆分映射，由 `InstallViewModel` 持有并关闭。

读取基准 APK 时提取包名、版本号、版本名、签名证书 MD5、文件 MD5、大小和标签，并拒绝 `app.tekit`、非正版本号和无签名 APK。两个入口都要求应用运行于 Primary。

| 窗口 | 用户操作 | 结果与后续操作 |
| --- | --- | --- |
| `InstallActivity` | 域内安装 | 通过当前工作资料的系统安装会话提交，按回执和读回结果显示安装状态。 |
| `OutsideInstallActivity` | 登记目录 | 当前版本未知时请用户确认登记。登记成功可返回软件包详情，由用户单独发起安装。 |
| `OutsideInstallActivity` | 域外安装 | Primary 判定安装完成、结果待核对或失败。结果待核对时只提供关闭操作。 |

操作执行期间由该操作持有 `PreparedInstall`。登记结果、确认窗口和可重试失败将文件交回页面。安装完成、结果待核对或窗口永久关闭后，在文件读写结束时释放资源。

## 域内安装与卸载

[`InstallViewModel.installInProfile`](../../app/src/main/kotlin/app/tekit/ui/InstallViewModel.kt) calls [`ProfileApps.install`](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileApps.kt) for ordinary APKs in the Managed Profile. This function opens a `MODE_FULL_INSTALL` session with the current user's Android `PackageInstaller`. It uses the same path whether Daemon is connected or offline. The `mdm.install` operation targets Main User.

[AOSP 9](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/core/java/com/android/server/pm/PackageInstallerSession.java#L307-L352) checks installation privileges when deciding whether a session needs user confirmation. For a new APK, tekit running as an unaffiliated Profile Owner with ordinary app permissions needs system confirmation. The owner exemption covers Device Owner and affiliated Profile Owner. [Profile affiliation](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-9.0.0_r1/services/devicepolicy/java/com/android/server/devicepolicy/DevicePolicyManagerService.java#L10729-L10756) requires a Device Owner and an affiliation ID shared by the profile and the system user.

[Installation source policy](../primitives/03-install.md#工作资料的安装策略) determines whether tekit can request an install. [Bootstrap](bootstrap-helper.md#部署授权) configures source access when the profile permits it. The [Android 9 tests](emulator.md#android-9-域内安装确认) exercise the framework decision independently of the OEM `install_whitelist` setting.

Primary 写入基准 APK 与用户选定的拆分时校验文件摘要，逐个同步后提交。每次提交使用独立的回执标识，由私有接收器 [`InstallStatusReceiver`](../../app/src/main/kotlin/app/tekit/InstallStatusReceiver.kt) 分发给对应会话。

收到待确认或被阻止的回执时，Primary 检查工作资料的[安装策略](../primitives/03-install.md#工作资料的安装策略)。资料禁止安装应用或禁止启用未知来源时，安装页说明对应限制。策略允许安装但 tekit 缺少安装来源授权时，安装页提示重新运行 Bootstrap。设备验证分别覆盖[策略拒绝](emulator.md#android-9-域内安装受限)和[系统确认](emulator.md#android-9-域内安装确认)。

| 系统回执 | 安装页结果 |
| --- | --- |
| `STATUS_PENDING_USER_ACTION` | 打开系统确认界面并继续等待。确认 Intent 缺失或无法打开时报告失败 |
| `STATUS_SUCCESS` | 通过工作资料的 `PackageManager` 读回包名和 `longVersionCode`。两者均与安装包一致时才确认成功并写入所附 OBB |
| `STATUS_FAILURE_ABORTED` | 安装已取消 |
| `STATUS_FAILURE_BLOCKED` | 安装被系统阻止 |
| 其他状态 | 系统安装失败 |

系统报告成功后，如果读回失败、包缺失或版本不符，安装页提示无法确认结果，释放源文件并只提供关闭操作。系统失败文案可附带回执的 `EXTRA_STATUS_MESSAGE`。安装成功后写入当前资料共享存储的 `Android/obb/<package>`，写入遇到 I/O 或权限错误时，安装页在成功结果中显示 OBB 警告。查询应用启动入口失败时保留安装成功结果，隐藏“打开”按钮。

In **My Apps (我的应用)**, Android handles uninstall confirmation. On `RESULT_OK`, Primary checks the requested package against the first successful `PackageManager` list read in the Managed Profile. Absence confirms removal. If the package is present, the page reports that it remains installed. A missing target or a failed read leaves the result unconfirmed. A failed read can be retried. After a successful read, reinstalling the same package updates the list without changing the earlier uninstall result. Cancellation, refusal and other errors use the system result code.

## 域外文件登记与安装

Primary owns one [ManagedApps](../../app/src/main/kotlin/app/tekit/primary/apps/ManagedApps.kt) instance. It reads and writes product records through `PrimaryState` and binds each multi-call operation to a ready Daemon session. `PackageOperations.withLock` serializes catalogue changes, Main User package changes and app list submission. [APK inspection](../../app/src/main/kotlin/app/tekit/primary/apps/ApkInspection.kt) supplies package metadata. Outside Apps rejects archives containing OBB files.

- **Register in the MDM catalogue.** `registerOutside` checks the installed Main User version. A version mismatch blocks registration. An unknown version requires confirmation. Primary saves the package in `mdmScope` and calls `mdm.rowWrite` with the base APK metadata and label. The row uses `appId=0`, `iconUrl=null`, `downloadUrl=""`, `type=0` and `rating=0`. Primary rolls back a new scope entry if the RPC definitely did not execute.
- **Install the APK.** `installOutside` requires membership in `mdmScope`. Daemon checks the catalogue package and version. Primary saves an `InstallClaim(packageName, versionCode, claimedAt)`, marks the package in `PendingInstalls` and refreshes the VPN configuration. The RPC deadline allows 30 seconds beyond the install timeout. On success, Primary verifies the receipt package, updates `managedApps` and settles the claim. If the request definitely did not execute, Primary restores the previous claims and pending flag. Otherwise an uncertain outcome keeps the claim until a catalogue refresh observes the requested Main User package and version. Settling the last claim for a package clears its pending flag and refreshes the VPN configuration.
- **Delete a catalogue entry.** `deleteOutsideRegistration` calls `mdm.rowDelete` and removes the package from `mdmScope` on success. The OEM management service can remove an app after checking the refreshed catalogue.
- **Uninstall the package.** `uninstallOutside` accepts success or `NOT_FOUND` from `mdm.uninstall`, clears the package from `managedApps`, `installClaims` and `PendingInstalls`, and refreshes the VPN configuration. The catalogue entry remains until explicitly deleted.

登记范围或安装申请保存失败时，Primary 终止请求。域外操作已完成但本地记录保存失败时，界面分别提示操作结果和保存错误。

## 域外安装 RPC

`mdm.install` 要求 Primary 会话已附着，以及 Main User 的安装器与软件包服务可用。校验要求包名非空且不为 `app.tekit`，`versionCode` 和 `timeoutMs` 为正，描述符数为 1 至 64，与 `files` 数量一致，每个大小非负、MD5 为 32 位小写十六进制。目录中必须存在包名和版本号吻合的行。

Daemon 为每批 APK 创建一个 Main User 软件包安装会话，以 `base.apk` 和 `splitN.apk` 写入描述符内容。依据正预期大小检查读入上限与最终长度，同时检查可靠管道的写端错误及文件摘要。写入完成后同步并提交，失败时放弃会话。待用户操作映射为 `PERMISSION_DENIED`，其他提交失败映射为 `INTERNAL`。提交成功后最多 15 秒等待软件包服务报告达到目标的版本。

`FrameworkInstall` 负责安装会话与安装前置状态，目录写入通过独立的 `mdm.rowWrite` 执行。安装会话成功后 `mdm.install` 发起目录刷新，并回读 Main User 的 `MdmInstalled(packageName, versionCode, versionName)`，空白版本名回退到版本号的文本。DaemonServer 持有请求描述符，安装器读取副本。

## Main User 卸载和系统应用目录

`mdm.uninstall` 要求 Primary 会话和 Main User 安装器，拒绝 `app.tekit` 以及当前 Main User 的始终开启 VPN 提供者。它清理该包的安装白名单条目，卸载后刷新 MDM，目录行归 `mdm.rowDelete` 管理。缺少已安装包视为成功。软件包删除最多等待 60 秒，要求用户操作映射为 `PERMISSION_DENIED`，内部错误且回读已不存在视为完成，其余失败映射为 `INTERNAL`。

`SystemApps` 的系统应用目录排除 `app.tekit`、`managedApps`、`mdmScope` 和 `installClaims` 中的包。状态为 `INSTALLED`、`UPDATE_AVAILABLE`、`NOT_INSTALLED`、`VERSION_AHEAD` 或 `INVALID`。可用目录行要求正版本号、非负大小、32 位小写十六进制的文件及证书 MD5，以及带主机名的 HTTPS URL。安装接受 `NOT_INSTALLED` 和 `UPDATE_AVAILABLE`，使用现有目录行的下载地址，边下载边校验包名、版本、证书、摘要和大小，以可靠管道交给安装会话。校验错误作为管道错误终止会话。安装结果取自 Main User 软件包服务，目录版本由目录登记和清单同步管理。安装和卸载仅作用于 Main User 的系统应用流程，归属保存在 OEM 目录。卸载调用 `mdm.uninstall` 后保留目录项。

## tekit 安装更新

`update.install` 接收一个 `app.tekit` 基准 APK。目标包括 Primary 和调用开始时已安装的 Companion。缺少 Companion 时只处理 Primary，部署 Companion 由 `companion.setup` 负责。

App 从完整的 `tekit-<versionName>-<versionCode>.tar.zst` 或首卷 `*.tar.zst.00` 读取 `tekit/update/tekit.apk`。候选流读取两次，分别用于检查和传输。更新包拒绝不安全路径、缺失或重复 APK、空内容、超过 512 MiB 的条目和卷顺序错误。续卷按 `nextVolume(n)` 由用户选择，编号从 1 开始，第 2 卷对应 `.01`。App 拒绝拆分 APK、包名不符、缺少版本号或签名、签名不符及低于当前 Primary 的版本。

`SelfUpdate` 串行处理更新并先写入 `UpdateState(INSTALLING, targetVersionCode, targetMd5, startedAt)`，再通过 `callWithFile(update.install)` 传送一个描述符。RPC 超时为两个默认安装窗口（每个 600 秒）加回复宽限。成功回复推进到 `INSTALLED`，明确失败写入 `FAILED`，取消或可能已执行的 RPC 错误保留 `INSTALLING`。

Primary 启动、Daemon 附着及宽限期结束时，[`UpdateRecovery`](../../app/src/main/kotlin/app/tekit/primary/update/UpdateRecovery.kt) 读取本机版本，再持有 `PrimaryState` 的写锁核对更新记录。读取版本期间，若更新记录发生变化，恢复任务会丢弃本次读数。

| 记录阶段 | 结算条件与结果 |
| --- | --- |
| `INSTALLING` | 本机版本达到目标时记为 `COMPLETE`。超过总安装窗口加 60 秒且版本低于目标时记为 `FAILED`。 |
| `INSTALLED` | 已收到安装成功回复，结算为 `COMPLETE`。 |
| `FAILED` | 后续读到本机版本达到目标时记为 `COMPLETE`。 |

### Daemon 安装顺序与异常

`UpdateHandlers` 在调用开始捕获 Main User 和目标资料的软件包服务与安装器、会话、目录、Main User 设置和系统 Context，供应用替换期间使用。Daemon 校验目标包名、版本、签名格式、32 位小写十六进制 MD5、正大小、正超时和单描述符。App 进程处于持久运行状态时拒绝更新。读取 Primary 和 Companion 的当前安装信息，Companion 的 `NOT_FOUND` 进入缺位分支，其余查询错误原样传播。签名须匹配每个已安装位置，版本须至少达到各位置的最大观测版本。预检失败不会进入写入阶段。

| Companion | 安装顺序 |
| --- | --- |
| 已安装 | 写入目标 self row，从请求流更新 Companion，回读实际版本及源 APK 路径并同步目录行，刷新 MDM，再从该源 APK 更新 Primary |
| 缺位 | 从请求流安装 Primary，刷新 MDM |

两个分支均校验 Primary 的签名、版本和源 APK 路径，返回 `UpdateStatus(INSTALLED, targetVersionCode)`，并安排回复后 500 毫秒从 Primary 的源路径重启 Daemon。Daemon 重启失败保留当前实例，记录 `lastError`。

Companion 安装失败时，调用开始捕获的 Companion 会话仍有效则恢复 self row。会话缺失或已变更时保留目标行并记录 `lastError`，同时传播原始失败。Companion 回读或目录回写失败在启动 Primary 更新前结束。部分安装失败会记录可回读的安装状态与会话。Primary 的回读满足目标版本、签名和源路径条件时安排重启。Primary 的观测版本决定异常后的最终结算。

## 升级与代码位置

- 拆分文件的请求描述符、期望大小与摘要必须保持一一对应。目录行、安装请求、已安装观测值分别更新。
- 更新流只消费一次。已安装 Companion 分支从它的安装源路径更新 Primary，缺位分支直接消费请求流。修改更新阶段需同步 `UpdatePhase`、RPC 结果和 Primary 恢复逻辑。
- App 导入和包操作见 [InstallPackage.kt](../../app/src/main/kotlin/app/tekit/primary/apps/InstallPackage.kt)、[ProfileApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileApps.kt)、[ManagedApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ManagedApps.kt) 和 [SystemApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/SystemApps.kt)。
- Daemon 安装与卸载入口见 [InstallHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/InstallHandlers.kt)、[UninstallHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/UninstallHandlers.kt) 和 [Installer.kt](../../daemon/src/main/kotlin/app/tekit/daemon/system/Installer.kt)。
- 自更新见 [SelfUpdate.kt](../../app/src/main/kotlin/app/tekit/primary/update/SelfUpdate.kt)、[UpdatePackage.kt](../../app/src/main/kotlin/app/tekit/primary/update/UpdatePackage.kt)、[UpdateHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt) 和 [UpdateFlow.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt)。发布归档及卷命名见 [release.md](release.md)。
