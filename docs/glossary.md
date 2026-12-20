# tekit 术语表

| 术语 | 含义 |
| --- | --- |
| App | `app.tekit` 应用本身。两个 Android 用户的安装落点共享包身份和代码。App 进程启动时识别 Android 用户，并在非 Main User 核验工作资料与本侧管理权限。 |
| Main User（主用户） | tekit 的 Main User 作用域对应 Android 用户 0。Companion 安装在该用户下，主侧设备策略、OEM 应用目录和域外包操作以该用户为作用域。 |
| Managed Profile（工作资料） | Android 托管注册的工作资料。Primary 安装于其中，Bootstrap 验证并记录该资料作为 Daemon 目标。 |
| 域内 / 域外 | 产品界面中的操作范围。域内对应 Primary 所在的 Managed Profile，域外对应 Main User。两个范围各自拥有 Android 包安装状态和 VPN 配置。 |
| Primary | 通过工作资料管理检查的 `PRIMARY` 运行角色，负责产品 UX、Product State 和 VPN 核心。 |
| Companion | Main User 的 `COMPANION` 运行角色，接入 Daemon 并负责自动激活。产品入口和 VPN 转发需要主侧管理权限。 |
| Unsupported | 非 Main User 进程无法确认工作资料归属或本侧管理权限时的 `UNSUPPORTED` 运行角色。启动器显示工作资料的只读重装状态。 |
| UX（用户体验） | 用户在产品中看到和操作的界面与反馈。设置、dock 和状态等产品界面由 Primary 提供。 |
| Bootstrap（首次安装引导） | 由宿主发起的部署接续。验证已经由 Android 托管注册的 Managed Profile 和 tekit 的 Profile Owner 身份，安装并启动 Primary，再以该资料为目标启动 Daemon。 |
| Activation（激活） | 启动面向指定 Managed Profile 的 Daemon，并用 Daemon 回连确认可用的过程。 |
| Daemon | `tekit-daemon`，负责固定资料目标的会话和系统操作，并在固定 Main User 作用域维护设备输出。 |
| AppSession | Daemon 已连接的一个 App 进程的会话记录，包含 UID、用户、已安装构建信息和系统服务连接。Primary 与 Companion 分别建立会话，Daemon 按会话识别和授权调用方。 |
| Daemon 实例协调 | Daemon 启动时对已有实例进行识别，并根据启动模式、目标和版本决定让已有实例重新附着 App，或交接到接替实例。实例锁与交接属于进程生命周期。 |
| Profile Owner（资料所有者） | Android 托管注册赋予工作资料内管理应用的系统身份。Primary 的产品页要求 tekit 持有该身份、已启用指定管理员组件并能读取本侧 VPN 策略。 |
| Device Owner（设备所有者） | Android 赋予设备管理应用的系统身份。主侧产品入口和 VPN 转发要求本包在 Main User 拥有 Device Owner 或 Profile Owner 身份、已激活指定管理员组件并能读取本侧 VPN 策略。 |
| 跨资料 VPN 会话 | 由 Primary 发起、经用户在 Main User 确认建立的连接，发布 VPN 意图和核心状态，传递 Main User 的 TUN 租约与连接归属请求。 |
| 状态共享 | 用户在 Primary 发起并在 Companion 确认的只读授权。Companion 直接查询 Primary 保存的自动激活和 VPN 开关偏好，任一侧可撤销。 |
| Product State（产品状态） | 由 Primary 持久化的配置、意图与业务记录，例如 Companion 设置意图、VPN 开关和安装认领。 |
| Device State（设备状态） | 由 Android 系统服务、系统设置及 OEM Provider 提供的设备事实，例如资料是否存在、包是否已安装、VPN 如何配置和目录行是否存在。 |
| Runtime State（运行时状态） | 进程内的当前状态，例如 Daemon 会话、收到的策略、密度试调计时器和 TUN 租约。由各进程持有，随进程退出结束。 |
| 安装白名单 | 系统的 `install_whitelist`，以包名记录安装相关的放行项，由安装和卸载路径维护。 |
| 应用列表变更排除项 | Primary 保存的 `appListBlocklist`。对应包的目录变更在审核时默认不选中，用户可以显式选中。 |
| 目录同步保留集合 | Primary 从托管应用、MDM 范围和未结算安装认领计算的集合。Daemon 生成目录同步计划时保留这些包的目录行。 |

角色和状态所有者见[架构](architecture/README.md)。产品记录格式和运行时状态见[状态实现](implementation/state.md)。
