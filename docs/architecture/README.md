# tekit architecture

tekit runs the same `app.tekit` APK in two Android users. Primary owns the product record and works in the selected Managed Profile. Companion handles Main User entry points, automatic activation and VPN forwarding. Daemon performs device operations in fixed user scopes. [Product intent](../idea/first-install.md) · [Platform primitives](../primitives/README.md) · [Implementation](../implementation/README.md) · [Glossary](../glossary.md)

<a id="installation-and-roles"></a>

## Installation and runtime roles

Android tracks installation separately for the Main User and the Managed Profile. The two installations share the package name, signing identity, APK code and build version. The UX calls these scopes “域外” (Main User) and “域内” (Managed Profile).

| Entry point | Location | Responsibility |
| --- | --- | --- |
| Host installer | Node.js in `boot/` | Starts device-side Bootstrap over an authorized ADB connection, verifies deployment and reports Daemon assistance separately. [Host installer](../../boot/README.md) |
| `BootstrapMain` | `:bootstrap`, Android ADB shell | Deploys Primary into the Managed Profile selected by the work profile pointer. If the pointer is missing, it asks Android to create a profile and records its ID. A matching Primary page receipt confirms readiness. [Bootstrap implementation](../implementation/bootstrap-helper.md) |
| `DaemonMain` | `:daemon`, Android system UID 1000 | Serves one fixed Managed Profile target and manages device outputs and package operations in the fixed Main User scope. It establishes a separate session for each app instance. [Daemon implementation](../implementation/daemon.md) |
| `PrimaryRuntime` | `app.tekit.primary` in `:app`, selected Managed Profile | Starts Primary's product services, VPN core and Dock. Primary owns Product State and manages the apps in its profile. It submits device policy and requests device operations through its Daemon session. |
| `CompanionRuntime` | `app.tekit.companion` in `:app`, Main User | Assembles Companion with automatic activation and Daemon observation. With Main User management authority it provides system entry points and runs the VPN forwarder. |
| UX | Activities and the `app.tekit.ui` and `app.tekit.dock` packages in `:app` | Primary provides settings, status, app management and Dock. Companion provides Main User navigation, its VPN page and a read-only view of shared Primary preferences. [UX implementation](../implementation/ui.md) |

The `:app` APK packages `:bootstrap` and `:daemon` for their device-side entry points. The shared Gradle modules `:protocol` and `:bridge` define the Daemon messages and Binder interfaces. `:activation` supplies activation automation used by Bootstrap and the App. `:hidden-api` supplies compile-time Android framework stubs for Bootstrap and Daemon. `:vpn` supplies the VPN service and TUN session code used by the App, with `:mihomo` for the native core and `:rewriter` for network rewriting through the `:okhttp` fork. [Build module dependencies](../implementation/build.md)

### Runtime assembly and access

