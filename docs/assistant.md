# assistant 抽屉、隐藏入口与安装可靠性

本文描述 tekit 的隐藏入口（assistant 抽屉）、自身在 OEM 商店中的隐藏，以及 installer 的工程模式自动化。

## 目标

1. tekit 没有 launcher 图标，长按 Home 打开自己的 assistant 抽屉；抽屉提供应用启动和 tekit 控制台入口。
2. tekit 不在 OEM 应用商店出现；用户从 assistant 进入管理界面。
3. installer 的工程模式文本注入可靠，不依赖长字符串。
4. 以上能力不依赖 adb 常驻；adb 只在 bootstrap 阶段由 installer 使用。

## assistant

- `AssistantActivity` 注册 `android.intent.action.ASSIST`、`exported=true`、`excludeFromRecents=true`。
- teksystemd 启动时经 tekrootd 执行 `settings put secure assistant app.tekit/app.tekit.AssistantActivity`，把 tekit 设为系统 assistant（失败只记录）。
- 抽屉行为：
  - 搜索框过滤；
  - 4 列应用图标，点击用 PackageManager 启动；
  - 第一项“tekit 控制台”打开 `MainActivity`；
  - 返回手势/按钮关闭抽屉。
- App 没有 launcher activity；`MainActivity` 只保留 APK `ACTION_VIEW` 导入入口。

## 自身隐藏

tekit 的 MDM 条目在 bootstrap 阶段写入，隐藏分两层：

- 两个库的 `APP_INFO.APP_INFO.SHOW_HIDING = 1`（tekit 条目）。
- mdmstore 的 `HIDE_APP_DB`：对已有行原地 `UPDATE ... SET LEVEL=1,HIDING_FLAG=1`，没有行时插入；不删除已有行。

写入由 `tekmdmstored` 以 `com.iflytek.mdmstore` UID 完成；之后的应用列表同步会重新断言 tekit 条目，且不会把它当作“下架应用”删除。

## installer 工程模式自动化

- 使用设备内 legacy UI Automator 1（`uiautomator runtest`），installer 把 helper jar 推到 `/data/local/tmp/tekit/ui.jar`。
- `BootstrapUi` 负责：找到 `DEBUG&LOG`、进入 `Adb Shell`、在输入框写入固定短命令 `sh /data/local/tmp/tekit/bootstrap.sh`、回读校验、点击 START、按 Home。
- 输入框只接收固定短命令；脚本内容由 installer 直接推送，不再通过输入框传输。
- `setText` 后 `getText` 精确比较；不一致时重试并逐字符修复；最终不匹配则失败并带回实际文本。
- `Configurator.waitForIdleTimeout=0`，避免工程模式动画触发 idle 等待。
- bootstrap 完成后 installer 删除 `ui.jar`、`ui.xml`、`bootstrap.sh`。

## App 激活

App 内 `EngineerModeActivation` 用无障碍服务驱动同一套工程模式 UI，输入框内容改为 `sh /data/local/tmp/tekit/current/teksystemd`；点击 START 后按 Home，等待 teksystemd 通过 bridge 推送 Binder。`BootReceiver` 在 `BOOT_COMPLETED` 后触发同一流程。

## 权限与边界

- assistant 设置与 root 权限操作使用 tekrootd 的固定 ROOT_OP，不引入通用 root shell。
- `HIDE_APP_DB` 只写 `app.tekit`，不提供任意包隐藏。
- 应用下载/安装由 App 通过公开 Binder 与广播完成，不执行 `am`；自更新由 teksystemd 触发。
- 无 adb 运行期依赖；bootstrap 除外。

## 验收

- App：无 launcher 图标；长按 Home 打开抽屉；抽屉启动应用；可进入 tekit 控制台。
- app store：`HIDE_APP_DB` 有 `app.tekit/LEVEL=1/HIDING_FLAG=1`，商店不显示 tekit。
- installer：工程模式自动输入并启动 `teksystemd --bootstrap`，`state.json` 推进到 complete。
