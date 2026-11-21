# 引导安装与激活

本文描述把 tekit 装到目的机并让 eng 常驻的完整链路：boot installer（host 工具）、外部 boot network（host/外部代理）、bootstrap（eng 自主安装逻辑）与 App 激活（Accessibility 自动化）。

产品的正常状态由 App 管理；bootstrap 只在目的机还没有 tekit App、无法设置 VpnService 时使用。

## 组件与职责

| 组件 | 运行位置 | 职责 |
| --- | --- | --- |
| boot installer | host（`boot/installer`） | 通过 adb 注册设备、取 bootstrap 数据、推送 APK/配置/启动脚本；启动 adb daemon；打开工程模式并在其中启动 eng；轮询状态文件 |
| boot network | host/外部代理 | 目标 MDM 流量由外部代理做 MITM；mock/reject 云端接口，并把 tekit APK 作为下载内容提供出去。eng 不启动 iptables |
| bootstrap | eng 进程内 | 读配置；向两个 MDM 数据库写入 App 记录；监控 App 安装；把配置交给 App |
| App 激活 | App 进程内 | AccessibilityService 驱动工程模式界面，以工程模式身份执行 `/data/local/tmp/tekit-eng` |

bootstrap 期间 source of truth 是 boot installer 与 eng；App 安装并连接 eng 后 source of truth 变为 App。

## 设备上的文件

| 路径 | 写入者 | 用途 |
| --- | --- | --- |
| `/data/local/tmp/tekit.apk` | installer | bootstrap 期间 `app_process` 加载的 APK；内含 `assets/cmdsrv/<abi>/tekit-cmdsrv` |
| `/data/local/tmp/tekit-cmdsrv` | installer | 从 APK asset 提取并 `chmod 0755` 的静态 C cmdsrv/cmdsrvpriv 二进制 |
| `/data/local/tmp/tekit-eng-bootstrap` | installer | 启动 bootstrap eng 的脚本 |
| `/data/local/tmp/tekit-bootstrap.json` | installer | `BootstrapConfig`，严格 JSON |
| `/data/local/tmp/tekit-bootstrap-status.json` | installer + eng | installer 预创建为 0666；eng 写入 phase/detail |
| `/data/local/tmp/tekit-eng` | installer + eng | App 侧激活脚本；installer 预写，eng 每次启动尝试重写 |

两个启动脚本内容不同，不做互相回退：

```sh
# tekit-eng-bootstrap
#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit.apk /system/bin \
    --nice-name=tekit-eng app.tekit.daemon.eng.EngMain
```

```sh
# tekit-eng
#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path="$(/system/bin/pm path app.tekit | /system/bin/head -n 1 | /system/bin/sed 's/^package://')" \
    /system/bin --nice-name=tekit-eng app.tekit.daemon.eng.EngMain
```

两个脚本都由写入者 `chmod 0755`。状态文件由 installer 预创建为 0666，eng 在不能创建临时文件时直接写目标文件；installer 仍可读。

`cmdsrv` 不用启动脚本：boot installer 从 APK 里提取 `assets/cmdsrv/<abi>/tekit-cmdsrv`，推到 `/data/local/tmp/tekit-cmdsrv` 并 `chmod 0755`。App 激活时的 eng 以工程模式 App uid 1000 运行，不能写 `/data/local/tmp`，因此只使用这个已存在的文件；shell/root 调试路径仍可自解压。`/data/local/tmp/tekit-eng` 也由 installer 预写，避免 uid 1000 的 eng 无法创建它。

## bootstrap 配置

`BootstrapConfig`（`protocol` 模块，installer 按 server 的 bootstrap 数据组装）：

```json
{
  "version": 1,
  "config": { "serverUrl": "...", "token": "...", "selfPackage": "app.tekit",
              "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
              "mitm": { "certs": [{ "hostPattern": "*.changyan.com", "pem": "-----BEGIN..." }] },
              "vpnPackages": ["com.iflytek.mdmstore", "com.iflytek.mdmservice"] },
  "selfApp": { "appId": 1922656, "name": "tekit", "packageName": "app.tekit",
               "downloadUrl": "https://api.changyan.com/tekit/apk/<md5>.apk",
               "versionCode": 1, "versionName": "0.1", "size": 123,
               "rating": 4, "signature": "<cert md5>", "md5": "<apk md5>" }
}
```

