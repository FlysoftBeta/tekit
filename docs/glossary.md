# tekit 术语表

| 术语 | 含义 |
| --- | --- |
| App | `app.tekit` 应用本身。两个 Android 用户的安装落点共享包身份和代码，App 进程根据所在用户解析运行角色。 |
| Main User（主用户） | tekit 的 Main User 作用域对应 Android 用户 0。Companion 可安装在该用户下，Daemon 的 Main User 策略、OEM 应用目录和普通 MDM 应用安装以该用户为作用域。 |
| Managed Profile（工作资料） | Android 中的一类资料。tekit 将 Bootstrap 创建或采用的工作资料作为 Daemon 目标，Primary 安装于其中。 |
| Primary | `app.tekit` 的 `PRIMARY` 运行角色，负责产品 UX、Product State 和 VPN 核心。业务描述中的 Managed Primary 指 Managed Profile 中的 Primary。 |
| Companion | `app.tekit` 在 Main User 中的 `COMPANION` 运行角色，负责系统入口、自动激活与 VPN 转发。 |
| UX（用户体验） | 用户在产品中看到和操作的界面与反馈。设置、dock 和状态等产品界面由 Primary 提供。 |
| Bootstrap（首次安装引导） | 由宿主发起的一次性操作，建立或采用 Managed Profile，在该资料中安装和启动 Primary，并启动以该资料为目标的 Daemon。 |
| Activation（激活） | 启动面向指定 Managed Profile 的 Daemon，并用 Daemon 回连确认可用的过程。 |
| Daemon | `tekit-daemon`，负责固定资料目标的会话和系统操作，并在固定 Main User 作用域维护设备输出。 |
| AppSession | Daemon 已连接的一个 App 进程的会话记录，包含 UID、用户、已安装构建信息和系统服务连接。Primary 与 Companion 分别建立会话，Daemon 按会话识别和授权调用方。 |
| Daemon 实例协调 | Daemon 启动时对已有实例进行识别，并根据启动模式、目标和版本决定让已有实例重新附着 App，或交接到接替实例。实例锁与交接属于进程生命周期。 |
| Profile Owner（资料所有者） | Android 赋予资料内某个管理应用的系统管理身份。它与资料本身、tekit 运行角色及 Daemon 目标各自独立。 |
| Product State（产品状态） | 由 Primary 持久化的配置、意图与业务记录，例如 Companion 设置意图、VPN 开关和安装认领。 |
| Device State（设备状态） | 由 Android 系统服务、系统设置及 OEM Provider 提供的设备事实，例如资料是否存在、包是否已安装、VPN 如何配置和目录行是否存在。 |
| Runtime State（运行时状态） | 进程内的当前状态，例如 Daemon 会话、收到的策略、密度试调计时器和 TUN 租约。由各进程持有，随进程退出结束。 |
| 安装白名单 | 系统的 `install_whitelist`，以包名记录安装相关的放行项，由安装和卸载路径维护。 |
| 资料包策略 | Bootstrap 创建 Managed Profile 时使用的包过滤及保留规则，从 Main User 已安装包计算新资料的系统包集合。 |
| 应用列表变更排除项 | Primary 保存的 `appListBlocklist`。对应包的目录变更在审核时默认不选中，用户可以显式选中。 |
| 目录同步保留集合 | Primary 从托管应用、MDM 范围和未结算安装认领计算的集合。Daemon 生成目录同步计划时保留这些包的目录行。 |

角色和状态所有者见[架构](architecture/README.md)。产品记录格式和运行时状态见[状态实现](implementation/state.md)。
