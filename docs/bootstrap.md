# 引导安装与激活

boot installer 负责把 tekit 首次部署到设备：推送部署文件、启动 shell 侧的 `tekadbd`、由它驱动工程模式把 `teksystemd boot` 交给 uid 1000，之后 tekboot 完成网络校验、MDM 写库、白名单广播、应用安装与 App 交接。catalog 不参与安装。

## 发布输入

一个 tekit host 发布包包含：

```text
boot/catalog/index.cjs
boot/network/index.cjs
boot/installer/index.cjs
data/installer/update.tar.zst
data/config.examples/{catalog,network,installer}.json
```

`data/installer/update.tar.zst` 就是设备自更新包 `tekit-update.tar.zst`，格式为顶层
`tekit/current/{tekit.apk,tekrootd,teksystemd,version.json}`。installer 不再从 APK 里取
native 二进制，APK 本身也不内嵌 `tekrootd`；host 包内嵌的更新包与独立发布的
`tekit-update.tar.zst` 是同一个文件。更新包由 `node build.js update` 生成，`node build.js package`
负责把它放进 host 包。

## 配置

installer 只读 `data/config/installer.json`：

```json
{
  "appConfig": {
    "catalogs": [],
    "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
    "mitm": { "certs": [{ "hostPattern": "*.changyan.com", "pem": "-----BEGIN CERTIFICATE-----..." }] },
    "mocks": { "teaManage": true, "userStrategy": true, "devStrategy": true, "wobSite": true, "appSite": true }
  }
}
```

- `catalogs` 可以为空。
- `mitm.certs` 至少一条匹配 `api.changyan.com`：tekboot 用它做 bootnetwork 的证书固定校验。
- 严格 JSON，未知字段拒绝。

## installer 流程

1. 等待唯一在线 adb 设备，绑定 serial；读取设备信息与 ABI。
2. 解压 `<data>/installer/update.tar.zst` 并严格校验：
   - 顶层只有 `tekit/current/`，恰好四个普通文件；
   - `version.json`（ReleaseManifest）字段完整合法；
   - `md5(tekit.apk)` 等于 `version.json.apkMd5`；
   - `teksystemd` 是预期的 boot|daemon 启动脚本；
   - `tekrootd` 是 ELF64 静态可执行文件，其架构与设备 `ro.product.cpu.abi` 一致。
3. 创建 `/data/local/tmp/tekit/{current,staging,previous,state}`（state 0777）。若已有旧 `state/deploy.json`，先备份到 `state/backup/installer-<ts>/`。
4. 推送：
   - `current/tekit.apk`（0644）
   - `current/tekrootd`（0755）
   - `current/teksystemd`（0755）
   - `current/version.json`（0644）
   - `state/token`（32 位 hex，0644；已有合法 token 时复用）
   - `state/deploy.json`：
     ```json
     { "version": 1,
       "deploy": { "appConfig": { ... } },
       "status": { "phase": "starting", "detail": "installer deployed", "updatedAt": 0 } }
     ```
5. 启动 tekadbd（不安装 APK，用推送上来的 APK 作为 classpath）：
   ```text
   nohup app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk \
       /system/bin --nice-name=tekadbd app.tekit.daemon.adbd.TekAdbdMain \
       </dev/null >/dev/null 2>&1 &
   ```
6. 每 1s 轮询 `state/deploy.json`：`launching / network_checked / mdm_written / installing / app_installed` 继续；`complete` 成功退出；`failed` 带 detail 报错；总超时 1800s。
7. 不重启设备、不轮询白名单、不启动 adb daemon、不 `am start` App、不使用 uiautomator。

## tekadbd（uid 2000，bootstrap 专用）

1. `UserManager.isUserUnlocked` 为 false 时等待解锁。
2. 读 `state/deploy.json`：阶段不是 `starting/launching` 就直接退出；否则把 status 改为 `launching`（read-modify-write，保留 `deploy` 段）。
3. `am start -W com.sprd.engineermode/.EngineerModeActivity`。
   - 通过反射获得 `android.app.UiAutomation`（系统 API）并 `connect()`：Android 9 使用
     `UiAutomation(Looper, IUiAutomationConnection)` + 本地 `UiAutomationConnection`（uid 2000 持有
     `RETRIEVE_WINDOW_CONTENT`）。然后与 App 激活共用的 `EngineerModeAutomator` 按工程模式实际结构完成：
     - 先确认 `DEBUG&LOG` tab 处于 `selected`，未选中就点它（Activity 可能恢复上次 tab）；
     - 点击 `Adb shell` 行（该行在无障碍树里不可点击，按 bounds 中心注入 `SOURCE_TOUCHSCREEN` 的 tap）；
     - 看到 `com.sprd.engineermode:id/adb_shell_cmd1` 后才在首个命令框写入固定命令并回读；
     - 点击首个 `START` 按钮 `com.sprd.engineermode:id/start_btn1`，再按 Home。
   - 步骤推进以“下一页结构可见”为准（tab selected / `Adb shell` 行 / `adb_shell_cmd1` / `start_btn1`），
     不把 click/tap 的返回值当作成功。
