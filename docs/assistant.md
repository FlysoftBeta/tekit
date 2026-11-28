# assistant 抽屉、隐藏入口与激活可靠性

本文描述 tekit 的隐藏入口（assistant 抽屉）、自身在 OEM 商店中的隐藏，以及工程模式激活链路。

## 目标

1. tekit 没有 launcher 图标，长按 Home 打开自己的 assistant 抽屉；抽屉提供应用启动和 tekit 控制台入口。
2. tekit 不在 OEM 应用商店出现；用户从 assistant 进入管理界面。
3. 工程模式激活可靠：bootstrap 由 tekadbd、运行期由 App 的 AccessibilityService 驱动，二者共用同一套 `EngineerModeAutomator`；不再使用外部 uiautomator。
4. 以上能力不依赖 adb 常驻；adb 只在 bootstrap 阶段由 installer 使用。

## assistant

- `AssistantActivity` 注册 `android.intent.action.ASSIST`、`exported=true`、`excludeFromRecents=true`。
- teksystemd 启动时经 system Context 把 `Settings.Secure.assistant` 设为 `app.tekit/app.tekit.AssistantActivity`（失败只记录）。
- 抽屉：搜索、4 列应用图标（PackageManager 启动）、第一项“tekit 控制台”打开 `MainActivity`。
- App 没有 launcher activity；`MainActivity` 只保留 APK `ACTION_VIEW` 导入入口。

## 自身隐藏

tekit 的 MDM 条目在 tekboot 阶段写入：

- 两个库的 `APP_INFO.SHOW_HIDING = 1`（tekit 条目）。
- mdmstore 的 `HIDE_APP_DB`：对已有行原地 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1`，没有行时插入；不删除已有行。

写入由 `tekmdmstored` 以 `com.iflytek.mdmstore` UID 完成；之后的应用列表同步会重新断言 tekit 条目，且不会把它当作“下架应用”删除。

## 激活链路（共用代码）

模块 `android/activation` 提供：

- `UiNode`/`RootSource`：对窗口节点与 Home 动作的抽象；
- `EngineerModeAutomator`：DEBUG&LOG → Adb Shell → 固定命令（回读校验、重试、逐字符修复）→ START → Home 的状态机；
- JVM 单测用假节点树验证导航与回读重试。

两个使用方：

- **tekadbd**（uid 2000，bootstrap）：installer 用 `adb shell` 以 app_process 启动，通过反射获得系统 `UiAutomation` 并 `connect()`，把 `UiAutomation` 节点适配成 `UiNode`，输入 `sh /data/local/tmp/tekit/current/teksystemd boot`。它是纯 shell UID 工具，不需要安装 APK。
- **App**（已安装）：`EngineerModeActivation` 用 `AccessibilityService.rootInActiveWindow` 适配，输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`。

两者都由调用方负责打开 `com.sprd.engineermode/.EngineerModeActivity`、轮询 `tick()` 与超时/失败上报。tekadbd 另负责把 `state/deploy.json` 的 status 从 `starting` 推进到 `launching` 并在失败时写 `failed`。

系统不能自由安装 APK，因此 bootstrap 不使用任何临时 APK；工程模式 UI 注入也不经过 uiautomator。

## 权限与边界

- App 与 tekadbd 的无障碍/UI 操作不写任何权限设置；权限修复只在 teksystemd。
- `HIDE_APP_DB` 只写 `app.tekit`，不提供任意包隐藏。
- 应用下载/安装由 App 通过公开 Binder 与广播完成；自更新由 teksystemd 触发。
- 无 adb 运行期依赖；bootstrap 除外。

## 验收

- App：无 launcher 图标；长按 Home 打开抽屉；抽屉启动应用；可进入 tekit 控制台。
- app store：`HIDE_APP_DB` 有 `app.tekit/LEVEL=1/HIDING_FLAG=1`，商店不显示 tekit。
- bootstrap：tekadbd 驱动工程模式启动 `teksystemd boot`，`state/deploy.json` 推进到 complete。
- 运行期：App 重启/force-stop 后无障碍被移除时，teksystemd 的守卫恢复它并由系统重新拉起 App。
