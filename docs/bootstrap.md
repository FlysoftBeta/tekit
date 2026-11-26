# 引导安装与激活

boot installer 负责把一个 tekit 版本首次部署到设备：推 APK、启动工程模式、拉起 bootstrap eng、写 MDM、处理白名单重启、等待 App 安装、交给 App。catalog 不参与安装；installer 不从网络下载 tekit APK。

## 发布输入

一个 tekit 版本包含：

```text
apk/tekit.apk
boot/catalog/index.cjs
boot/network/index.cjs
boot/installer/index.cjs
boot/installer/tekit-uiautomator.jar
data/config.examples/{catalog,network,installer}.json
```

installer 从发布目录定位 `apk/tekit.apk`，解析 versionCode、versionName、size、md5、签名证书 MD5，生成 MDM selfApp。

## 配置

installer 只读 `data/config/installer.json`：

```json
{
  "appConfig": {
    "catalogs": [
      "https://catalog.example/api/v1/manifest"
    ],
    "download": {
      "scheme": "https",
      "host": "api.changyan.com",
      "pathPrefix": "/tekit/apk/"
    },
    "mitm": {
      "certs": [
        { "hostPattern": "*.changyan.com", "pem": "-----BEGIN CERTIFICATE-----\n..." }
      ]
    }
  }
}
```

- `catalogs` 必填、非空；每个是 catalog manifest URL。
- `download` 可选；缺失时 App 使用编译默认值。
- `mitm` 可选；缺失时 App 使用编译进 APK 的默认证书。
- 不包含 server URL、设备 token、APK 路径。
- 配置是严格 JSON，未知字段拒绝。

## 设备目录

```text
/data/local/tmp/tekit/
  tekit.apk
  cmdsrv
  bootstrap.json
  bootstrap.sh
  activate.sh
  state.json
  ui.jar
  ui.xml
```

installer 创建目录（0777），清理旧的 `/data/local/tmp/tekit-*` 文件。

## state.json

```json
{
  "phase": "starting | mdm_written | app_installed | complete | failed",
  "detail": null,
  "updatedAt": 0,
  "installer": { "rebootedAt": null },
  "whitelistedThisBoot": false
}
```

所有权：

- eng 写 `phase/detail/updatedAt`。
- installer 在重启完成、eng 尚未启动时写 `installer.rebootedAt`。
- eng 在 App 已安装且 `installer.rebootedAt` 存在后写 `whitelistedThisBoot=true`。
- installer 只有在 `whitelistedThisBoot=true` 时认为本次启动已经加载过 MDM 白名单。
- 写入使用临时文件 + rename；installer 读取失败时下一轮重试。

## bootstrap.json

installer 写入：

```json
{
  "version": 2,
  "selfApp": {
    "appId": 1922656,
    "name": "tekit",
    "packageName": "app.tekit",
    "downloadUrl": "http://127.0.0.1:18080/<md5>.apk",
    "versionCode": 14,
    "versionName": "0.14",
    "size": 0,
    "rating": 5,
    "signature": "<cert md5>",
    "md5": "<apk md5>"
  },
  "appConfig": {
    "catalogs": ["https://catalog.example/api/v1/manifest"],
    "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
    "mitm": { "certs": [] }
  },
  "config": {
    "serverUrl": "https://catalog.example",
    "token": "",
    "selfPackage": "app.tekit",
    "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
    "mitm": { "certs": [] },
    "vpnPackages": ["com.iflytek.mdmstore", "com.iflytek.mdmservice"]
  }
}
```

- `appConfig` 是 App 配置的初始值。
- `config` 是旧 App 的过渡解码结构，新 App 不使用；后续版本删除。
- `selfApp.downloadUrl` 指向 eng 本地 APK 服务，仅在 bootstrap 阶段有效。
- App 采纳 `appConfig` 后持久化到 `files/device.json`；之后以 App 为准，eng 重连不会覆盖本地设置。
- 本地已有 App 配置时，App 不会再次采纳 bootstrap 的 `appConfig`。

## installer 流程

