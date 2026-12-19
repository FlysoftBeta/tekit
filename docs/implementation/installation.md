# 安装、卸载与更新

Primary (Managed Profile) 管理安装请求、目录归属和恢复状态。Daemon 的 `mdm.install` 与 `mdm.uninstall` 操作 Main User 的应用，涵盖从文件导入和从系统应用目录下载的包。Primary 与 Companion (Main User) 共用 `app.tekit` 的包身份，安装位置分别读取。PackageManager 在各用户范围中的查询结果用于确认位置与观测版本，目录版本和请求版本各有独立语义。

首次部署见 [bootstrap-helper.md](bootstrap-helper.md)，目录字段和刷新见 [mdm.md](mdm.md)，RPC 数据形状见 [protocol.md](protocol.md)，Companion 和资料的移除见 [removal.md](removal.md)。

## 导入软件包

`InstallPackages.prepare` 读取 APK、APKS、APKM 或 XAPK。普通文件按路径读取，内容 URI 通过可定位的描述符读取。描述符须支持定位。普通 APK 的根目录包含 `AndroidManifest.xml`，归档按 APK、OBB 和图标条目解析，bundletool 的 `splits/` 和 `asset-slices/` 取首个变体。基准 APK 的清单没有 `split` 字段。默认拆分选择取决于 ABI、密度和已安装拆分。`PreparedInstall` 保存读取器、大小、MD5 和拆分映射，由调用方关闭。

`ManagedApps.inspectForInstall` 读取基准 APK 的包名、版本号、版本名、签名证书 MD5、文件 MD5、大小和标签，拒绝 `app.tekit`、非正版本号和无签名 APK。`InstallActivity` 将打开的包交给 `ProductRuntime.installPackage`，结果写入 `lastInstallMessage`。

`ManagedApps.install` 与卸载共享 `PackageOperations.withLock`。它使用基准 APK 元数据构造目录行，额外设 `appId=0`、`iconUrl=null`、`downloadUrl=""`、`type=0`、`rating=0`，名称采用 APK 标签。在写目录前，持久化 `mdmScope` 和 `InstallClaim(packageName, versionCode, now)`，将包加入进程内 `PendingInstalls` 并刷新 VPN 配置快照。

`installCatalogueRow` 写入目录行，按基准 APK、选定拆分的顺序传送文件，再按 `MdmInstalled` 回读结果修正目录版本号和版本名。请求文件与 `files` 清单按同一顺序排列。RPC 截止时间为安装超时加 30 秒。成功后将包移入 `managedApps`，清除待处理标记与申请并更新 VPN 配置，随后写 OBB。OBB 失败返回 `InstallPackageException`，已完成的包安装保留。

| 失败位置 | `installClaims` |
| --- | --- |
| 写目录行失败 | 清除 |
| 安装 RPC 失败 | 仅当错误为 `mayHaveExecuted` 时保留 |
| 安装后的目录版本回写失败 | 保留 |

清除申请时同步清除 `PendingInstalls` 并刷新 VPN 配置。失败保留 `mdmScope`。非 RPC 安装失败包装为 `BAD_REQUEST`。VPN 配置读取当前进程的待处理状态，后续应用操作结算持久化的申请。

## 安装 RPC

`mdm.install` 要求 Primary 会话已附着，以及 Main User 的安装器与软件包服务可用。校验要求包名非空且不为 `app.tekit`，`versionCode` 和 `timeoutMs` 为正，描述符数为 1 至 64，与 `files` 数量一致，每个大小非负、MD5 为 32 位小写十六进制。目录中必须存在包名和版本号吻合的行。

Daemon 为每批 APK 创建一个 Main User 软件包安装会话，以 `base.apk` 和 `splitN.apk` 写入描述符内容。依据正预期大小检查读入上限与最终长度，同时检查可靠管道的写端错误及文件摘要。写入完成后同步并提交，失败时放弃会话。待用户操作映射为 `PERMISSION_DENIED`，其他提交失败映射为 `INTERNAL`。提交成功后最多 15 秒等待软件包服务报告达到目标的版本。

`FrameworkInstall` 负责安装会话与安装前置状态。目录行由调用方通过独立方法写入。安装会话成功后 `mdm.install` 发起目录刷新，并回读 Main User 的 `MdmInstalled(packageName, versionCode, versionName)`，空白版本名回退到版本号的文本。DaemonServer 持有请求描述符，安装器读取副本。