- `config` 是 App 之后直接访问 server、启动 VPN MITM 所需的全部配置；App 持久化后自行维护。
- `selfApp` 是 tekit 自己写入 MDM 数据库的记录，`downloadUrl` 指向外部 boot network 的 APK 地址。
- 外部 boot network 的 host、targets、证书和 APK 路径由它自己的配置维护，不从 server/bootstrap 下发；server 不运行 boot network。
- 配置缺失时 eng 按普通 daemon 运行；版本不符或 JSON 非法时写 `FAILED` 状态并继续作为普通 daemon 运行。

## eng 启动顺序

1. 尝试写 `/data/local/tmp/tekit-eng` 启动脚本（installer 已预写；eng 写失败只记日志）。
2. 读 `/data/local/tmp/tekit-bootstrap.json`；缺失则不做 bootstrap。
3. 若状态文件已是 `COMPLETE` 且 `selfPackage` 已安装：直接作为普通 daemon 运行。
4. 写状态 `STARTING`。
5. 写入两个 MDM 数据库，状态 `MDM_WRITTEN`。
6. 每秒检查 `selfPackage` 是否已安装；安装后状态 `APP_INSTALLED`。
7. 等待 App 调 `eng.bootstrapComplete`（App 会先把自己的 VPN 启动起来），状态 `COMPLETE`。
8. 任何一步失败写 `FAILED` 与具体原因；eng 继续以普通 daemon 运行。

`BootstrapStatus` 字段：`phase`、`detail`、`updatedAt`（epoch 毫秒）。installer 轮询到 `APP_INSTALLED` 或 `COMPLETE` 即成功退出；`FAILED` 直接报 detail。

MDM 应用从商店里下载 tekit APK 并安装这一步始终是手动的（工程机策略要求），eng 只等安装完成。

## boot network（外部）

boot network 不在 eng 内，也不在设备上执行 iptables。它是 host/外部代理：MDM 应用访问云端时经过它，返回 mock/reject 或 tekit APK。这样 eng 只需要 uid 1000 也能完成 bootstrap，不需要 root/CAP_NET_ADMIN。

```
MDM 应用 -> 外部 boot network/MITM -> 云端 mock/reject 或 tekit APK
```

- 外部代理按与 App VPN 相同的 host/path 路由语义处理 MDM 控制接口；具体部署不在这个仓库内。
- 外部 boot network 使用目标 MDM 应用信任的证书，证书和 targets 由外部服务自己配置；server 的 `mitm.certs` 只供 App VPN 使用。
- `selfApp.downloadUrl` 指向外部 boot network 提供的 APK 地址。
- eng 只写 MDM 数据库并等待商店安装完成，不启动、不关闭、不清理任何 iptables 规则。

### 外部项目

`boot/network` 是独立 Node.js 项目，只读同目录的 `config.json`，不接受命令行参数：

```json
{
  "httpPort": 80,
  "httpsPort": 443,
  "cert": "../certs/iflytek.pem",
  "dns": ["1.1.1.1", "8.8.8.8", "114.114.114.114"],
  "apk": {
    "host": "api.changyan.com",
    "pathPrefix": "/tekit/apk/",
    "file": "../apps/tekit.apk"
  },
  "routes": [
    { "host": "api.changyan.com", "path": "/mdm/sendMessageV3", "mock": { "message": "", "class": "com.iflytek.edu.mdm.model.ResultModel", "status": "200" } },
    { "host": "api.changyan.com", "path": "/mdm/dev/queryApplicationByConditionV7", "reject": true }
  ]
}
```

```bash
cd boot
pnpm install
pnpm network
```

它和 `server` 是两套进程、两套配置；server 不读取也不启动它。

### 控制接口 mock

与原型 `proxy.js` 一致：按 `host` + `path` glob 匹配，第一个命中生效，无命中即 passthrough。

