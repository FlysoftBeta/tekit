# tekit 架构

本页按业务维度说明角色、状态所有者、跨用户边界和失败后的状态。产品意图见[构想](../idea/first-install.md)，平台能力见 [Primitive](../primitives/README.md)，接口和代码路径见[实现](../implementation/daemon.md)。术语见[术语表](../glossary.md)。

<a id="installation-and-roles"></a>

## 安装身份与运行角色

`app.tekit` 以同一包名和签名标识整套安装。Android 分别记录 Main User 与 Managed Profile 的安装状态，应用代码和构建版本由设备共享。两个落点都使用该包，进程在启动时按所在用户和公开资料列表判断角色。

| Android 用户 | tekit 角色 | 职责 |
| --- | --- | --- |
| Managed Profile | Primary（`PRIMARY`） | 提供产品 UX，保存 Product State，运行 VPN 核心，发出设置、更新和移除请求 |
| Main User | Companion（`COMPANION`） | 提供 Main User 会话、VPN 转发、自动激活和系统入口 |
| 仅能看到自身的其他非主用户 | `UNSUPPORTED` | 产品入口停用 |

Daemon 是由启动入口拉起的 uid 1000 进程，拥有一个 Managed Profile 目标和固定的 Main User 作用域。会话分别向两个 App 进程建立，并按角色授权。Primary 与 Companion 通过 Daemon 中转跨用户请求。目标与作用域由实例和操作决定。Android Profile Owner 属于独立的系统角色，tekit 建立、采用和删除资料的流程均独立于它。

```mermaid
flowchart LR
  subgraph Managed["Managed Profile"]
    Primary["Primary｜产品 UX、产品状态、VPN 核心"]
  end
  subgraph Main["Main User"]
    Companion["Companion｜激活、转发、系统入口"]
    Outputs["Main User 设置与系统服务"]
  end
  Primary ---|"Primary 会话"| Daemon["Daemon｜固定资料目标"]
  Companion ---|"Companion 会话"| Daemon
  Daemon -->|"固定 Main User 作用域"| Outputs
```

> **思路** 同一应用在两个 Android 用户中承担不同角色，Daemon 用两个独立会话把 Primary 的意图和 Main User 的行为连接起来。

<a id="ownership"></a>

### 状态所有者

| 状态 | 权威来源与写入边界 |
| --- | --- |
| Product State | Primary 的持久化记录。包括配置、Companion 设置意图、VPN 意图、托管应用与安装认领、MDM 范围、应用列表屏蔽项、显示试调记录、更新记录和日志过滤。 |
| Main User 的设备策略输出 | Primary 保存意图并推送策略，由 Daemon 在固定作用域写入系统设置。Companion 读取自动激活镜像、跟随系统 VPN 选择。 |
| Android 用户与安装状态 | Android 用户服务与包服务给出当前事实。资料辅助程序建立或采用资料并写标记，Daemon 执行资料删除并清理标记。 |
| MDM 目录 | OEM mdmservice Provider 拥有目录行。Primary 决定管理范围和批准的变更，Daemon 执行读写。 |
| 显示 | Daemon 拥有 Main User 的密度基线、运行中的试调计时和回退。Primary 保存试调记录。 |
| VPN | Primary 拥有核心和规则配置。Companion 创建 Main User TUN 和令牌，Daemon 保存 TUN 租约并向核心交付副本。 |
| 激活辅助状态 | Companion 在设备保护存储中记录本次开机与当前安装周期的自动尝试。Daemon 显式停止时写入开机抑制，Companion 读取。 |
| 设置恢复日志 | Daemon 写入 Main User 系统设置，在后续设置请求中恢复设备值。 |
| Daemon 运行时 | 目标、会话、已接收策略、策略收敛循环、TUN 租约和日志流由 Daemon 持有。进程退出后，连接与策略需要重新建立。 |

固定 Main User 作用域包含系统设置、包和安装服务、显示、策略收敛循环、OEM 目录、安装白名单以及 helper 策略行。Primary 是产品记录的唯一读写方。系统输出和运行时状态各自由实际所有者提供。[状态实现](../implementation/state.md) · [Daemon](../implementation/daemon.md) · [桥接](../implementation/bridge.md)

<a id="primitive-composition"></a>

### 平台能力组合