1. 等待唯一在线 adb 设备，绑定 serial。
2. 读取设备信息并记录。
3. 从发布目录定位 `apk/tekit.apk`，解析 metadata。
4. 生成 staging：APK、bootstrap.json、bootstrap.sh、activate.sh、cmdsrv（从 APK asset 提取）。
5. 创建 `/data/local/tmp/tekit`，清理旧散落文件，推送文件并 chmod。
6. 启动 shell 身份的 adb daemon。
7. 打开工程模式 Activity，推送 `ui.jar`，执行：

```bash
uiautomator runtest /data/local/tmp/tekit/ui.jar \
  -c app.tekit.bootstrap.BootstrapUi \
  -e command "sh /data/local/tmp/tekit/bootstrap.sh"
```

8. 测试类在设备内点击 `DEBUG&LOG` → `Adb Shell`，只向输入框写入固定短命令 `sh /data/local/tmp/tekit/bootstrap.sh`；写入后回读校验，字符不一致时重试并逐字符修复，精确匹配后才点击 `START`，随后按 Home。`bootstrap.sh` 已由 installer 直接推送，不再通过输入框传输脚本内容。
9. 轮询 `state.json`，接受 `mdm_written/app_installed/complete/failed`。
10. 如果 `whitelistedThisBoot` 不为 true 且 `installer.rebootedAt` 为空：
    - 重启设备；
    - 等待原 serial 上线和 `sys.boot_completed=1`；
    - 重新推送文件；
    - 在启动 eng 前写 `installer.rebootedAt`；
    - 启动 adb daemon 和 eng。
11. 等待用户在 MDM 商店安装 tekit；eng 检测到安装后写 `app_installed` 并在条件满足时写 `whitelistedThisBoot`。
12. 等待 App 调用 `bootstrapComplete`，eng 写 `complete`，installer 退出。

## 工程模式自动化

- 使用设备内 legacy UI Automator 1（`uiautomator runtest`），不额外安装 instrumentation APK。
- `BootstrapUi` 负责找按钮、写入短命令、回读、START、按 Home。
- 输入框只接收固定短命令 `sh /data/local/tmp/tekit/bootstrap.sh`；长脚本不再经过 Accessibility 文本注入。
- `setText` 后 `getText` 精确比较；不一致时重试，并逐字符构建前缀修复字符顺序；最终不匹配则失败并带回实际文本。
- `Configurator.waitForIdleTimeout=0`，避免工程模式持续动画触发 10 秒 idle 等待。
- 所有 UI 序列在设备内完成，不从 host 反复 `uiautomator dump`。
- 中文输入法不参与：setText 通过 Accessibility ACTION_SET_TEXT。
- installer 把 helper jar 推到 `/data/local/tmp/tekit/ui.jar`；部署完成后由 eng 清理。

## 重启与白名单

MDM 白名单在启动时读取，写入 MDM 后通常需要重启一次。判断使用 `state.json`：

- `installer.rebootedAt == null`：installer 尚未确认执行过重启。
- `whitelistedThisBoot == true`：tekit 已安装，且 installer 已确认执行过重启；本次启动白名单已生效。
- 只有 `whitelistedThisBoot` 为 true 且 App 已安装时，installer 不再重启。
- App 未安装但已重启：不再重复重启，只等待安装。
- state 丢失时 installer 重新判断，可能再次重启。

## App 激活

App 内 `EngineerModeActivation`：

1. 打开 `com.sprd.engineermode/.EngineerModeActivity`。
2. AccessibilityService 依次点击 `DEBUG&LOG` → `Adb Shell`。
3. 写入 `/data/local/tmp/tekit/activate.sh`。
4. 点击 START。
5. 调用 `GLOBAL_ACTION_HOME` 关闭工程模式 Activity，eng 在后台等待 Binder attach。
6. 等待 App 与 eng 建立 Binder。

启动时 `StartupCoordinator` 并行尝试 Daemon 激活和 VPN 启动；每项只尝试一次，失败由 UI 状态呈现。

## 清理与失败

- `COMPLETE` 后 eng 删除 `tekit.apk`、`bootstrap.sh`、`ui.jar`、`ui.xml`。
- 保留 `cmdsrv`、`activate.sh`、`state.json`、`bootstrap.json`。
- bootstrap 失败时保留文件并写 `failed/detail`，installer 可重跑；重跑复用 `state.json` 与已推送文件。
- `/data/local/tmp/tekit` 在 userdata 上，普通重启保留；OEM 清理器可能清空，installer 重跑会重新创建。
