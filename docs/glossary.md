# tekit 术语表

| 术语 | 含义 |
| --- | --- |
| App | `app.tekit` 应用本身。两个 Android 用户的安装落点共享包身份和代码。App 进程启动时识别 Android 用户，并在非 Main User 核验工作资料与本侧管理权限。 |
| Main User（主用户） | tekit 的 Main User 作用域对应 Android 用户 0。Companion 安装在该用户下，主侧设备策略、OEM 应用目录和域外包操作以该用户为作用域。 |
| Managed Profile（工作资料） | Android 的工作资料。Primary 安装于其中，tekit 通过资料指针定位该用户。 |
| 域内 / 域外 | 产品界面中的操作范围。域内对应 Primary 所在的 Managed Profile，域外对应 Main User。两个范围各自拥有 Android 包安装状态和 VPN 配置。 |
| Primary | 位于 tekit 资料指针指定的 Managed Profile 且通过管理检查的 `PRIMARY` 运行角色，负责产品 UX、Product State 和 VPN 核心。 |
| Companion | Main User 的 `COMPANION` 运行角色，接入 Daemon 并负责自动激活。产品入口和 VPN 转发需要主侧管理权限。 |
| Unsupported | 非 Main User 主进程无法确认资料指针、工作资料归属或本侧管理权限时的 `UNSUPPORTED` 运行角色。启动器显示工作资料的只读重装状态。 |
| UX（用户体验） | Primary provides settings, app management, Dock and status pages. Companion provides the Main User VPN page and a read-only view of shared preferences. |
| Bootstrap（首次安装引导） | 由主机发起的 tekit 工作资料建置入口。按资料指针部署 Primary，指针缺失时请求 Android 创建并记录资料。单独报告 Daemon 辅助启动结果。 |
| Activation（激活） | 启动面向指定 Managed Profile 的 Daemon，并用 Daemon 回连确认可用的过程。 |
| Daemon | `tekit-daemon`，负责固定资料目标的会话和系统操作，并在固定 Main User 作用域维护设备输出。 |
| AppSession | Daemon 已连接的一个 App 进程的会话记录，包含 UID、用户、已安装构建信息和系统服务连接。Primary 与 Companion 分别建立会话，Daemon 按会话识别和授权调用方。 |
| Daemon 实例交接 | 新 Daemon 向持有实例锁的 Daemon 请求让渡。持有者自行退出，新实例取得锁后开始服务。App 会话另行核对 `versionCode`。 |
| Profile Owner（资料所有者） | Android 在指定用户范围内授予管理应用的身份。Bootstrap 将 tekit 登记为新建工作资料的 Profile Owner。Main User 的管理身份需单独取得。 |
| Device Owner（设备所有者） | Android 赋予设备管理应用的系统身份。主侧产品入口和 VPN 转发要求本包在 Main User 拥有 Device Owner 或 Profile Owner 身份、已激活指定管理员组件并能读取本侧 VPN 策略。 |
| VPN 进程模式 | `VpnProcessMode` 标识本进程的 VPN 职责。Primary 使用 `CORE`，具有管理权限的 Companion 使用 `FORWARDER`，未装配 VPN 的进程使用 `DISABLED`。实际连接与运行状态见 [VPN 运行时](implementation/vpn-runtime.md)。 |
| Cross-profile bridge | Direct communication between Primary and Companion. Each channel uses a cross-profile Intent to deliver a separate URI grant and a ContentProvider to establish Binder access. Both channels use the same [work profile pointer](implementation/protocol.md#工作资料指针) and operate independently of Daemon. |
| Cross-profile VPN session | The [VPN channel](implementation/bridge.md#跨资料-vpn-会话) of the bridge. Primary publishes the VPN switch and core readiness. Companion supplies a copy of the Main User TUN file descriptor and resolves connection owners. |
| Status sharing | The [read-only channel](implementation/bridge.md#profile-status-sharing) of the bridge. Companion reads the automatic activation and VPN preferences saved by Primary. Either side can revoke this grant independently of the VPN session. |
| Product State（产品状态） | 由 Primary 持久化的配置、意图与业务记录，例如 Companion 设置意图、VPN 开关和安装认领。 |
| Device State（设备状态） | 由 Android 系统服务、系统设置及 OEM Provider 提供的设备事实，例如资料是否存在、包是否已安装、VPN 如何配置和目录行是否存在。 |
| Runtime State（运行时状态） | 进程内的当前状态，例如 Daemon 会话、收到的策略、密度试调计时器和 TUN 租约。由各进程持有，随进程退出结束。 |
| 工作资料系统包保留清单 | Bootstrap 创建资料时保留的系统包名集合。初始排除列表由设备实际系统包减去保留清单得到。 |
| 安装白名单 | OEM 的设备级设置 `Settings.Global.install_whitelist`，以包名记录安装放行项。 |
| 目录登记 | 向 Main User 的 OEM MDM 数据库写入包名、版本等元数据。登记结果描述目录行，安装结果由包服务和目标用户的安装状态确认。 |
| 应用列表变更排除项 | Primary 保存的 `appListBlocklist`。对应包的目录变更在审核时默认不选中，用户可以显式选中。 |
| 目录同步保留集合 | Primary 从托管应用、MDM 范围和未结算安装认领计算的集合。Daemon 生成目录同步计划时保留这些包的目录行。 |

角色和状态所有者见[架构](architecture/README.md)。产品记录格式和运行时状态见[状态实现](implementation/state.md)。
