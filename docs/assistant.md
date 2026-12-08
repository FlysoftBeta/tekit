# dock、隐藏入口与激活可靠性

本文描述 tekit 的隐藏入口（assistant dock）、自身在 OEM 商店中的隐藏，以及工程模式激活链路。

## 目标

1. tekit 没有 launcher 图标，长按 Home 打开自己的 dock；dock 提供最近任务、应用启动和 tekit 控制台入口。
2. tekit 不在 OEM 应用商店出现；用户从 assistant 进入管理界面。
3. 工程模式激活可靠：bootstrap 由 tekadbd、运行期由 App 的 AccessibilityService 驱动，二者共用同一套 `EngineerModeAutomator`。

## assistant

- `AssistantActivity` 注册 `android.intent.action.ASSIST`、`exported=true`、`excludeFromRecents=true`。
- teksystemd 启动时经 system Context 把 `Settings.Secure.assistant` 设为 `app.tekit/app.tekit.AssistantActivity`（失败只记录）。
- `AssistantActivity` 使用透明窗口主题 `Theme.Tekit.Dock`、`taskAffinity=""`，盖在前台应用之上，不把 tekit 自己的任务带到前台；进出场动画由 Compose 自己完成。
- 布局以平板（目标设备）为主：宽度不小于 600dp 时 dock 是悬浮面板，四周留边并避开系统栏，四角圆角，收起时宽度随内容收缩，最宽 1280dp；更窄的屏幕上是贴边的底部面板。收起时放 1–3 行区块（每块 120dp 见方，间距 8dp），取当前宽度装得下的最少行数，三行仍装不下才横向滚动；面板最多占可用高度的 85%，高度不够三行时上限随之减少。
- **dock（收起）**：圆角面板，没有标题，背后是半透明遮罩（点遮罩或返回键关闭）。中间是磁贴板，上一个任务排在最前，和其他磁贴一起横向滚动；右侧固定一列：上面是"全部应用"磁贴（四个应用图标预览，只有一行时是单个图标），下面是"关闭全部"（关闭 dock 里显示的所有任务，最近应用磁贴与 dock 背后的当前应用保留）。dock 盖住的当前任务不显示。快照裁剪后铺满整块磁贴（对齐顶部），图标、标题、最后使用时间（及与标题不同的应用名）叠在底部的渐变上。磁贴没有关闭按钮，上滑或长按菜单关闭。
  - **上一个任务**：只有一行时是宽磁贴（横向两块）；两、三行时是唯一的竖向磁贴，高度与面板行数一致，宽 160、208dp。点它总是切回上一个应用。
  - **布局（`TileLayout`，纯函数）**：磁贴分小（四分之一块，只有图标）、中（一块）、宽（横向两块）。位置由时间决定：按最后使用时间从近到远，逐列从上到下放置。大小由 frecency 决定：取分数与这些卡片最高分的比，不低于 50% 为宽（至多 1 + 卡片数/5 张），不低于 15% 为中，其余为小；都没有分数，或同一应用有多张卡片（只能靠标题区分）时为中。小磁贴四个凑一块，凑不齐时分数最高的几个改为中。所有磁贴恰好铺满一个矩形、没有空位：总块数不能整除行数或末列放不下宽磁贴时，把最接近宽阈值的至多两张中/宽互换；仍不行则全部用中磁贴并加宽其中一两张。磁贴移动或改变大小时平滑过渡。
  - **任务磁贴**：一个系统最近任务。标题是任务的 `TaskDescription` 标签，没有时用应用名。点磁贴切到该任务，上滑关闭任务。
  - **最近应用磁贴**：从应用网格打开过、或已固定且有使用记录（13 天内用过）的应用，现在没有任务时显示；显示最后一张快照（没有时显示图标）。点磁贴重新启动该应用，上滑把它从列表移除。
  - 运行状态：有存活进程的任务是实心圆点；没有进程的任务和最近应用是空心圆点，快照与图标的不透明度降到 45%。
  - 长按磁贴弹出菜单：关闭任务（仅任务磁贴）、从列表移除（关闭任务并忘掉该应用）。
  - 取色（`TileColor`）：用 material-color-utilities 的 `QuantizerCelebi` + `Score` 从磁贴显示的缩略图取种子色，生成同色相的底色与文字色；缩略图的平均亮度决定用浅色还是深色底，渐变因此与画面衔接。只显示图标的小磁贴和没有缩略图的磁贴从应用图标取色并跟随系统主题；取不到有彩度的颜色时是中性灰。