| 产品能力 | 架构组合 | 平台能力 |
| --- | --- | --- |
| 应用包安装 | 安装白名单与 PackageInstaller 会话。目录行和刷新由上层组合维护 | [安装](../primitives/03-install.md) |
| 应用目录 | OEM Provider 读写与目录刷新。同步仅应用经过审核的选择 | [MDM Provider](../primitives/02-mdmservice.md) · [OEM API](../primitives/04-api-server.md) |
| 设备策略 | Primary 提交意图，Daemon 按实际 Main User 安装状态收敛 | [系统状态](../primitives/05-state.md) |
| VPN 重写 | 产品配置由 Primary 发布，核心按请求组织规则与本地策略 | [规则](../primitives/08-rules.md) · [重写](../primitives/11-rewriter.md) |
| 资料与跨用户会话 | Bootstrap 设置资料，Daemon 建立角色会话并授权操作 | [平台 API](../primitives/07-hidden-api.md) · [跨用户桥接](../primitives/10-bridge.md) · [ACL](../primitives/12-acl.md) |

<a id="business-paths"></a>
<a id="first-install"></a>
<a id="bootstrap"></a>

## 首次安装与资料建立

Bootstrap 是宿主侧发起的一次性安装。资料辅助程序负责创建或采用 Managed Profile、保存资料标记并确认资料可用。Bootstrap 在其中安装单个基础 APK，启动 Primary 和固定目标的 Daemon。宿主确认范围是资料、标记、Managed Profile 中的安装以及 Daemon 进程。Primary 仅在新建记录时应用可选的安装器配置。Main User 的 Companion 与设备设置交由后续 Companion 设置完成。

失败后已完成的资料、标记或安装供 Bootstrap 重跑复用，冲突保留现场供诊断。资料建立与采用属于 Bootstrap。Daemon 的另一条框架安装路径支持基础 APK 加 splits。[首次安装构想](../idea/first-install.md) · [Bootstrap 实现](../implementation/bootstrap-helper.md)

<a id="companion-setup-intent"></a>

### Companion 设置意图

Primary 持久化意图，并在策略推送和权限读取均成功的握手中协调设置。新建记录初始化为 `pending`，安装器配置保留该值。缺少意图字段的记录按 `done` 处理。

| 意图 | 产品行为 |
| --- | --- |
| `pending` | 设置待完成。每个 Primary 进程最多自动请求一次。只有空失败列表才能写入 `done`，失败、不确定回复或进程死亡继续保留 `pending`。 |
| `done` | 设置完成。外部卸载后的恢复由用户显式重试触发。 |
| `removed` | 已要求移除 Main User 侧组件。Primary 先写入该值，写入成功才请求移除。失败和不确定结果也保留该意图。 |

维护页上的显式重试适用于所有意图，先写 `pending`，再经一次满足条件的握手请求设置。只有 Companion 设置可创建缺失的 Main User 落点。Main User 已有安装时，Daemon 按安装事实收敛策略，即使意图为 `removed`。用户可再次请求移除。[App 实现](../implementation/app.md) · [状态实现](../implementation/state.md)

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

读回范围是 Main User 的包与版本、无障碍服务、Assistant 入口和自动激活镜像，以及 VPN 启用时对应的系统门控。USB 调试与蓝牙的 helper 策略行、DocumentsUI 和持久应用由常规策略收敛处理。失败保存已完成的行写入和包安装。当前进程的设置重试由用户触发，Daemon 的收敛循环负责已安装后的策略。安装中断且 Companion 尚未创建时，恢复入口为 Bootstrap 重跑、连上 Daemon 后的显式设置，或 Primary 状态页的手动激活。[Daemon 实现](../implementation/daemon.md) · [安装实现](../implementation/installation.md)

<a id="forced-offline-recovery"></a>

### 设置窗口的故障恢复

Daemon 在首次临时设备写入前记录 Private DNS 与 Main User VPN 相关系统值的恢复基线。下一次 Companion 设置必须先恢复遗留日志，全部恢复并清除成功才开始新窗口。恢复、写入或清除失败时，设置报告失败并回到收尾，常规策略收敛可继续应用已收到的策略。遗留日志在下次设置中继续生效，Daemon 启动本身不触发恢复。

本次读回只有验证 VPN 门控成功才保留已应用的 VPN 值，其余情形按基线恢复。临时 Private DNS 和 OEM 服务的恢复结果也计入设置结果。临时窗口只约束其管理的系统资源，设备上的其他 VPN 可能继续运行，网络连通性取决于设备状态。[Daemon 实现](../implementation/daemon.md) · [VPN 实现](../implementation/vpn-runtime.md)

<a id="activation"></a>

## 激活、策略与入口

Activation 的结果由 Daemon 回连确认。自动路径由 Companion 执行，依赖 Main User 自动激活镜像明确启用、可用的 Managed Profile 标记、已连接的无障碍服务、解锁、无运行或已连接的 Daemon，并且本次开机未被抑制、当前开机及安装周期未尝试。产品意图默认启用，镜像缺失或无法识别时，Companion 视为停用。标记必须指向有效资料。自动尝试的标记先于实际尝试写入。

