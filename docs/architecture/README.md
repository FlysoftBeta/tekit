# tekit 架构

本页按业务维度说明角色、状态所有者、跨用户边界和失败后的状态。功能的在线依赖见[是否依赖 Daemon](#daemon-dependencies)。产品意图见[构想](../idea/first-install.md)，平台能力见 [Primitive](../primitives/README.md)，接口和代码路径见[实现](../implementation/README.md)。术语见[术语表](../glossary.md)。

<a id="installation-and-roles"></a>

## 安装身份与运行角色

`app.tekit` 以同一包名和签名标识整套安装。Android 分别记录 Main User 与 Managed Profile 的安装状态，应用代码和构建版本由设备共享。进程启动时按 Android 用户识别 Main User，在其他用户核验资料归属和工作资料管理权限。

| Android 落点与管理条件 | tekit 角色 | 职责 |
| --- | --- | --- |
| Main User 下由 tekit 指针指定的 Managed Profile，管理检查通过 | Primary（`PRIMARY`） | 提供产品 UX、域内包操作，保存 Product State，运行 VPN 核心，发出设置、更新和移除请求 |
| Main User | Companion（`COMPANION`） | 接入 Daemon 并负责自动激活。通过主侧管理检查后提供产品入口和 VPN 转发能力 |
| 非 Main User 且资料指针不匹配、归属未知或工作资料管理检查失败 | `UNSUPPORTED` | 启动器显示工作资料的只读重装状态 |

Primary 主进程核对[工作资料指针](../implementation/protocol.md#工作资料指针)与当前用户 ID，并要求 tekit 是本侧 Profile Owner、指定管理员组件已激活且可读本侧 VPN 策略。主侧 VPN 管理检查接受本侧 Device Owner 或 Profile Owner，并要求同样的管理员组件和策略访问。主侧检查失败时，Companion 的受限入口显示只读权限状态。状态共享使用各自当前的 Android 管理身份和独立的 URI 读授权。主进程角色和 VPN 装配在每次进程启动时确定，产品入口检查当前权限。条件和代码入口见 [App 实现](../implementation/app.md#进程与角色)。

Daemon 是由启动入口拉起的 UID 1000 进程，拥有一个 Managed Profile 目标和固定的 Main User 作用域。会话分别向两个 App 进程建立，并按角色授权。Primary 只在同一次 Binder 接入完成版本核对、策略提交和权限读取后开放设备操作。Companion 自己的接入负责 Dock 跳转与 Daemon 激活观察。系统入口跳转经 Daemon 中转，VPN 转发和状态共享各由用户授权。Android 的用户边界称为 Managed Profile 和 Main User。界面里的「域内」指当前 Managed Profile，「域外」指 Main User 的作用域。

```mermaid
flowchart LR
  subgraph Managed["Managed Profile"]
    Primary["Primary｜产品 UX、产品状态、VPN 核心"]
  end
  subgraph Main["Main User"]
    Companion["Companion｜激活、转发、系统入口"]
    Outputs["Main User 设置与系统服务"]
  end
  Primary <-->|"用户授权的 VPN 会话"| Companion
  Companion -->|"单条 URI 读授权与只读 Binder"| Primary
  Primary ---|"Primary 会话"| Daemon["Daemon｜固定资料目标"]
  Companion ---|"Companion 会话"| Daemon
  Daemon -->|"固定 Main User 作用域"| Outputs
```

> **思路** 两个 Android 用户分别拥有自己的包和 VPN 状态，设备管理、VPN 转发和偏好查询各有独立的跨用户入口。

<a id="daemon-dependencies"></a>

## 是否依赖 Daemon

| 功能 | 是否依赖 Daemon 在线 | 执行者与前提 |
| --- | --- | --- |
| Primary 设置、状态和资料内 dock 入口 | 否 | Primary 通过 Android 管理权限检查。权限缺失时只显示重装指引。 |
| 域内包列表、启动和卸载 | 否 | Primary 使用当前资料的包服务和卸载界面，卸载后核对该包是否已从资料内移除。 |
| 域内安装 | 否 | Primary 向当前资料的 `PackageInstaller` 提交请求。Android 决定是否需要用户确认。Primary 收到成功回执后核对资料内的包名和版本。 |
| 域外包状态、安装和卸载 | 是 | Daemon 使用 Main User 的包服务。域外安装要求 OEM 目录有匹配的包名和版本。 |
| OEM MDM 数据库读取、登记、删除、审核应用和刷新 | 是 | Daemon 在 Main User 调用 OEM Provider 及目录刷新接口。 |
| 域内 VPN 配置、启停和核心运行 | 否 | Primary 保存开启意图和核心配置，管理本用户 VPN。运行需要已解锁的资料、本侧有效的管理身份、tekit 的 Always-on VPN、Lockdown 与授权。核心可单独运行。 |
| 域外 VPN 配置、启停、转发和连接归属 | 否 | Main User 需要安装 Companion、本侧有效的管理身份、tekit 的 Always-on VPN、Lockdown 与授权。转发需要用户确认的跨资料会话、已确认的开启意图和就绪的 Primary 核心。 |
| 打开本地管理员登录窗口 | 是 | 需要 VPN 已运行，打开系统登录界面由 Daemon 执行。 |
| Companion 安装与设置、主侧设备策略、显示试调 | 是 | Primary 提交意图，Daemon 应用并读回 Main User 设备状态。Companion 的安装配置与 Android 管理身份、VPN 配对各有独立前提。 |
| Main User 启动器或 Assistant 跳转 Primary dock | 是 | Companion 通过主侧管理检查后，经自己的 Daemon 会话发起固定目标跳转。 |
| tekit 安装更新、Companion 移除、Managed Profile 删除 | 是 | Daemon 执行产品内的维护操作。 |
| 首次部署与手动或自动激活 | 无需已在线 | Bootstrap 在指针指定的资料中部署 Primary，以页面回执确认就绪并单独报告 Daemon 辅助启动。激活负责启动 Daemon，用回连确认结果。 |
| 更改自动激活设置 | 是 | Primary 在状态页显示保存值。Daemon 就绪时允许修改，域外设置由 Daemon 写入。保存与域外写入分开完成。 |
| 判断是否启用自动激活 | 否 | Companion 读取上次成功写入的 Main User 镜像。缺失或无效时禁止自动尝试。 |
| 在 Companion 查看 Primary 保存的自动激活和 VPN 开关偏好 | 否 | 用户确认状态共享后，Companion 通过独立的 Android URI 读授权查询。两端须与[工作资料指针](../implementation/protocol.md#工作资料指针)指定的来源一致，资料须可用且已解锁。 |

<a id="ownership"></a>

### 状态所有者

| 状态 | 权威来源与写入边界 |
| --- | --- |
| Product State | Primary 的持久化记录。包括配置、Companion 设置意图、VPN 意图、托管应用与安装认领、MDM 范围、应用列表屏蔽项、显示试调记录、更新记录和日志过滤。 |
| 状态共享 | Primary 保存发出的授权并提供两项已保存偏好的查询。Companion 保存授权 URI，前台显示查询结果。Android 管理 URI 访问权限，任一侧可撤销共享。 |
| Main User 的设备策略输出 | Primary 保存意图并推送策略，由 Daemon 在固定作用域写入系统设置。Companion 读取自动激活镜像、跟随系统 VPN 选择。 |
| Android 用户与安装状态 | Android 用户、设备策略和包服务管理资料、Profile Owner 与安装状态。Bootstrap 读写 tekit 工作资料指针，Daemon 执行资料删除并清理匹配的指针。 |
| MDM 目录 | OEM mdmservice Provider 拥有目录行。Primary 决定管理范围和批准的变更，Daemon 执行读写。 |
| 显示 | Daemon 拥有 Main User 的密度基线、运行中的试调计时和回退。Primary 保存试调记录。 |
| VPN | Primary 拥有开启意图、核心和规则配置，Android 管理各用户的 VPN 策略与授权。Companion 创建 Main User TUN，跨资料会话管理租约和描述符交付。 |
| 激活辅助状态 | Companion 在设备保护存储中记录本次开机与当前安装周期的自动尝试。Daemon 显式停止时写入开机抑制，Companion 读取。 |
| 设置恢复日志 | Daemon 写入 Main User 系统设置，在后续设置请求中恢复设备值。 |
| Primary 的 Daemon 就绪状态 | App 的 Binder 注册表管理代次与死亡，Primary 会话管理同次接入的握手与可用性。 |
| Daemon 运行时 | 目标、会话、已接收的设备策略、策略收敛循环和日志流由 Daemon 持有。进程退出后，连接与策略需要重新建立。 |

固定 Main User 作用域包含系统设置、包和安装服务、显示、策略收敛循环、OEM 目录、安装白名单以及 helper 策略行。Primary 是产品记录的唯一写入方。系统输出和运行时状态各自由实际所有者提供。[状态实现](../implementation/state.md) · [Daemon](../implementation/daemon.md) · [桥接](../implementation/bridge.md)

<a id="primitive-composition"></a>

### 平台能力组合

| 产品能力 | 架构组合 | 平台能力 |
| --- | --- | --- |
| 应用包安装 | 域内使用当前资料的 PackageInstaller，域外由 Daemon 在 Main User 组合目录、安装白名单与 PackageInstaller 会话 | [安装](../primitives/03-install.md) |
| 应用目录 | OEM Provider 读写与目录刷新。同步仅应用经过审核的选择 | [MDM Provider](../primitives/02-mdmservice.md) · [OEM API](../primitives/04-api-server.md) |
| 设备策略 | Primary 提交意图，Daemon 按实际 Main User 安装状态收敛 | [系统状态](../primitives/05-state.md) |
| VPN 重写 | 产品配置由 Primary 发布，核心按请求组织规则与本地策略 | [规则](../primitives/08-rules.md) · [重写](../primitives/11-rewriter.md) |
| 资料与跨用户会话 | Bootstrap 请求 Android 创建资料并保存用户 ID，或使用指针指定的资料。Daemon 建立角色会话。VPN 使用 Android 转交的用户授权建立跨资料会话 | [平台 API](../primitives/07-hidden-api.md) · [跨用户桥接](../primitives/10-bridge.md) · [ACL](../primitives/12-acl.md) |
| 状态共享 | Android 转交单条 URI 的读授权。Primary 的 Provider 提供初始偏好和只读 Binder，Companion 在共享页前台通过 Binder 刷新 | [跨资料 Intent 与 URI 读授权](../primitives/10-bridge.md#105-跨资料-intent-与-uri-读授权) |

<a id="business-paths"></a>
<a id="first-install"></a>
<a id="bootstrap"></a>

## 首次安装与资料建立

设备使用者解锁 Main User 并授权 ADB。Bootstrap 通过 `Settings.Global.tekit_managed_profile_user` 定位工作资料。指针缺失时，Bootstrap 请求 Android 创建工作资料，在创建成功后立即写入用户 ID，再安装 Primary 和登记 Profile Owner。Android 负责资料创建和管理权限。

Bootstrap 等待 Primary 页面回执，主机据此核对部署。Daemon 辅助启动单独报告，Main User 的 Companion 与设备设置交由 Companion 设置。重跑使用已保存的同一个资料指针。[首次安装构想](../idea/first-install.md) · [Bootstrap 实现](../implementation/bootstrap-helper.md)

<a id="companion-setup-intent"></a>

### Companion 设置意图

Primary 持久化意图，并在策略推送和权限读取均成功的握手中协调设置。新建记录初始化为 `PENDING`，安装器配置保留该值。缺少意图字段的记录按 `DONE` 处理。

| 意图 | 产品行为 |
| --- | --- |
| `PENDING` | 设置待完成。每个 Primary 进程最多自动请求一次。只有空失败列表才能写入 `DONE`，失败、不确定回复或进程死亡继续保留 `PENDING`。 |
| `DONE` | 设置完成。外部卸载后的恢复由用户显式重试触发。 |
| `MANUAL_ONLY` | 仅手动设置 Companion。Primary 在用户确认移除后先写入该值，写入成功才请求移除。该意图独立于 Main User 的安装事实。 |

维护页上的显式重试适用于所有意图，先写 `PENDING`，再经一次满足条件的握手请求设置。只有 Companion 设置可创建缺失的 Main User 落点。Main User 已有安装时，Daemon 按安装事实收敛策略。用户可再次请求移除。[App 实现](../implementation/app.md) · [状态实现](../implementation/state.md)

<a id="companion-setup"></a>

### Companion 设置

Primary 发出一个操作请求，Daemon 独占 Main User 的设置窗口并负责内部顺序、验证和收尾。请求要求已收到 Primary 策略。运行中暂停常规策略收敛，防止策略、更新和移除交叉写入。Daemon 处理恢复日志，在临时窗口内维护 tekit 自身的目录注册与安装，应用策略并用设备读回作为成功依据。

```mermaid
flowchart LR
  Primary["Primary｜pending"] --> Setup["Daemon｜独占设置"]
  Setup --> Recovery["处理遗留日志，记录本次恢复基线"]
  Recovery --> Install["Main User 注册、安装与策略读回"]
  Install --> Cleanup["收尾并恢复策略收敛"]
  Cleanup --> Result["仅空失败列表写入 done"]
```

> **思路** Primary 只请求设置，Daemon 在一个受控窗口内执行安装、验证和恢复，Primary 根据结果结算意图。

读回范围是 Main User 的包与版本、自身目录行、无障碍服务、Assistant 入口和自动激活镜像。USB 调试与蓝牙的 helper 策略行、DocumentsUI 和持久应用由常规策略收敛处理。失败保存已完成的行写入和包安装。当前进程的设置重试由用户触发，Daemon 的收敛循环负责已安装后的策略。安装中断且 Companion 尚未创建时，可从 Primary 状态页手动激活或重跑 Bootstrap，在 Daemon 接入后重试设置。[Daemon 实现](../implementation/daemon.md) · [安装实现](../implementation/installation.md)

<a id="forced-offline-recovery"></a>

### 设置窗口的故障恢复

Daemon 在临时设备写入前记录 Private DNS 与 OEM 服务恢复所需的信息。下一次 Companion 设置先恢复遗留日志，恢复并清除成功才开始新窗口。恢复、写入或清除失败时，设置报告失败并回到收尾，常规策略收敛可继续应用已收到的策略。遗留日志由 Companion 设置入口处理。

Private DNS 和 OEM 服务的恢复结果计入设置结果。临时窗口的前提包括设备当前的 VPN 保护状态。两侧的 Always-on VPN、Lockdown 和授权由各自 App 通过 Android 管理。[Daemon 实现](../implementation/daemon.md) · [VPN 实现](../implementation/vpn-runtime.md)

<a id="activation"></a>

## 激活、策略与入口

Activation 的结果由 Daemon 回连确认。自动路径由 Companion 执行，依赖明确启用的自动激活镜像、可用的 Managed Profile 标记、Android 已连接的无障碍服务、解锁和 Daemon 缺席。还要求本次开机未被抑制、当前开机及安装周期未尝试。产品意图默认启用，镜像缺失或无法识别时，Companion 视为停用。标记必须指向有效资料。自动尝试的标记先于实际尝试写入。

开机和首次解锁、无障碍服务连接、用户解锁返回、Daemon 断开和 Companion 启动器入口均能触发条件检查。Primary 的开机路径只监视 VPN 核心。Daemon 可通过桥接提供者唤起任一落点，启动时两个 Android 用户之间无保证顺序。显式停止 Daemon 会尝试写入当次开机抑制，写入失败也会继续停止。热重启、更新和两种移除操作独立于开机抑制。

手动激活入口位于 Primary 状态页，以 Primary 所在的 Managed Profile 为目标。Bootstrap、更新和重启也能启动同一目标的 Daemon，自动尝试记录仅由 Companion 自动路径写入。[激活构想](../idea/activation.md) · [App 实现](../implementation/app.md) · [Daemon 实现](../implementation/daemon.md)

<a id="device-policy-and-main-ensure"></a>

### Main User 策略收敛

Primary 推送策略，Daemon 接收并保存策略后，以 Main User 的实际包安装状态为门槛运行收敛循环。收敛涉及无障碍、Assistant、自动激活镜像、USB 调试与蓝牙的 helper 策略行、DocumentsUI 和持久应用。单项失败写入日志，其余项继续。写入范围固定在 Main User。

Companion 设置的临时窗口是一次性操作。常规策略收敛可因策略变化运行，并负责持续应用收到的策略。Daemon 权限快照可提供 Main User 的 VPN 观测结果，各侧 App 独立配置本用户的 VPN。[Daemon 实现](../implementation/daemon.md) · [VPN 实现](../implementation/vpn-runtime.md)

<a id="permission-lifecycle"></a>

### 权限生命周期

- **部署授权**由 Bootstrap 使用经设备使用者授权的 ADB 连接，在目标 Managed Profile 初装和重装时一次性配置。运行时恢复由具备相应管理能力的 ensurer 处理。缺少对应修复路径时，重新运行 Bootstrap。授权范围见 [Bootstrap 实现](../implementation/bootstrap-helper.md#部署授权)。
- **运行时权限维护**覆盖 OEM 设备在使用中可能静默撤销的项目。权限区显示 Main User 的无障碍状态，Daemon 的无障碍 ensurer 负责恢复。例如，Android 强制停止 Companion 后，其无障碍服务可能从启用列表中移除。修复条件见 [App 实现](../implementation/app.md#运行时权限维护)。
- **管理权限**由 Android 以落点为单位授予和校验。产品入口无法确认管理权限时，只显示相应落点的只读重装状态页。
- **VPN 状态**由各侧 App 按本用户的 Android VPN 策略独立处理。工作资料发起的跨资料配对由用户在 Main User 确认。见 [VPN 与重写](#vpn)。

<a id="system-entry"></a>

### 系统入口和 UX

Main User 的 Assistant 入口指向 Companion。Companion 的启动器入口先检查自动激活，再走同一个跳转入口。该入口在有限时间内等待 Daemon 和 Companion 会话，请求 Daemon 打开固定 Managed Profile 中的 Primary dock。缺少 Daemon、会话或目标时跳转终止。Primary 启动器打开设置页。

产品入口在进入、返回前台、收到新请求、重新获得窗口焦点及收到所有者变化事件时复查本侧管理权限。检查失败会关闭产品页面并展示相应的只读状态页。Companion 的 Dock 跳转入口检查主侧权限，目标 Dock 独立检查 Primary 的资料权限。Daemon 在线状态与系统管理身份分别显示和校验。

固定 dock 跳转仅允许 Companion 会话，目标组件由 Daemon 持有，走非独占的导航路径。Primary 的通用活动启动是另一项独占设备操作，组件由调用方提供，目标用户同样由 Daemon 固定。[界面实现](../implementation/ui.md) · [桥接实现](../implementation/bridge.md)

<a id="vpn"></a>

## VPN 与重写

Primary 拥有唯一的 VPN 产品开关、配置、规则、重写器与核心。两个 App 进程分别通过本用户的 Android 管理身份读取、配置和撤销 tekit 的 Always-on VPN 与 Lockdown，并检查 Android VPN 授权。系统已选择其他 Always-on 包时，保留该选择并显示状态。Primary 在本地条件满足时运行 Managed Profile 的 TUN 与核心，流量应用该核心的重写和代理规则。

Main User 的 DPM 权限取决于该用户中的 Android 管理身份。Companion 设置建立 Main User 应用落点并配置主侧入口。Android 分别授予每侧的管理身份，跨资料 VPN 授权提供会话访问。

Primary 发起跨资料授权，用户在 Main User 确认连接。Companion 通过该会话获得已确认的开启意图与核心就绪状态，创建 Main User TUN 并交付描述符副本，由核心确认挂载。域外连接归属在 Main User 查询。会话失效时 Companion 停止转发，核心移除第二入站。关闭产品 VPN 时，Primary 保存并发布关闭意图，两侧各自尝试撤销 VPN 策略并停止服务。Main User 仅在会话确认关闭意图时撤销策略。会话断开或策略撤销失败时，剩余的 Lockdown 仍可能限制网络。[VPN 构想](../idea/vpn.md) · [VPN 实现](../implementation/vpn-runtime.md) · [重写实现](../implementation/rewriter-runtime.md)

<a id="oem-catalogue-and-application-list"></a>

## MDM 目录与应用安装

「我的应用」展示当前 Managed Profile 内的应用。Primary 根据 Android 回执和当前资料的包服务读数确认安装与卸载结果。「域外应用」显示 Primary 跟踪的 Main User 软件包及其登记、安装状态。「系统应用」显示跟踪范围以外的目录条目。OEM Provider 是域外目录事实来源，Main User 包服务是域外安装事实来源。

Primary 负责域外跟踪范围、安装认领与审核。应用列表同步先获取设备型号和登录授权对应的数据，Daemon 按实时目录状态计算候选变更，Primary 审核后，Daemon 重新计算并应用选中项目、请求目录刷新。登录或拉取失败时目录不变。批量应用允许部分成功，后续可重新审核。已跟踪的域外安装、MDM 范围和未结算安装认领组成保留集合，保护对应目录行。

域外登记、安装、删除目录和卸载是独立操作，分别更新相应的状态。域外安装及系统应用安装均要求有包名和版本匹配的目录行，返回 Main User 包服务读回的安装结果。系统应用从目录取得下载地址，卸载后保留目录行。域外卸载结算安装记录，目录删除结算登记范围。tekit 自身的包走安装更新和移除路径。[MDM 构想](../idea/mdm.md) · [MDM 实现](../implementation/mdm.md) · [安装实现](../implementation/installation.md)

<a id="own-row-install-whitelist-and-catalogue-refresh"></a>

### tekit 目录行、安装白名单与刷新

tekit 目录行描述 Main User 落点，版本、签名、大小等来自共享构建。显示身份由自身行规则生成。Companion 设置安装时、Main User 落点存在时的更新和应用列表应用可以写自身行。同步候选排除该行，删除由显式 Main User 移除操作负责。Provider 行与 Main User 包服务读回直接决定注册状态。

白名单属于安装操作所维护的安装属性，包括仅更新 Managed Profile 的情形。目录刷新由产生 MDM 可见变化的上层操作显式触发，框架安装和 Bootstrap 安装各自负责包操作。刷新无完成信号，后续 Provider 读回给出目录事实。[MDM 实现](../implementation/mdm.md) · [安装实现](../implementation/installation.md)

<a id="display"></a>

## Main User 显示密度

Primary 串行处理试调、确认和取消。一次试调绑定到同一次 Daemon 接入，界面持有本次试调的结果和倒计时。Primary 在请求应用密度前保存试调记录。确认成功后保留目标密度，取消成功后清除目标和试调记录。请求已发出但结果不确定时保留记录。

Daemon 在 Main User 作用域测量基准、应用密度并计时。取消、超时和关闭服务时，Daemon 回退未确认的试调。密度效果以目标用户前台显示为准，用户切到 Main User 后才能观察结果。[Daemon 实现](../implementation/daemon.md) · [界面实现](../implementation/ui.md)

<a id="installation-update"></a>

## 安装更新

Primary 验证候选更新并记录更新请求。目标必须与现有安装的包名、签名一致，且版本达到两个已安装落点中的最高版本。Daemon 更新现有落点，Main User 落点缺失时只更新 Managed Profile。更新保留 Companion 设置意图，从 Managed Profile 安装位置重启同一目标的 Daemon。

预检拒绝时不写入设备。部分成功时不会回退安装版本，后续更新可收敛。Main User 自身行的补偿依赖出错阶段及起始会话是否仍有效。Managed Profile 的安装读回决定操作完成，即使调用回复丢失，Primary 也可用当前版本结算更新记录。[更新构想](../idea/update.md) · [安装实现](../implementation/installation.md)

<a id="main-side-removal"></a>

## Main User 侧移除

Primary 先持久化 `MANUAL_ONLY`，再请求 Daemon 处理固定 Main User 作用域。操作要求 tekit 当前未被配置为 Main User 的 Always-on VPN。Daemon 在独占操作内停止策略收敛、恢复所管理的 Main User 系统值、移除 helper 策略行和自身注册、卸载 Companion 并回读包状态。Managed Profile、其他应用及其目录行和 Daemon 服务均保留。该操作可用于 Companion 已经缺位的情形。

操作失败时，Daemon 在同一独占操作内尝试恢复策略收敛，并根据包状态恢复捕获的自身注册。只有包管理器确认 Companion 缺位且清理成功，Primary 才报告完成。用户可核对系统状态后重试。[移除实现](../implementation/removal.md)

<a id="managed-profile-deletion"></a>

## Managed Profile 删除

Primary 请求 Daemon 删除固定目标。Daemon 独占执行目标预检、Android 删除调用和有界的用户状态确认。资料缺位后，Daemon 清理匹配的资料标记及 Main User 自动激活镜像，并进入停止状态。已缺位的目标走相同的清理和退出路径。预检或删除确认失败时，Daemon 保持服务。Android 可在回复送达前结束 Primary 和其资料。

本操作保留 Companion、自身目录行和白名单。失去目标后，Companion 无法维持转发。若两个落点均需移除，应先请求 Main User 侧移除。资料删除后，Main User 可从 Android 系统设置卸载 Companion。两条产品内移除路径均要求 Daemon 已连接。[移除构想](../idea/removal.md) · [移除实现](../implementation/removal.md)

<a id="failure-boundaries-and-limits"></a>

## 失败边界与平台验证

- **产品意图和设备事实分别结算。** 设置按失败列表结算，更新按目标版读回结算，Companion 移除按包状态确认，资料删除按 Android 用户状态确认。后续请求按实际状态运行。
- **短期恢复与稳态收敛分别执行。** 设置日志供下一次设置恢复。策略循环由已收到的策略和 Main User 的真实安装状态驱动。
- **跨用户能力依赖设备环境。** 安装、OEM Provider、系统设置、AppOps、工程模式和资料 API 都依赖 Android 或 OEM 服务。关键服务不可用时报告失败。
- **真机验证覆盖系统交互。** 托管注册与权限检查、域内安装回执、跨用户会话、两侧 VPN 策略与转发、Companion 与资料的删除确认、自动激活，以及前台用户的显示试调，均需在设备上验证。