- **状态与缓存（`DockController`）**：dock 的状态属于 App 进程而不是 dock 窗口。应用网格、图标、应用名、历史和快照及其取色都留在内存里，进程启动、解锁和 teksystemd 连上时预先加载；应用安装/更新/卸载和语言变化时丢弃图标、取色与应用名并重读。打开 dock 时并行读最近任务与前台切换，面板等任务列表到达（至多 250ms）再滑入，不显示上次的列表。历史以内存为准，写盘在后台按顺序进行。
- **全部应用（展开）**：点磁贴后面板展开到全屏，显示搜索框和自适应列数的应用网格（PackageManager 的 launcher activity，加上打开 `MainActivity` 的"tekit 控制台"），分"已固定"和"全部应用"两段：已固定按固定的先后排列，全部应用不含已固定的，按 frecency 从高到低、同分按名称。长按应用可固定/取消固定；已固定的应用右上角有手柄，拖动它重排固定顺序（搜索时不显示手柄）。控制台默认已固定。返回键先收起回 dock。从网格启动的应用（包括控制台）记为"从网格启动过"。
- 最近任务来自 teksystemd：`systemd.recentTasks` 返回用户 0 的系统最近任务原始列表（最多 32 个，跳过应用已不存在的任务），`systemd.taskStart` 等同于在系统最近任务里点卡片（`startActivityFromRecents`），`systemd.taskRemove` 等同于划掉卡片（`removeTask`），对已不存在的任务同样返回成功。Android 9 走 `IActivityManager`，Android 10 起走 `IActivityTaskManager`；uid 1000 持有所需的 `REAL_GET_TASKS`、`START_TASKS_FROM_RECENTS`、`REMOVE_TASKS`。teksystemd 未连接时 dock 显示提示，应用网格照常可用。
- 任务被系统在列表读取之后移除时，点卡片会按包名重新启动该应用。
- 快照：`ISystemdService.openTaskSnapshot` 打开系统 TaskSnapshotPersister 在任务离开屏幕时写下的 `/data/system_ce/0/snapshots/<taskId>_reduced.jpg`（属主 system，uid 1000 直接读），把只读文件描述符交给 App，没有快照时返回 `NOT_FOUND`；图片因此不经 JSON，也不在 teksystemd 里重新编码。App 最多四个并行、上一个任务优先，文件修改时间与缓存相同就不再读取；解码成 RGB_565，最长边超过 1200 时逐次减半。不用 `getTaskSnapshot`：它返回的 `GraphicBuffer` 在 `app_process` 里没有 GPU 上下文可回读。每个会成为最近应用卡的包（从网格启动过或已固定），最新任务的快照另存一份，供它变成最近应用卡后显示。
- 使用记录：`systemd.foregroundSwitches` 用 system Context 的 `UsageStatsManager.queryEvents` 读用户 0 的 activity resume 事件（uid 1000 不需要 `PACKAGE_USAGE_STATS`），跳过调用方给出的 activity（dock 自己），把连续同包的 resume 合并成一次切换，返回窗口内最新的至多 2000 次切换和窗口终点。
- 排序（`DockPresenter`，纯函数）：
  1. 去掉 dock 自己的任务（`AssistantActivity`）；控制台（`MainActivity`）的任务照常显示，标题是"tekit 控制台"。
  2. 按包名分组，对每个包调用 `presentPackage` 生成任务卡。默认每个任务一张卡；一张卡可以对应多个 taskId（点击切到第一个，关闭会移除全部）。以后的应用适配（隐藏某应用的琐碎 activity、把 WPS 的多个文档合成一张卡等）只替换对应包的 `presentPackage`，不改 daemon 接口。
  3. 最近活跃的任务若是当前前台包（最后一次切换的包）所在的任务（根包或顶层 activity 的包是它），它就是 dock 盖住的当前任务，不生成卡片。余下最近活跃的任务是"上一个任务"；dock 从桌面打开时没有当前任务，最近活跃的就是上一个任务。
  4. 其余任务卡与最近应用卡（最多 12 张，按 frecency 选取）按最后使用时间从近到远排。