开机和首次解锁、无障碍服务连接、用户解锁返回、Daemon 断开和 Companion 启动器入口均能触发条件检查。Primary 的开机路径只监视 VPN 核心。Daemon 可通过桥接提供者唤起任一落点，启动时两个 Android 用户之间无保证顺序。显式停止 Daemon 会尝试写入当次开机抑制，写入失败也会继续停止。热重启、更新和两种移除操作独立于开机抑制。

手动激活入口位于 Primary 状态页，以 Primary 所在的 Managed Profile 为目标。Bootstrap、更新和重启也能启动同一目标的 Daemon，自动尝试记录仅由 Companion 自动路径写入。[激活构想](../idea/activation.md) · [App 实现](../implementation/app.md) · [Daemon 实现](../implementation/daemon.md)

<a id="device-policy-and-main-ensure"></a>

### Main User 策略收敛

Primary 推送策略，Daemon 接收并保存策略后，以 Main User 的实际包安装状态为门槛运行收敛循环。收敛涉及无障碍、Assistant、自动激活镜像、USB 调试与蓝牙的 helper 策略行、DocumentsUI、持久应用和启用期间的 VPN 门控。单项失败写入日志，其余项继续。写入范围固定在 Main User。

Companion 设置的临时窗口是一次性操作。VPN 关闭时的一次性恢复也由关停路径负责。常规策略收敛可因策略变化运行，并负责持续应用收到的策略。[Daemon 实现](../implementation/daemon.md) · [VPN 实现](../implementation/vpn-runtime.md)

<a id="system-entry"></a>

### 系统入口和 UX

Main User 的 Assistant 入口指向 Companion。Companion 的启动器入口先检查自动激活，再走同一个跳转入口。该入口在有限时间内等待 Daemon 和 Companion 会话，请求 Daemon 打开固定 Managed Profile 中的 Primary dock。缺少 Daemon、会话或目标时跳转终止，产品界面由 Primary 提供。Primary 启动器打开设置页。

固定 dock 跳转仅允许 Companion 会话，目标组件由 Daemon 持有，走非独占的导航路径。Primary 的通用活动启动是另一项独占设备操作，组件由调用方提供，目标用户同样由 Daemon 固定。[界面实现](../implementation/ui.md) · [桥接实现](../implementation/bridge.md)

<a id="vpn"></a>

## VPN 与重写

Primary 拥有唯一的 VPN 产品开关、配置、规则、重写器与核心。Daemon 在 Main User 应用对应的 VPN 门控，Companion 跟随系统的常开 VPN 选择和授权，创建 Main User TUN 后提供给 Daemon。Daemon 保留租约，把描述符副本交给 Primary 的核心。核心同时持有自己所在资料的 TUN。Main User 的第二入站和连接归属查询依赖 Companion 会话。重写规则与本地策略由核心执行。

Daemon 失联时，Companion 停止现有转发 TUN 并暂停建立新 TUN。在 Daemon 恢复且系统仍选择 tekit 时才可重建。核心持有的副本在通道报告租约消失时移除。清除 Main User 的常开选择同样会停止转发。关闭产品 VPN 时，Primary 发送禁用策略并请求恢复 Main User 设置，恢复成功才停止核心，恢复失败则重新推送启用策略并保持开关开启。[VPN 构想](../idea/vpn.md) · [VPN 实现](../implementation/vpn-runtime.md) · [重写实现](../implementation/rewriter-runtime.md)

<a id="oem-catalogue-and-application-list"></a>

## MDM 目录与应用安装

OEM Provider 是目录事实来源，包服务是安装事实来源。Primary 负责托管范围、安装认领与审核，Daemon 负责目录变更及安装操作。应用列表同步先获取设备型号和登录授权对应的数据，Daemon 按请求时的目录状态计算候选变更，Primary 审核后，Daemon 重新计算并应用选中的项目、请求目录刷新。登录或拉取失败时目录不变。批量应用允许部分成功，后续可重新审核。托管应用、MDM 范围和未结算安装认领组成保留集合，保护对应目录行。

托管应用和系统应用商店的 `mdm.install` 均以 Main User 为安装目标，要求有对应包与版本的目录行，返回包服务读回的安装结果。托管应用路径分别写入目录行与包安装。托管卸载完成后显式删除目录行。系统应用商店从现有行取得下载地址，卸载保留目录行。未结算认领通过显式托管应用操作处理。tekit 自身的包走安装更新和移除路径。[MDM 构想](../idea/mdm.md) · [MDM 实现](../implementation/mdm.md) · [安装实现](../implementation/installation.md)

