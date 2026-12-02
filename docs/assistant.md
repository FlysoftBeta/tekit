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
- 布局以平板（目标设备）为主：宽度不小于 600dp 时 dock 是悬浮面板，四周留边并避开系统栏，四角圆角，最宽 1280dp；更窄的屏幕上是贴边的底部面板。任务卡片宽度按卡片行高取竖向比例（120–220dp），平板一行能显示四张以上。
- **dock（收起）**：占下半屏的圆角面板，背后是半透明遮罩（点遮罩或返回键关闭）。左侧是横向滚动的最近任务卡片：图标、标题（任务的 `TaskDescription` 标签，没有时用应用名）、应用名、运行状态点和"N 分钟前"，卡片底色取自任务的 primary color。点卡片切到该任务，点 × 或上滑关闭任务；标题栏有"全部清除"。右侧固定一块"全部应用"磁贴，显示四个应用图标预览。
- **全部应用（展开）**：点磁贴后面板展开到全屏，显示搜索框和自适应列数的应用网格（PackageManager 的 launcher activity），第一项"tekit 控制台"打开 `MainActivity`；返回键先收起回 dock。
- 最近任务来自 teksystemd：`systemd.recentTasks` 返回用户 0 的系统最近任务原始列表（最多 32 个，跳过应用已不存在的任务），`systemd.taskStart` 等同于在系统最近任务里点卡片（`startActivityFromRecents`），`systemd.taskRemove` 等同于划掉卡片（`removeTask`），对已不存在的任务同样返回成功。Android 9 走 `IActivityManager`，Android 10 起走 `IActivityTaskManager`；uid 1000 持有所需的 `REAL_GET_TASKS`、`START_TASKS_FROM_RECENTS`、`REMOVE_TASKS`。teksystemd 未连接时 dock 显示提示，应用网格照常可用。
- 任务被系统在列表读取之后移除时，点卡片会按包名重新启动该应用。
- 展示层：`DockPresenter` 先去掉 tekit 自己的任务，再按包名分组，对每个包调用 `presentPackage` 生成卡片，最后按最近使用时间排序。默认每个任务一张卡；一张 `DockCard` 可以对应多个 taskId（点击切到第一个，关闭会移除全部）。以后的应用适配（隐藏某应用的琐碎 activity、把 WPS 的多个文档合成一张卡等）只替换对应包的 `presentPackage`，不改 daemon 接口。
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