- frecency（`Frecency`）：每次使用加 1，分数每 3 天减半。每次打开 dock 时，App 把上次读到的位置之后的切换并入历史；一次切换只有在它的包是某个最近任务的根包时才算使用，所以别的应用在自己任务里拉起的界面（文件选择器、分享目标、登录页）不算被拉起应用的使用。13 天没用（单次使用衰减到 0.05 以下）或已卸载的包被遗忘，固定只随卸载移除；首次读取窗口也是最近 13 天。从网格启动只标记"从网格启动过"，不额外加分，使用次数只来自 UsageStats。
- 历史存在 App 的 credential-encrypted 存储 `files/dock/history.json`（version 2，含使用记录与固定列表 `pinned`，版本化记录，见 [升级与迁移契约](upgrade.md#版本化记录)），保存的快照在 `files/dock/thumbs/<包名>.jpg`；只保留仍会成为最近应用卡（从网格启动过或已固定）的包的快照。解锁前 dock 只显示任务，不读写历史，不能固定应用。
- App 没有 launcher activity；`MainActivity` 只保留 APK `ACTION_VIEW` 安装入口。

## 自身隐藏

tekit 的 MDM 条目在 tekboot 阶段写入：

- 两个库（mdmstore / mdmservice）的 `APP_INFO` 都有 tekit 条目，`SHOW_HIDING = 1`。
- `NAME`、`ICON`、`SOURCE` 借用已有条目：从已有条目里随机选一个包名非空的包，两库用同一个选择；没有可选条目时回退为 `name=tekit`、空 ICON、`source=0`。
- mdmstore 的 `HIDE_APP_DB`：对已有行原地 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1`，没有行时插入；不删除已有行。

写入由 `tekmdmstored`/`tekmdmserviced` 以各自包的 UID 完成；之后的应用列表同步会重新断言 tekit 条目，且不会把它当作“下架应用”删除。mdmstore 的 `APP_INFO` 同时是 mdmservice 的整机白名单，self 行不能删，否则 tekit 会被 mdmservice 卸载。

## 激活链路（共用代码）

模块 `android/activation` 提供：

- `UiNode`/`RootSource`：对窗口节点与 Home 动作的抽象；
- `EngineerModeAutomator`：DEBUG&LOG → Adb Shell → 固定命令（回读校验、重试、逐字符修复）→ START（同一按钮显示 END 时先结束命令）→ Home 的状态机；
- JVM 单测用假节点树验证导航与回读重试。

两个使用方：

- **tekadbd**（uid 2000，bootstrap）：installer 用 `adb shell` 以 app_process 启动，通过反射获得系统 `UiAutomation` 并 `connect()`，把 `UiAutomation` 节点适配成 `UiNode`，输入 `sh <release>/teksystemd boot`（`<release>` 是它自己 APK 所在的 `current/` 或 `incoming/`）。它是 shell UID 工具，直接用推送上来的 APK 作为 classpath。
- **App**（已安装）：`EngineerModeActivation` 用 `AccessibilityService.rootInActiveWindow` 适配，输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`。激活期间经无障碍服务加一个铺满全屏的纯白 `TYPE_ACCESSIBILITY_OVERLAY` 盖住工程模式 UI 并拦截触摸，完成/失败/超时/取消时移除；用户连点 10 下可手动关闭。overlay 可触摸会挡掉自己注入的点击，所以 `tap()` 注入手势期间临时给窗口加 `FLAG_NOT_TOUCHABLE` 放行、最后一次注入点击之后（去抖，比一个 tick 长）再恢复拦截。

两者都由调用方负责打开 `com.sprd.engineermode/.EngineerModeActivity`、轮询 `tick()` 与超时/失败上报。tekadbd 另负责采纳 installer 的部署记录种子，把 `state/deploy.json` 的 status 从 `starting` 推进到 `launching`，失败时只在记录仍是本 `deployId` 且是 `launching` 时写 `failed`；写入都持 `tekdeploy` 锁比较 `deployId` 与阶段（见 [Bootstrap](bootstrap.md#阶段)）。

## App 侧自动激活策略

App 的自动激活由 `ActivationMonitor`（主进程单例，`TekitApplication.onCreate` 武装）驱动。事件触发——守护连接变化、无障碍设置 `ContentObserver`、`ACTION_USER_PRESENT`、App 任一 Activity（含助手）`onResume`、配置变化——后按六个门禁重算，全部满足才驱动一次 `EngineerModeActivation`：

1. 系统页“允许自动激活”开启（`AppConfig.autoActivation`；还没有配置时按默认值 `true`）；
2. 已解锁（`ACTION_USER_UNLOCKED` 之后）；
3. 本 App 进程从未连上过 teksystemd（`ActivationPhase.Seen`，连上后不再离开）；
4. 当前未连接；
5. 无障碍服务已开；
6. 锁屏已解除（屏幕亮且解锁）。

第 3 条使得 teksystemd 在 App 存活期间挂掉时不被自动重拉；这种情况由用户在状态页手动激活。App 无法主动 bind teksystemd（是 teksystemd 经 `AppBridge` 反向 attach），所以驱动工程模式前先用 `DaemonLock` 连接实例锁抽象 socket `teksystemd` 判断 daemon 是否在运行：连接成功说明有持锁实例，App 写入 `0x41`（attach 请求，持锁方校验对端 uid 等于 App 包 uid 后让 `AppBridge` 立即再 attach），并最多等 5 秒 attach，期间不驱动工程模式（等不到也不激活，记日志，由用户在状态页处理）；连接被拒绝说明没有 daemon 在运行，才驱动工程模式。自更新交接时旧实例释放锁到新实例持锁之间的短暂空窗会被当作“没有 daemon”，但只有从未连上过 daemon 的 App 进程才会走到这一步。阶段 `Fresh`（可启动）、`Activating`（一次尝试进行中，含工程模式驱动）、`Seen`（已连上过）是单一状态；尝试结束时只有仍是 `Activating` 才回到 `Fresh`。激活失败不紧轮询，仅在上述事件再次出现边沿时重试；状态页取消激活（回到 `IDLE`）同样结束这一次。`ACTION_USER_PRESENT` 由 SystemUI（独立应用 UID）发出，而 Android 13 以下 `ContextCompat` 用签名权限模拟 `RECEIVER_NOT_EXPORTED`，SystemUI 不持有，所以该接收器以 `RECEIVER_EXPORTED` 注册（受保护广播，应用无法伪造）。状态页的手动激活不受这些门禁限制。

## 权限与边界

- App 与 tekadbd 的无障碍/UI 操作不写任何权限设置；权限修复只在 teksystemd。
- `HIDE_APP_DB` 只写 tekit 自有包（self 与 tekit 安装的 App），删除自有行时取消其隐藏；不提供任意包隐藏。
- 应用下载/安装由 App 通过公开 Binder 与广播完成；自更新由 App 发起、teksystemd 执行。
- 运行期不需要 adb；adb 只在 bootstrap 阶段由 installer 使用。

## 验收

- App：无 launcher 图标；长按 Home 打开抽屉；抽屉启动应用；可进入 tekit 控制台。
- app store：两个库的 `APP_INFO` 都有 `app.tekit`，`NAME`/`ICON`/`SOURCE` 取自已存在的另一个条目；`HIDE_APP_DB` 有 `app.tekit/LEVEL=1/HIDING_FLAG=1`；刷新白名单后 tekit 仍安装着。
- bootstrap：tekadbd 驱动工程模式启动 `teksystemd boot`，`state/deploy.json` 推进到 complete。
- 运行期：App 重启/force-stop 后无障碍被移除时，teksystemd 的守卫恢复它并由系统重新拉起 App。
