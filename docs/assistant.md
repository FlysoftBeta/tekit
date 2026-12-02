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
- 布局以平板（目标设备）为主：宽度不小于 600dp 时 dock 是悬浮面板，四周留边并避开系统栏，四角圆角，最宽 1280dp；更窄的屏幕上是贴边的底部面板。收起时按高度放 1–3 行区块（每块 120dp 见方，间距 8dp），面板最多占可用高度的 65%。
- **dock（收起）**：圆角面板，没有标题，背后是半透明遮罩（点遮罩或返回键关闭）。左侧是横向滚动的任务磁贴板，右侧固定一列：上面是"全部应用"磁贴（四个应用图标预览），下面是"关闭全部"（关闭所有任务，最近应用磁贴保留）。快照裁剪后铺满整块磁贴（对齐顶部），图标、标题、最后使用时间（及与标题不同的应用名）叠在底部的渐变上，右上角是没有底板的 ×。磁贴有两种：
  - **布局（`TileLayout`，纯函数）**：磁贴分小（四分之一块，只有图标，× 用上滑或长按代替）、中（一块）、宽（横向两块）。最近的三个任务固定是左下角的中磁贴，从左到右由近到远，"当前"在最左；其余卡片按 frecency 从左上角起绕开它们填充，大的先放，小磁贴四个凑一块。大小取分数与这些卡片最高分的比：不低于 60% 为宽（至多两个），不低于 25% 为中，其余为小；都没有分数，或同一应用有多张卡片（只能靠标题区分）时为中。磁贴移动或改变大小时平滑过渡。
  - **任务磁贴**：一个系统最近任务。标题是任务的 `TaskDescription` 标签，没有时用应用名；有存活进程时时间前有圆点。点磁贴切到该任务，点 × 或上滑关闭任务。dock 盖住的那个任务标"当前"，不显示快照（它的画面就在遮罩后面），中央显示图标。
  - **最近应用磁贴**：从应用网格打开过、现在没有任务的应用。显示去色压暗的最后一张快照（没有时显示图标）和"未运行 · N 天前"。点磁贴重新启动该应用，点 × 或上滑把它从列表移除。
  - 长按磁贴弹出菜单：关闭任务（仅任务磁贴）、从列表移除（关闭任务并忘掉该应用）、应用信息。
  - 取色（`TileColor`）：用 material-color-utilities 的 `QuantizerCelebi` + `Score` 从快照取种子色，生成同色相的底色与文字色；快照平均亮度决定用浅色还是深色底，渐变因此与画面衔接。没有快照（含"当前"）时从图标取色并跟随系统主题；取不到有彩度的颜色时是中性灰。
- **全部应用（展开）**：点磁贴后面板展开到全屏，显示搜索框和自适应列数的应用网格（PackageManager 的 launcher activity，加上打开 `MainActivity` 的"tekit 控制台"），分"已固定"和"全部应用"两段：已固定按固定的先后排列，全部应用不含已固定的，按 frecency 从高到低、同分按名称。长按应用可固定/取消固定、打开应用信息；控制台默认已固定。返回键先收起回 dock。从网格启动的应用（包括控制台）记为"从网格启动过"。
- 最近任务来自 teksystemd：`systemd.recentTasks` 返回用户 0 的系统最近任务原始列表（最多 32 个，跳过应用已不存在的任务），`systemd.taskStart` 等同于在系统最近任务里点卡片（`startActivityFromRecents`），`systemd.taskRemove` 等同于划掉卡片（`removeTask`），对已不存在的任务同样返回成功。Android 9 走 `IActivityManager`，Android 10 起走 `IActivityTaskManager`；uid 1000 持有所需的 `REAL_GET_TASKS`、`START_TASKS_FROM_RECENTS`、`REMOVE_TASKS`。teksystemd 未连接时 dock 显示提示，应用网格照常可用。
- 任务被系统在列表读取之后移除时，点卡片会按包名重新启动该应用。
- 快照：`systemd.taskThumbnail` 读系统 TaskSnapshotPersister 在任务离开屏幕时写下的 `/data/system_ce/0/snapshots/<taskId>_reduced.jpg`（属主 system，uid 1000 直接读），缩到最长边 960、JPEG 质量 85，以 base64 放进 JSON 回复；没有快照时返回 `NOT_FOUND`。不用 `getTaskSnapshot`：它返回的 `GraphicBuffer` 在 `app_process` 里没有 GPU 上下文可回读。App 按卡片顺序逐个请求，避免多个回复同时占用 binder 缓冲区；每个从网格启动过的包，最新任务的快照另存一份，供它变成最近应用卡后显示。
- 使用记录：`systemd.foregroundSwitches` 用 system Context 的 `UsageStatsManager.queryEvents` 读用户 0 的 activity resume 事件（uid 1000 不需要 `PACKAGE_USAGE_STATS`），跳过调用方给出的 activity（dock 自己），把连续同包的 resume 合并成一次切换，返回窗口内最新的至多 2000 次切换和窗口终点。
- 排序（`DockPresenter`，纯函数）：
  1. 去掉 dock 自己的任务（`AssistantActivity`）；控制台（`MainActivity`）的任务照常显示，标题是"tekit 控制台"。
  2. 按包名分组，对每个包调用 `presentPackage` 生成任务卡。默认每个任务一张卡；一张卡可以对应多个 taskId（点击切到第一个，关闭会移除全部）。以后的应用适配（隐藏某应用的琐碎 activity、把 WPS 的多个文档合成一张卡等）只替换对应包的 `presentPackage`，不改 daemon 接口。
  3. 最近活跃的任务若是当前前台包（最后一次切换的包）所在的任务（根包或顶层 activity 的包是它），它排第一并标"当前"；接着是除它之外最近活跃的任务，共三个，保证切回上一个应用总在同一位置。dock 从桌面打开时没有"当前"，取最近活跃的三个。
  4. 其余任务卡与最近应用卡（最多 12 张）按包的 frecency 从高到低排，同包相邻，同分按最近活跃时间。
