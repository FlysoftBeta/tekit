# 引导安装与激活

boot installer 负责把 tekit 首次部署到设备：推送部署文件、经工程模式启动 `teksystemd --bootstrap`，由 teksystemd 内部的 tekboot 完成网络校验、MDM 写库、白名单广播与安装，最后由 App 收尾。catalog 不参与安装；installer 不下载 tekit APK。

## 发布输入

一个 tekit host 发布包包含：

```text
apk/tekit.apk
boot/catalog/index.cjs
boot/network/index.cjs
boot/installer/index.cjs
boot/installer/tekit-uiautomator.jar
data/config.examples/{catalog,network,installer}.json
```

`apk/tekit.apk` 里带有 `assets/tekrootd/<abi>/tekrootd`（静态二进制），installer 在部署时提取。设备侧自更新包是另一个产物（`tekit-update.tar.zst`，见 architecture）。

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

- `catalogs` 可以为空：没有 catalog 时 App 仍显示已安装与 MDM 托管应用。
- `mitm.certs` 至少一条匹配 `api.changyan.com`：installer 把它写进 bootstrap 配置，tekboot 用它做证书固定的网络校验。
- 配置是严格 JSON，未知字段拒绝。

## installer 流程

1. 等待唯一在线 adb 设备（120s），绑定 serial。
2. 读取设备信息（serial/model/manufacturer/sdk）。
3. 解析 `apk/tekit.apk`：versionCode、versionName、size、md5、签名证书 md5。
4. 创建 `/data/local/tmp/tekit/{current,staging,state,previous}`（0777），清理旧散落文件与旧 `current/`。
5. 推送：
   - `current/tekit.apk`（0644）
   - `current/tekrootd`（从 APK assets 提取，0755）
   - `current/teksystemd`（固定启动脚本，0755）
   - `current/version.json`（ReleaseManifest）
   - `state/bootstrap.json`（BootstrapConfig v3：selfApp + appConfig）
   - `state/token`（32 位随机 hex，0644；tekrootd 也可自行创建）
   - `bootstrap.sh`（`exec sh /data/local/tmp/tekit/current/teksystemd --bootstrap`）
   - `ui.jar`
6. `am start -W` 打开工程模式；推送并运行 legacy UiAutomator helper，在 `DEBUG&LOG → Adb Shell` 输入框写入短命令 `sh /data/local/tmp/tekit/bootstrap.sh`，回读校验后点击 START，按 Home。
7. 轮询 `state/state.json`：
   - `failed`：带 detail 报错退出，保留现场。
   - `app_installed`：执行一次 `am start -n app.tekit/.MainActivity`。
   - `complete`：删除 `ui.jar`/`ui.xml`/`bootstrap.sh`，退出。
   - 总超时 1800s。
8. 不重启设备、不轮询白名单；白名单刷新由 teksystemd 的广播完成。

## 设备端 tekboot

`teksystemd --bootstrap` 与普通启动走同一套逻辑：只要 `state/bootstrap.json` 存在且部署未完成，就执行 tekboot。

阶段（`state/state.json`）：

1. `starting`：确保 `tekrootd` 在线（必要时经 `setprop persist.sys.cmdservice.enable enable` + `cmd_skt` 拉起）。
2. 网络校验：`GET https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status`，TLS 用 bootstrap 配置里的证书做固定校验，要求响应 `{"network":"tekit",...}`。失败即 `failed`（说明 DNS/TLS 劫持没有生效，或对端是源站）。
3. `network_checked`：`tekmdmstored` 写 `mdmstore.APP_INFO` 的 tekit 条目并把 `HIDE_APP_DB` 中已有行原地覆盖为 `LEVEL=1,HIDING_FLAG=1`；`tekmdmserviced` 写 `mdmservice.APP_INFO` 的 tekit 条目。
4. `mdm_written`：teksystemd 发显式广播 `com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA` 到 `MdmRefeshServiceData`（`isOnlyWhiteList=true`、`syncApplist=1`、`serviceSyncWhiteUrl=true`）。
5. `installing`：绑定 `com.iflytek.mdmservice/.service.MdmSdkService`，调用 `IMdmInterface.silentInstall("/data/local/tmp/tekit/current/tekit.apk")`；每 1s 轮询安装结果，超时 180s。
6. `app_installed`：等 App 启动后调用 `systemd.bootstrapComplete`。
7. `complete`：清理安装辅助文件。

失败时写 `failed` 并保留全部文件；installer 重跑是幂等的（MDM 写入按包名覆盖，广播与 silentInstall 可重复）。

## App 激活

App 内 `EngineerModeActivation`：

1. 检查无障碍服务已启用（未启用则指引用户到系统设置）。
2. 打开 `com.sprd.engineermode/.EngineerModeActivity`。
3. 无障碍服务依次点击 `DEBUG&LOG`、`Adb Shell`。
4. 在输入框写入 `sh /data/local/tmp/tekit/current/teksystemd`，点击 START，按 Home。
5. 等待 teksystemd 通过 bridge 推送 Binder。

`StartupCoordinator` 在 App 进程启动与 `BOOT_COMPLETED` 时执行：已连接则跳过激活；否则在无障碍可用时自动激活；随后按权限状态启动 VPN。两者各只尝试一次，失败在状态卡显示。

## 状态文件

`state/state.json`：

```json
{ "phase": "starting|network_checked|mdm_written|installing|app_installed|complete|failed",
  "detail": null, "updatedAt": 0 }
```

写入经 tekrootd→tekfiled，先写临时位置再原子改名；installer 读取失败时下一轮重试。

## 失败与重试

- 网络校验失败：检查设备 DNS 是否指向 boot network、证书是否匹配，修正后重跑 installer。
- MDM 写库失败：目标 OEM 应用缺失或数据库被占用；installer 重跑会重试。
- 安装超时：`silentInstall` 依赖 OEM 厂商实现；保留现场，排查 OEM 服务后重试。
- `state/state.json` 丢失：teksystemd 重新判定；App 已安装时直接进入等待 App 确认，不重复写安装。