5. 轮询 `state/deploy.json` 直到 phase 不再是 `launching`（tekboot 已接管）或超时；失败/超时写 `failed` 并退出。
   - 目标匹配精确（归一化）→包含→行内子文本合并；工程模式菜单不做滚动，目标应在当前可见窗口内。
   - 工程模式的行在无障碍树里通常不可点击（`Adb shell` 是 TextView 套在非 clickable 的容器里），所以没有可点击祖先时按节点 bounds 中心注入一次点击：tekadbd 用 `UiAutomation.injectInputEvent`，App 激活用 `AccessibilityService.dispatchGesture`。
   - 卡住时 tekadbd 用它现有的 UiAutomation 连接把活动窗口树写到 `state/tekadbd-ui.xml`，并把可见文案放进 `status.detail`（同时打 logcat tag `tekadbd`）。因此不要在 tekadbd 运行期间用外部 `uiautomator dump`（同一时刻只能有一个自动化客户端，会得到 `null root node`）。
6. 不使用 uiautomator，也不安装任何临时 APK（系统本来就不允许自由装 APK）。

## tekboot（uid 1000）

`teksystemd boot` 与普通 daemon 共用 core，只有启动决策不同。阶段（`state/deploy.json` 的 `status.phase`）：

1. `starting`：等待解锁（若尚未解锁）。
2. `launching`：tekadbd 已完成注入（由 tekadbd 写）。
3. `network_checked`：确保 `tekrootd` 在线（必要时 `setprop persist.sys.cmdservice.enable enable` + `cmd_skt` 拉起），然后做 bootnetwork 校验：
   `GET https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status`，TLS 用 `deploy.appConfig.mitm.certs` 中匹配 `api.changyan.com` 的证书做固定校验，要求 `network=tekit`。失败即 `failed`（DNS/TLS 劫持没生效或对端是源站）。
4. `mdm_written`：self MDM 记录由 `current/version.json` + 固定常量 + `deploy.appConfig.download` 推导；`tekmdmstored`/`tekmdmserviced` 以增量 `sync`（ensureRow=self）写两个库，store 再原地隐藏 `app.tekit`（`HIDE_APP_DB` LEVEL=1/HIDING_FLAG=1）。
5. `installing`：广播 `MdmRefeshServiceData`（`isOnlyWhiteList=true`、`syncApplist=1`、`serviceSyncWhiteUrl=true`），然后绑定 `MdmSdkService` 调用 `silentInstall(current/tekit.apk)`，每 1s 轮询安装，超时 180s。
6. `app_installed`：用 system Context 启动 App；等 App 采纳配置后调 `systemd.deployComplete`。
7. `complete`：把 deploy 段清空；进程继续以运行态 daemon 存在（同一进程复用 core），App 通过 bridge 连接。

失败时写 `failed` 并保留现场；installer 重跑幂等（MDM 按包名增量写，广播与 silentInstall 可重复）。

## App 激活（已安装后）

App 的 `EngineerModeActivation` 使用与 tekadbd 相同的 `android/activation` 逻辑，只是节点来源是 App 自己的 AccessibilityService：

- 检查无障碍已启用（未启用则权限页引导）。
- 打开工程模式 Activity。
- 点击 `DEBUG&LOG` → `Adb Shell`。
- 输入 `sh /data/local/tmp/tekit/current/teksystemd daemon`，START，Home。
- 等待 teksystemd 通过 bridge 推送 Binder。

`StartupCoordinator` 在 App 进程启动与 `BOOT_COMPLETED` 后执行；**directBootAware 只保证组件可启动，流程必须等用户解锁**（未解锁时等待 `ACTION_USER_UNLOCKED` 再开始）。

## 状态文件与回滚

`state/deploy.json`：见 architecture。旧 0.15 的 `state/bootstrap.json` + `state/state.json` 由 daemon 迁移：原样备份到 `state/backup/legacy-0.15/` 后合并为 `deploy.json`。

- teksystemd 的状态写入优先直写 `state/`（0777，临时文件+rename），写不了才回退 tekrootd；因此
  rootd 之前的失败也能写进 `state/deploy.json`。tekboot 在 rootd、网络校验、MDM 写库、启动 App 前
  会更新 `status.detail`，installer 直接打印当前步骤。
- `current/teksystemd` 启动脚本把 stdout/stderr 追加到 `state/teksystemd-<uid>.log`；
  tekadbd 接管超时 240s，失败 detail 会带上 teksystemd 进程是否存在与该日志文件大小。
- 失败处理：

  - 网络校验失败：检查设备 DNS 是否指向 boot network、证书是否匹配，修正后重跑 installer。
  - tekadbd 失败：`status.detail` 给出具体阶段（工程模式缺失、窗口未出现、输入回读失败等）。
  - tekboot 失败：写 `failed` 后进程退出并释放 `teksystemd` 锁，installer 可以直接重跑；bootstrap 进行中重跑会被锁挡住，需要等待或重启设备。
  - 安装超时：OEM `silentInstall` 厂商实现问题，保留现场排查后重试。
  - `deploy.json` 丢失/损坏：备份到 `state/backup/`，installer 重跑会重新写入。
  - 从 0.15 升级：旧的 `bootstrap.json`/`state.json` 会被迁移并备份；旧的 v2 tekrootd 由新 daemon 用 v2 shutdown 命令退出后重新拉起。

## 排障

`state/deploy.json` 的 `status.detail` 是当前步骤；`state/teksystemd-<uid>.log` 是 JVM
stdout/stderr；`state/tekadbd-ui.xml` 是工程模式卡住时的窗口树。