- frecency（`Frecency`）：每次使用加 1，分数每 3 天减半。每次打开 dock 时，App 把上次读到的位置之后的切换并入历史；一次切换只有在它的包是某个最近任务的根包时才算使用，所以别的应用在自己任务里拉起的界面（文件选择器、分享目标、登录页）不算被拉起应用的使用。13 天没用（单次使用衰减到 0.05 以下）或已卸载的包被遗忘，固定只随卸载移除；首次读取窗口也是最近 13 天。从网格启动只标记"从网格启动过"，不额外加分，使用次数只来自 UsageStats。
- 历史存在 App 的 credential-encrypted 存储 `files/dock/history.json`（version 2，含使用记录与固定列表 `pinned`，版本化记录，见 [升级与迁移契约](upgrade.md#版本化记录)），保存的快照在 `files/dock/thumbs/<包名>.jpg`；只保留仍"从网格启动过"的包的快照。解锁前 dock 只显示任务，不读写历史，不能固定应用。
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

- **tekadbd**（uid 2000，bootstrap）：installer 用 `adb shell` 以 app_process 启动，通过反射获得系统 `UiAutomation` 并 `connect()`，把 `UiAutomation` 节点适配成 `UiNode`，输入 `sh /data/local/tmp/tekit/current/teksystemd boot`。它是 shell UID 工具，直接用推送上来的 APK 作为 classpath。
- **App**（已安装）：`EngineerModeActivation` 用 `AccessibilityService.rootInActiveWindow` 适配，输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`。激活期间经无障碍服务加一个铺满全屏的纯白 `TYPE_ACCESSIBILITY_OVERLAY` 盖住工程模式 UI 并拦截触摸，完成/失败/超时/取消时移除；用户连点 10 下可手动关闭。overlay 可触摸会挡掉自己注入的点击，所以 `tap()` 注入手势期间临时给窗口加 `FLAG_NOT_TOUCHABLE` 放行、最后一次注入点击之后（去抖，比一个 tick 长）再恢复拦截。

两者都由调用方负责打开 `com.sprd.engineermode/.EngineerModeActivity`、轮询 `tick()` 与超时/失败上报。tekadbd 另负责把 `state/deploy.json` 的 status 从 `starting` 推进到 `launching` 并在失败时写 `failed`。

## App 侧自动激活策略

App 的自动激活由 `ActivationMonitor`（主进程单例，`TekitApplication.onCreate` 武装）驱动。事件触发——守护连接变化、无障碍设置 `ContentObserver`、`ACTION_USER_PRESENT`、App 任一 Activity（含助手）`onResume`——后按五个门禁重算，全部满足才驱动一次 `EngineerModeActivation`：

1. 已解锁（`ACTION_USER_UNLOCKED` 之后）；
2. 本 App 进程从未连上过 teksystemd（`everConnected` 闩锁）；
3. 当前未连接；
4. 无障碍服务已开；
5. 锁屏已解除（屏幕亮且解锁）。

第 2 条使得 teksystemd 在 App 存活期间挂掉时不被自动重拉；这种情况由用户在环境页手动激活。App 无法主动 bind teksystemd（是 teksystemd 经 `AppBridge` 每秒反向 attach），所以驱动工程模式前先留约 3 秒宽限等待这次 attach，避免在 daemon 其实活着时重拉；即便重拉，第二个 `teksystemd daemon` 也会抢不到实例锁而退出，保留第一个。激活失败不紧轮询，仅在上述事件再次出现边沿时重试；环境页取消激活（回到 `IDLE`）同样结束这一次。`ACTION_USER_PRESENT` 由 SystemUI（独立应用 UID）发出，而 Android 13 以下 `ContextCompat` 用签名权限模拟 `RECEIVER_NOT_EXPORTED`，SystemUI 不持有，所以该接收器以 `RECEIVER_EXPORTED` 注册（受保护广播，应用无法伪造）。环境页的手动激活不受这些门禁限制。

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
