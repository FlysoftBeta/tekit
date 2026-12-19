# Bootstrap 实现

Bootstrap 负责首次部署 Primary (Managed Profile) 并启动面向该资料的 Daemon。主机安装器验证资料及其标记、Primary 安装和 Daemon 进程。Companion (Main User) 的安装和主用户配置由 `companion.setup` 负责。主机入口见 [boot/README.md](../../boot/README.md)，构建与发布包见 [release.md](release.md)，Daemon 的附着与会话见 [daemon.md](daemon.md)。

## 输入与安装结果

设备端入口 `BootstrapMain <apk> [--app-config <path>]` 接收一个包名为 `app.tekit` 的基准 APK。省略 APK 参数时，从 `CLASSPATH` 取路径。多余的 APK 参数、未知参数、重复或空白的 `--app-config` 均使入口退出 1，成功退出 0。

`--app-config` 是可选的原始字节文件，最大 64 KiB。文件缺失、读取失败或超限时，部署在资料准备前失败。Bootstrap 用无折行 Base64 将内容传给 `app.tekit.installer.APP_CONFIG`。Primary 在首次安装时验证并应用有效配置。配置格式与应用时机见 [state.md](state.md)。

部署依次确认 APK 元数据、准备目标资料、安装 Primary、配置目标权限、启动 Primary 与 Daemon，并重新确认目标安装。Daemon 的进程可见性等待窗口为 60 秒，RPC 可用性由 Primary 与 Daemon 的会话建立决定。VPN 授权由 Primary 调用 `VpnService.prepare`。Bootstrap 的目标权限配置与该授权分别完成。Bootstrap 对单个基准 APK 创建安装会话，应用安装的拆分 APK 契约见 [installation.md](installation.md)。

## 资料归属与重试

`ProfileSetup` 负责资料创建、标记及就绪确认。`Settings.Global.tekit_managed_profile_user` 由 Main User 的设置服务持有，值为十进制资料用户 ID，范围为 `1..99999`。创建后立即写入标记，随后以 500 毫秒间隔检查就绪，最长 60 秒。就绪要求资料运行且解锁。初始化标志可读时还要求已初始化。资料生命周期无 Profile Owner。

| 标记 | Main User 下的 Managed Profile | 决策 |
| --- | --- | --- |
| 缺失 | 无 | `CREATE` |
| 缺失 | 一个或多个 | `existing_without_marker` |
| 无效 | 任意 | `marker_invalid` |
| 有效 | 无 | `profile_missing` |
| 有效 | 多个 | `multiple` |
| 有效 | 唯一资料的 ID 不符 | `profile_mismatch` |
| 有效 | 匹配但处于停用或安静模式 | `disabled` 或 `quiet` |
| 有效 | 匹配、已启用且未处于安静模式 | `ADOPT` |

失败保留已完成的资料、标记、安装和进程状态，重试按同一决策表处理。资料冲突需要先核对标记与设备资料列表。标记也用于 Companion 的自动激活目标，并由 `managedProfile.delete` 在匹配时清除。资料移除的规则见 [removal.md](removal.md)。

## 进度与诊断

在 `/sdcard/tekit` 读取本次结果，启动时清理前次诊断标记。缺少 `profile.started` 表示资料任务未启动，存在启动标记且缺少 `profile.status` 表示任务未结束。资料任务执行窗口为 120 秒，Bootstrap 读取结果的窗口为 150 秒。任务超时记录 `rc=124 timeout=yes`。

| 文件 | 内容 |
| --- | --- |
| `profile.started` | 资料任务已启动 |
| `profile.log` | 资料任务的标准输出和错误输出，失败时返回日志尾部 |
| `profile.status` | 完成状态 `rc=<n> timeout=<yes或no>` |
| `profile.result` | 成功为 `userId=<id>`，失败为单行 `error=<reason>` |

只有 `rc=0 timeout=no` 加上有效的 `userId` 才确认资料阶段成功。零退出码而结果为空转为失败。设备端部署成功后清理位于 `/data/local/tmp` 的输入 APK，保留诊断文件。

## 升级与代码位置

- 主机安装器、Bootstrap 与资料准备任务共用状态文件字段、资料用户 ID 的范围及超时语义，格式变更需同步发布。
- 新建资料的系统软件包集合由随 APK 分发的策略计算，输入来自 Main User 的已安装包。系统包过滤和保留规则集中在 [SystemPackageFilter.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/SystemPackageFilter.kt)。
- 参数、退出和部署阶段见 [BootstrapMain.kt](../../adb/src/main/kotlin/app/tekit/adb/BootstrapMain.kt)，诊断格式见 [BootstrapScripts.kt](../../adb/src/main/kotlin/app/tekit/adb/BootstrapScripts.kt)，资料创建与就绪见 [ProfileSetup.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileSetup.kt)，资料判定见 [ProfileSetupRules.kt](../../daemon/src/main/kotlin/app/tekit/daemon/profile/ProfileSetupRules.kt)。