- mock 为空成功体：`api.changyan.com` 的 `/mdm/sendMessageV3`、`/mdm/checkCodeV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4`，`dcp.changyan.com` 的 `/dcp-upload/upload`。
- reject：`/mdm/dev/queryApplicationByConditionV7`（403）。
- 其余 MDM 接口 passthrough。

这些路由的产品语义在 `mitm` 模块的 `BuiltinMitm`，外部 boot network 与 App 的 VPN MITM 保持一致。

## boot installer

`boot/installer`（Node.js，无第三方依赖）只读同目录的 `config.json`，不接受命令行参数。配置：
```json
{
  "server": "http://192.168.110.42:8080",
  "apk": "../apps/tekit.apk",
  "serial": null,
  "engineer": "com.sprd.engineermode/.EngineerModeActivity",
  "timeoutSec": 1800,
  "adb": null
}
```

- `server`：server 地址（必填）。
- `apk`：tekit APK，相对 `config.json`。
- `serial`：adb 设备序列号；`null` 要求只有一个在线设备。
- `engineer`：工程模式 Activity。
- `timeoutSec`：启动工程模式后等待安装完成的秒数。
- `adb`：adb 可执行文件；`null` 按 `ANDROID_HOME` / SDK 默认路径 / `PATH` 查找。

```bash
cd boot
pnpm install
pnpm installer
```

步骤：

1. `adb getprop` 读 `ro.serialno`、`ro.product.model`、`ro.product.manufacturer`、`ro.build.version.sdk`。
2. `POST /api/v1/devices` 注册（幂等）；`GET /api/v1/devices/{sn}/bootstrap` 取 bootstrap 数据。
3. 读取或下载 APK，校验 `selfApp.md5` 与 `size`；写配置与两个启动脚本到临时目录。
4. `adb push` APK、cmdsrv、配置、bootstrap 启动脚本到 `/data/local/tmp`；预创建 0666 的状态文件；`chmod 0644`/`0755`/`0666`。
5. 以 shell 身份启动 adb daemon（`app_process … AdbMain`）。
6. 打开工程模式 Activity，用 `uiautomator dump` + `input tap` 依次点击 `DEBUG&LOG`、`Adb Shell`，在第一个 `EditText` 输入 `/data/local/tmp/tekit-eng-bootstrap`，点击第一个 `START`。
7. 每秒 `cat` 状态文件，打印 phase；到 `APP_INSTALLED`/`COMPLETE` 后提示用户在 MDM 商店手动安装 tekit，退出 0。
8. 等待期间每 2 秒 `setprop persist.sys.cmdservice.enable enable`（SPRD 工程机需要）。

任何一步失败都要给出具体原因（adb 错误、状态文件 `FAILED` 的 detail、UI 找不到控件），退出码非 0。

## App 激活 eng

App 在 eng 未连接时显示激活卡片：

1. 检查 AccessibilityService 是否启用；未启用时打开系统无障碍设置页。
2. 启动工程模式 Activity。Activity 不存在时显示手动激活步骤，并允许复制 `/data/local/tmp/tekit-eng`。
3. `EngineerModeActivationService` 观察窗口变化，按文本匹配依次点击：`DEBUG&LOG` → `Adb Shell` → 第一个 `EditText` 设为 `/data/local/tmp/tekit-eng` → 第一个 `START`。输入优先用 `ACTION_SET_TEXT`，失败时退回剪贴板粘贴。
4. 30 秒内 eng 未 attach 则失败，报告停在哪一步；可重试。
5. 激活成功后 App 通过 `eng.bootstrapConfig` 取 server 地址、设备 token 与 MITM 配置并持久化；取不到说明设备不是经 bootstrap 安装的，App 用设备 SN 向用户填写的 server 自行注册并取配置。

工程模式界面只在 SPRD 工程机上存在，激活是 ROOT 权限路径；adb 启动的 shell 模式 eng 只用于调试。

## 修复

`tekit-eng` 脚本每次 eng 启动都会重写，指向当前安装路径，App 升级后无需重新配置。App 丢失（卸载）后 `/data/local/tmp/tekit-eng` 失效，需要重新跑 boot installer 或用工程模式手动执行启动命令。

eng 异常退出不影响外部 boot network；设备侧没有需要清理的 iptables 规则。