<a id="own-row-install-whitelist-and-catalogue-refresh"></a>

### tekit 目录行、安装白名单与刷新

tekit 目录行描述 Main User 落点，版本、签名、大小等来自共享构建。显示身份由自身行规则生成。Companion 设置安装时、Main User 落点存在时的更新和应用列表应用可以写自身行。同步候选排除该行，删除由显式 Main User 移除操作负责。Provider 行与 Main User 包服务读回直接决定注册状态。

白名单属于安装操作所维护的安装属性，包括仅更新 Managed Profile 的情形。目录刷新由产生 MDM 可见变化的上层操作显式触发，框架安装和 Bootstrap 安装各自负责包操作。刷新无完成信号，后续 Provider 读回给出目录事实。[MDM 实现](../implementation/mdm.md) · [安装实现](../implementation/installation.md)

<a id="display"></a>

## Main User 显示密度

Daemon 在 Main User 作用域测量基线并管理试调计时。Primary 在执行试调前持久化记录，并在成功取消后清除。失败、超时或取消触发回退，移除 Main User 侧组件时也会取消打开的试调。密度效果以目标用户前台显示为准，用户切到 Main User 后才能观察结果。[Daemon 实现](../implementation/daemon.md) · [界面实现](../implementation/ui.md)

<a id="installation-update"></a>

## 安装更新

Primary 验证候选更新并记录更新请求。目标必须与现有安装的包名、签名一致，且版本达到两个已安装落点中的最高版本。Daemon 更新现有落点，Main User 落点缺失时只更新 Managed Profile。更新保留 Companion 设置意图，从 Managed Profile 安装位置重启同一目标的 Daemon。

预检拒绝时不写入设备。部分成功时不会回退安装版本，后续更新可收敛。Main User 自身行的补偿依赖出错阶段及起始会话是否仍有效。Managed Profile 的安装读回决定操作完成，即使调用回复丢失，Primary 也可用当前版本结算更新记录。[更新构想](../idea/update.md) · [安装实现](../implementation/installation.md)

<a id="main-side-removal"></a>

## Main User 侧移除

Primary 先持久化 `removed`，再请求 Daemon 处理固定 Main User 作用域。Daemon 停止策略收敛、恢复管理过的 Main User 系统值、移除 helper 策略行和自身注册，在回复后卸载 Companion。Managed Profile、托管应用及其目录行和 Daemon 服务均保留。该操作可用于 Companion 已经缺失的情形。

回复前失败会保留 Companion，Daemon 恢复策略收敛，并在 Main User 会话仍有效时补偿自身注册。回复后卸载仍可能失败，失败写入日志。有效的 Main User 会话允许补偿注册。Primary 一直保留 `removed`，用户可显式重试。[移除实现](../implementation/removal.md)

<a id="managed-profile-deletion"></a>

## Managed Profile 删除

Primary 请求 Daemon 删除固定目标。Daemon 先回复，再执行系统删除并在有限窗口中确认目标消失。资料确实缺失后，Daemon 清理指向该目标的标记与 Main User 自动激活镜像，并退出。Primary 与 Product State 随资料移除。已经缺失的目标走相同的清理和退出路径。预检或删除确认失败时，Daemon 保持服务。确认删除后的清理失败写入日志，Daemon 仍退出。

本操作保留 Companion、自身目录行和白名单。失去目标后，Companion 无法维持转发。若两个落点均需移除，应先请求 Main User 侧移除。资料删除后，Main User 可从 Android 系统设置卸载 Companion。两条产品内移除路径均要求 Daemon 已连接。[移除构想](../idea/removal.md) · [移除实现](../implementation/removal.md)

<a id="failure-boundaries-and-limits"></a>

## 失败边界与平台验证

- **产品意图和设备事实分别结算。** 设置按失败列表结算，更新按目标版读回结算，资料删除按系统用户列表确认。设置和更新的部分副作用可保留，后续请求按实际状态运行。
- **短期恢复与稳态收敛分别执行。** 设置日志供下一次设置恢复。策略循环由已收到的策略和 Main User 的真实安装状态驱动。
- **跨用户能力依赖设备环境。** 安装、OEM Provider、系统设置、AppOps、工程模式和资料 API 都依赖 Android 或 OEM 服务。关键服务不可用时报告失败。
- **真机验证覆盖系统交互。** 跨用户会话、VPN 转发与重写、回复后的移除和删除确认、自动激活、外部配置了 Profile Owner 的资料删除，以及前台用户的显示试调，均需在设备上验证。