`TekitApplication` assembles the runtime in the app's main process. The assembled runtime supplies its role. Android user 0 gets Companion (`COMPANION`). Primary (`PRIMARY`) requires the current user to match the work profile pointer and share Main User's profile group, and tekit to be Profile Owner of that Managed Profile with its designated admin component active and local VPN policy readable. With no assembled runtime the app reports `UNSUPPORTED`. An unsupported installation in another user opens the read-only work profile reinstall page from the launcher. [App implementation](../implementation/app.md#进程与角色)

Companion starts its activation controller in Main User. It sets up VPN forwarding only when local management checks pass. The Main User launcher, VPN and Dock require tekit to be Device Owner or Profile Owner, with its designated admin component active and local VPN policy readable. The launcher checks this before requesting automatic Activation or opening Dock. The status sharing process checks local owner authority and the active admin component independently. On Primary it also checks the profile group and work profile pointer.

Product windows recheck access on entry, when returning to the foreground, when receiving a new request, on window focus and when Android reports an owner change. A visible Primary window also observes the work profile pointer. A pointer mismatch or loss of authority closes that window and opens the read-only work profile status page. A failed Main User authority check sends the affected entry to the read-only Main User management status page.

Primary enables device operations after version checks, policy submission and permission reads succeed on the same Binder attachment. Companion uses its own session to request the fixed Primary Dock and observes Daemon presence for activation.

### Cross-profile channels

The two app instances communicate directly for VPN forwarding, connection owner lookup and status sharing. Primary's “连接 Companion” action establishes status sharing first or reuses its existing grant, then connects the VPN session. “开始共享” establishes status sharing on its own. Android forwards a separate URI read grant for each handoff, and Companion validates and accepts it on arrival. Both channels verify the same app in the expected Android user and use the work profile pointer to select the source. Each grant can be revoked independently. [Cross-profile handoff](../implementation/bridge.md#cross-profile-handoff)

```mermaid
flowchart LR
  subgraph Managed["Managed Profile"]
    Primary["Primary · Product UX, state and VPN core"]
  end
  subgraph Main["Main User"]
    Companion["Companion · Activation, forwarding and system entry points"]
    Outputs["Main User settings and system services"]
  end
  Primary <-->|"VPN session · TUN and owner lookups"| Companion
  Primary -->|"Status sharing · Saved preferences"| Companion
  Primary ---|"Primary session"| Daemon["Daemon · Fixed profile target"]
  Companion ---|"Companion session"| Daemon
  Daemon -->|"Fixed Main User scope"| Outputs
```

> The two app instances use Daemon for device operations and the cross-profile bridge for VPN forwarding and saved preference reads.

<a id="daemon-dependencies"></a>

## Daemon dependencies

| Capability | Requires a ready Daemon connection | Owner and prerequisites |
| --- | --- | --- |
| Primary settings, status and local Dock | No | Primary checks Android management authority. A failed check opens the read-only reinstall page. |
| List, launch and uninstall apps in the Managed Profile | No | Primary uses the profile's package service and Android's uninstall UI. It checks that the requested package is absent after Android reports success. |
| Install an app in the Managed Profile | No | Primary submits a local `PackageInstaller` session. Android decides whether user confirmation is required. After a successful receipt, Primary verifies the installed package name and version in the profile. |
| Read installed package status, install or uninstall an app in Main User | Yes | Daemon uses Main User package services. Installation requires an OEM catalogue row matching the package name and version. The installed version comes from package service readback. |
| Read, register or delete OEM MDM catalogue rows, apply reviewed changes and refresh the catalogue | Yes | Daemon uses the Main User OEM Provider and refresh interface. Registration writes catalogue metadata. Primary owns the scope and approves changes. |
| Configure and run the Managed Profile VPN | No | Primary owns the switch and core configuration. The core can run independently once the profile is unlocked and its management authority, tekit Always-on VPN, Lockdown and Android VPN permission are in place. |
| Configure and run the Main User VPN, forward traffic and resolve connection owners | No | Companion uses local management authority. Forwarding requires Main User's tekit Always-on VPN, Lockdown and Android VPN permission, plus a live VPN channel with the switch on and the Primary core ready. |
| Open the local administrator login window | Yes | The VPN must be running. Daemon opens the system login UI. |
| Install and set up Companion | Yes | Primary requests setup. Daemon installs and configures Companion in Main User and verifies device state. |
| Connect Companion | No | Primary starts the handoffs. Companion must be installed in Main User and pass the management checks for each channel. Android manages each URI read grant. |
| Apply Main User device policy or run display density trials | Yes | Primary supplies the intent. Daemon applies and reads back device state in Main User. Ongoing policy application follows actual Companion installation state. |
| Open Primary Dock from the Main User launcher or Assistant | Yes | Companion checks local management authority and uses its own session to open the fixed Primary Dock. The target checks its own authority. |
| Update tekit | Yes | Daemon updates the existing installations. If Companion is absent, the update targets Primary alone. |
| Remove Companion | Yes | Daemon handles cleanup and verifies Companion's absence in Main User. The requesting UI receives the removal result directly. |
| Delete the Managed Profile | Yes | Daemon asks Android to delete its fixed profile target and verifies absence. The requesting UI receives the deletion result if Primary survives long enough to receive it. |
| Deploy Primary and activate Daemon manually or automatically | No | Bootstrap verifies deployment through the Primary page receipt and reports Daemon assistance separately. Activation starts Daemon and uses its connection back to the App to confirm success. |
| Turn automatic Activation off | No | Primary saves the preference. Companion can read the off value directly even if Daemon has yet to update the Main User mirror. |
| Turn automatic Activation on | Yes | Primary saves the preference when its Daemon session is ready. Daemon applies the Main User mirror separately. |
| Check whether automatic Activation is permitted | No | Companion requires an enabled Main User mirror and a fresh authorized read of the selected Primary's saved preference set to on. |
| View Primary's saved automatic activation and VPN preferences from Companion | No | Companion reads through the Status sharing grant. The source must match the work profile pointer and be available and unlocked. |

<a id="ownership"></a>

### State ownership

Primary's runtime assembles services and publishes a snapshot for the UX. Each service owns its commands. For example, registering a package in the MDM catalogue changes its scope, installing the package creates a claim, and refreshing the catalogue can settle that claim against Android's installed version. The apps service coordinates those operations through one ready Daemon attachment per request. All product record writes go through `PrimaryState`. [Primary commands](../implementation/app.md#primary-commands)

| State | Authority and write boundary |
| --- | --- |
| Product State | Primary is the only writer. It saves configuration, Companion setup and VPN intent, managed apps and outstanding install claims, catalogue scope, app-list exclusions, display trials, update records and log filters. |
| Status sharing | Primary records the outgoing grant and serves saved preferences. Companion records the authorized URI and keeps a read-only Binder for each reader. The status page and automatic Activation check fetch current values from Primary. Android controls URI access and either side can revoke sharing. |
| Main User device policy outputs | Primary supplies policy from its saved intent. Daemon writes outputs in the fixed Main User scope. Companion reads the automatic activation mirror and follows Android's VPN selection in its own user. |
| Android users, owner authority and package installation | Android's user, device policy and package services own these facts. Bootstrap reads and writes the tekit work profile pointer. Daemon carries out profile deletion and clears the matching pointer. |
| MDM catalogue | The OEM `mdmservice` Provider owns the rows. Primary decides the scope and approves changes. Daemon performs reads and writes. |
| Display | Daemon owns the Main User density baseline, trial timer and rollback. Primary saves the product's trial record. |
| VPN | Primary owns the switch, core and rule configuration. Android owns VPN policy and permission in each user. Companion creates the Main User TUN, and the cross-profile VPN session manages leases and file descriptor delivery. |
| Activation bookkeeping | Companion records automatic attempts in device-protected storage for the current boot and app installation period. When explicitly stopped, Daemon attempts to write suppression for the current boot. Companion reads that marker. |
| Companion setup recovery journal | Daemon owns the journal in Main User system settings and uses it to recover interrupted setup writes on the next setup request. |
| Primary's Daemon readiness | The app's Binder registry tracks attachments and deaths. Primary's session owns handshake progress and readiness for the current attachment. |
| Daemon runtime state | Daemon owns its fixed target, role sessions, received policy, policy reconciliation loop and log streams. A new process establishes its own sessions and receives policy again. |

The fixed Main User scope includes system settings, package and installer services, display, policy reconciliation, the OEM catalogue, the installation allowlist and helper policy rows. [State implementation](../implementation/state.md) · [Daemon implementation](../implementation/daemon.md) · [Bridge implementation](../implementation/bridge.md)

<a id="primitive-composition"></a>

### 平台能力组合

| 产品能力 | 架构组合 | 平台能力 |
| --- | --- | --- |
| 应用包安装 | 域内使用当前资料的 PackageInstaller，域外由 Daemon 在 Main User 组合目录、安装白名单与 PackageInstaller 会话 | [安装](../primitives/03-install.md) |
| 应用目录 | OEM Provider 读写与目录刷新。同步仅应用经过审核的选择 | [MDM Provider](../primitives/02-mdmservice.md) · [OEM API](../primitives/04-api-server.md) |
| 设备策略 | Primary 提交意图，Daemon 按实际 Main User 安装状态收敛 | [系统状态](../primitives/05-state.md) |
| VPN 重写 | 产品配置由 Primary 发布，核心按请求组织规则与本地策略 | [规则](../primitives/08-rules.md) · [重写](../primitives/11-rewriter.md) |
| Profile selection and Daemon sessions | Bootstrap uses the profile selected by the pointer or asks Android to create one and saves its user ID. Daemon establishes a session for each role. | [Platform APIs](../primitives/07-hidden-api.md) · [Cross-user bridge](../primitives/10-bridge.md) · [ACL](../primitives/12-acl.md) |
| Cross-profile bridge | Android forwards a single-URI read grant for each channel. The VPN Provider establishes a Binder session for TUN handoff and connection owner lookups. The status sharing Provider serves a direct preference read for automatic Activation and a read-only Binder for foreground refreshes. | [Cross-profile Intent and URI read grant](../primitives/10-bridge.md#105-跨资料-intent-与-uri-读授权) |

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

Daemon confirms Activation by connecting back. Companion checks for an enabled Main User mirror, a valid selected Managed Profile, a connected accessibility service, an unlocked screen and confirmed Daemon absence. The current boot must be unsuppressed, and Companion must have made no attempt in the current boot and installation period. Before recording an attempt, Companion also requires a fresh authorized read of Primary's saved automatic Activation preference set to on. An off or unreadable value or an unavailable status sharing grant blocks the attempt even when the mirror is enabled.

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
- **VPN state** follows the Android policy in each app's own user. Primary owns the switch and starts the separate grant for the VPN channel. [VPN and rewriting](#vpn)

<a id="system-entry"></a>

### 系统入口和 UX

Main User 的 Assistant 入口指向 Companion。Companion 的启动器入口先检查自动激活，再走同一个跳转入口。该入口在有限时间内等待 Daemon 和 Companion 会话，请求 Daemon 打开固定 Managed Profile 中的 Primary dock。缺少 Daemon、会话或目标时跳转终止。Primary 启动器打开设置页。

产品入口在进入、返回前台、收到新请求、重新获得窗口焦点及收到所有者变化事件时复查本侧管理权限。检查失败会关闭产品页面并展示相应的只读状态页。Companion 的 Dock 跳转入口检查主侧权限，目标 Dock 独立检查 Primary 的资料权限。Daemon 在线状态与系统管理身份分别显示和校验。

固定 dock 跳转仅允许 Companion 会话，目标组件由 Daemon 持有，走非独占的导航路径。Primary 的通用活动启动是另一项独占设备操作，组件由调用方提供，目标用户同样由 Daemon 固定。[界面实现](../implementation/ui.md) · [桥接实现](../implementation/bridge.md)

<a id="vpn"></a>

## VPN 与重写

Primary 拥有唯一的 VPN 产品开关、配置、规则、重写器与核心。两个 App 进程分别通过本用户的 Android 管理身份读取、配置和撤销 tekit 的 Always-on VPN 与 Lockdown，并检查 Android VPN 授权。系统已选择其他 Always-on 包时，保留该选择并显示状态。Primary 在本地条件满足时运行 Managed Profile 的 TUN 与核心，流量应用该核心的重写和代理规则。

Main User 的 DPM 权限取决于该用户中的 Android 管理身份。Companion 设置建立 Main User 应用落点并配置主侧入口。Android 分别授予每侧的管理身份，跨资料 VPN 授权提供会话访问。

The user starts the VPN channel from Primary's Network page. Companion uses the live session to read the VPN switch and core readiness. When the switch is on and the core is ready, Companion creates the Main User TUN and hands over a file descriptor copy. The core acknowledges the mount. Companion handles Main User connection owner lookups. When the session ends, Companion stops forwarding and the core removes its second inbound. When the user turns off VPN, Primary saves and publishes the off value. Each side stops its service and attempts to withdraw its local VPN policy. Companion withdraws policy only after it receives an off value through the authenticated session. Lockdown can limit Main User networking when the session is down or policy withdrawal fails. [VPN idea](../idea/vpn.md) · [VPN implementation](../implementation/vpn-runtime.md) · [Rewriter implementation](../implementation/rewriter-runtime.md)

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