## Main User 卸载和系统应用目录

`mdm.uninstall` 要求 Primary 会话和 Main User 软件包服务，拒绝 `app.tekit`。它清理该包的安装状态，卸载后刷新 MDM，目录行归 `mdm.rowDelete` 管理。缺少已安装包视为成功。软件包删除最多等待 60 秒，要求用户操作映射为 `PERMISSION_DENIED`，内部错误且回读已不存在视为完成，其余失败映射为 `INTERNAL`。

`ManagedApps.uninstall` 调用 `mdm.uninstall`，容许 `NOT_FOUND`，随后调用 `mdm.rowDelete`。目录删除成功后才清除 `managedApps`、`mdmScope`、`installClaims` 和 `PendingInstalls` 并刷新 VPN 配置。目录删除失败保留本地归属供重试。应用目录清理按包进行。

`SystemApps` 的系统应用目录排除 `app.tekit`、`managedApps` 和 `mdmScope` 中的包。状态为 `INSTALLED`、`UPDATE_AVAILABLE`、`NOT_INSTALLED`、`VERSION_AHEAD` 或 `INVALID`。可用目录行要求正版本号、非负大小、32 位小写十六进制的文件及证书 MD5，以及带主机名的 HTTPS URL。安装接受 `NOT_INSTALLED` 和 `UPDATE_AVAILABLE`，边下载边校验包名、版本、证书、摘要和大小，以可靠管道交给安装会话。校验错误作为管道错误终止会话。下载和包操作不登记文件导入的应用归属。卸载仅调用 `mdm.uninstall`，目录记录由目录同步或独立的目录操作处理。

## tekit 安装更新

`update.install` 接收一个 `app.tekit` 基准 APK。目标包括 Primary 和调用开始时已安装的 Companion。缺少 Companion 时只处理 Primary，部署 Companion 由 `companion.setup` 负责。

App 从完整的 `tekit-<versionName>-<versionCode>.tar.zst` 或首卷 `*.tar.zst.00` 读取 `tekit/update/tekit.apk`。候选流读取两次，分别用于检查和传输。更新包拒绝不安全路径、缺失或重复 APK、空内容、超过 512 MiB 的条目和卷顺序错误。续卷按 `nextVolume(n)` 由用户选择，编号从 1 开始，第 2 卷对应 `.01`。App 拒绝拆分 APK、包名不符、缺少版本号或签名、签名不符及低于当前 Primary 的版本。

`SelfUpdate` 串行处理更新并先写入 `UpdateState(INSTALLING, targetVersionCode, targetMd5, startedAt)`，再通过 `callWithFile(update.install)` 传送一个描述符。RPC 超时为两个默认安装窗口（每个 600 秒）加回复宽限。成功回复推进到 `INSTALLED`，明确失败写入 `FAILED`，取消或可能已执行的 RPC 错误保留 `INSTALLING`。Primary 启动、Daemon 附着及宽限期结束时，`UpdateRecovery.settle` 按观测版本结算。达到目标版本即推进到 `COMPLETE`，超过总安装窗口加 60 秒而版本未达到目标则记录 `FAILED`。成功回复的 `INSTALLED` 状态可结算为 `COMPLETE`，已失败的记录也可根据后续观测版本转为完成。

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
- App 导入和目录操作见 [ManagedApps.kt](../../app/src/main/kotlin/app/tekit/ManagedApps.kt)、[InstallPackage.kt](../../app/src/main/kotlin/app/tekit/InstallPackage.kt) 和 [SystemApps.kt](../../app/src/main/kotlin/app/tekit/SystemApps.kt)。
- Daemon 安装与卸载入口见 [InstallHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/InstallHandlers.kt)、[UninstallHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/install/UninstallHandlers.kt) 和 [Installer.kt](../../daemon/src/main/kotlin/app/tekit/daemon/system/Installer.kt)。
- 自更新见 [SelfUpdate.kt](../../app/src/main/kotlin/app/tekit/SelfUpdate.kt)、[UpdatePackage.kt](../../app/src/main/kotlin/app/tekit/UpdatePackage.kt)、[UpdateHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateHandlers.kt) 和 [UpdateFlow.kt](../../daemon/src/main/kotlin/app/tekit/daemon/update/UpdateFlow.kt)。发布归档及卷命名见 [release.md](release.md)。
