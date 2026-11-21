# 引导安装与激活

本文描述把 tekit 装到目的机并让 eng 常驻的完整链路：boot installer（host 工具）、boot network（eng 内的临时 MITM）、bootstrap（eng 自主安装逻辑）与 App 激活（Accessibility 自动化）。

产品的正常状态由 App 管理；bootstrap 只在目的机还没有 tekit App、无法设置 VpnService 时使用。

## 组件与职责

| 组件 | 运行位置 | 职责 |
| --- | --- | --- |
| boot installer | host（`tools/bootinstaller`） | 通过 adb 注册设备、取 bootstrap 数据、推送 APK/配置/启动脚本；启动 adb daemon；打开工程模式并在其中启动 eng；轮询状态文件 |
| boot network | eng 进程内 | 目标包（MDM 应用）的 80/443 流量用 iptables REDIRECT 到透明 MITM；mock/reject 云端接口，并把 tekit APK 作为下载内容提供出去 |
| bootstrap | eng 进程内 | 读配置；App 未安装时启动 boot network；向两个 MDM 数据库写入 App 记录；监控 App 安装；把配置交给 App；等待 App 接管后拆除 network |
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

`BootstrapConfig`（`protocol` 模块，server 下发、installer 组装）：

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
               "rating": 4, "signature": "<cert md5>", "md5": "<apk md5>" },
  "bootNetwork": {
    "apkPath": "/data/local/tmp/tekit.apk",
    "spec": { "serverHost": "api.changyan.com", "apkPathPrefix": "/tekit/apk/",
              "targets": ["com.iflytek.mdmstore", "com.iflytek.mdmservice"],
              "certs": [{ "hostPattern": "*.changyan.com", "pem": "-----BEGIN..." }] }
  }
}
```

- `config` 是 App 之后直接访问 server、启动 VPN MITM 所需的全部配置；App 持久化后自行维护。
- `selfApp` 是 tekit 自己写入 MDM 数据库的记录，`downloadUrl` 指向 boot network 的 APK 地址。
- `bootNetwork.certs` 是 boot network 使用的证书（链 + PKCS#8 私钥），直接放在配置里，不落单独文件。
- 配置缺失时 eng 按普通 daemon 运行；版本不符或 JSON 非法时写 `FAILED` 状态并继续作为普通 daemon 运行。

## eng 启动顺序

1. 尝试写 `/data/local/tmp/tekit-eng` 启动脚本（installer 已预写；eng 写失败只记日志）。
2. 读 `/data/local/tmp/tekit-bootstrap.json`；缺失则不做 bootstrap。
3. 若状态文件已是 `COMPLETE` 且 `selfPackage` 已安装：保持 boot network 关闭，直接作为普通 daemon 运行。
4. 写状态 `STARTING`。
5. 如果 App 未安装，启动 boot network，状态 `NETWORK_READY`；如果 App 已安装（例如 boot installer 用 `--install-apk` 预装），跳过 boot network。
6. eng 解析两个 MDM 包的 UID，经 `cmd_skt` 拉起静态 C cmdsrv，再由 cmdsrv fork 出 setuid 的 cmdsrvpriv，把 `selfApp` 写入两个数据库（先删后插，幂等）。全部成功后状态 `MDM_WRITTEN`。
7. 每秒检查 `selfPackage` 是否已安装；安装后状态 `APP_INSTALLED`。
8. 保持 boot network 运行，等待 App 调 `eng.bootstrapComplete`（App 会先把自己的 VPN 启动起来）。
9. 拆除 boot network（只删自己加的 iptables 规则），状态 `COMPLETE`。
10. 任何一步失败写 `FAILED` 与具体原因，并清理 boot network；eng 继续以普通 daemon 运行。

`BootstrapStatus` 字段：`phase`、`detail`、`updatedAt`（epoch 毫秒）。installer 轮询到 `APP_INSTALLED` 或 `COMPLETE` 即成功退出；`FAILED` 直接报 detail。

MDM 应用从商店里下载 tekit APK 并安装这一步始终是手动的（工程机策略要求），eng 只等安装完成。

## boot network

boot network 需要 root/CAP_NET_ADMIN 才能执行 iptables。eng 以工程模式 App uid 1000 运行时没有这个能力；这种机型用 `--install-apk` 预装 App，bootstrap 会跳过 boot network，只写 MDM 数据库并等待 App 接管。

### 数据路径

```
目标包（uid 由 PackageManager 解析）的 TCP 80/443
  └─ iptables/ip6tables OUTPUT -m owner --uid-owner <uid> --dport 80,443 -j REDIRECT --to-ports <mitm>
       └─ eng 内 MitmServer（TRANSPARENT 模式）
            ├─ TLS：读 ClientHello，按 SNI 选证书后终结
            └─ HTTP：按 Host 头
                 ├─ MDM 域名控制接口：mock / reject / handler
                 └─ <serverHost><apkPathPrefix><md5>.apk：返回 config.bootNetwork.apkPath
```

- 透明模式没有 CONNECT；TLS 由 ClientHello SNI 选证书，HTTP 从 Host 头取目标。
- 证书必须使用目标 MDM 应用信任的证书（原型使用对应域名的真实证书）；由 server 配置下发，App 不打包任何私钥。
- 只重定向目标包；其他流量不受影响。DNS 不拦截：解析照常，重定向按端口生效，不依赖 fake-ip。
- MITM 同时尝试绑定 `127.0.0.1` 与 `::1`；只有 IPv6 loopback 绑定成功时才添加 ip6tables 规则，否则不拦截 IPv6 请求。
- 添加规则前先删除同参数的残留规则（eng 崩溃留下的），再 `-A`；停止时用与添加完全相同的 `-D` 规则删除，不 flush 其他规则。

### 控制接口 mock

与原型 `proxy.js` 一致：按 `host` + `path` glob 匹配，第一个命中生效，无命中即 passthrough。

- mock 为空成功体：`api.changyan.com` 的 `/mdm/sendMessageV3`、`/mdm/checkCodeV3`、`/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4`，`dcp.changyan.com` 的 `/dcp-upload/upload`。
- reject：`/mdm/dev/queryApplicationByConditionV7`（403）。
- 其余 MDM 接口 passthrough。

这些路由是产品逻辑，放在 `mitm` 模块的 `BuiltinMitm`，boot network 与 App 的 VPN MITM 共用。

## boot installer

`tools/bootinstaller`（Node.js，无第三方依赖）。参数：

- `--server <url>`：server 地址（必填）。
- `--apk <path>`：tekit APK；缺省从 server 的 `/api/v1/catalog/{selfPackage}/apk` 下载。
- `--serial <sn>`：adb 设备序列号；缺省要求只有一个在线设备。
- `--install-apk`：推送后直接 `adb install -r` tekit APK，跳过 boot network 安装。适用于 eng 没有 root/CAP_NET_ADMIN、无法执行 iptables 的机型。
- `--engineer <pkg/.Activity>`：工程模式 Activity，缺省 `com.sprd.engineermode/.EngineerModeActivity`。
- `--timeout <sec>`：启动工程模式后等待安装完成的秒数，默认 1800。
- `--adb <path>`：adb 可执行文件；缺省按 `ANDROID_HOME` / SDK 默认路径 / `PATH` 查找。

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

eng 异常退出时 boot network 的 iptables 规则可能残留；下一次 bootstrap 启动时会先删除同参数规则再加，不会累积。
