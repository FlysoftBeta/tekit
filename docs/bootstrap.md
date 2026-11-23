# 引导安装与激活

本文描述把 tekit 装到目的机并让 eng 常驻的完整链路：server（APK 唯一所有者）、boot installer（adb 首次安装）、外部 boot network（只过滤 MDM 云端接口）、bootstrap（eng 自主安装）与 App 激活。

bootstrap 只在目的机还没有 tekit App、无法设置 VpnService 时使用。正式运行时由 App 的 always-on VPN 承担 eng-network 与 network 的职责。

## 组件与职责

| 组件 | 运行位置 | 职责 |
| --- | --- | --- |
| server | host/后台（`boot/server`） | 设备注册、配置、应用目录；唯一拥有 APK，installer 从这里拉 APK |
| boot installer | host（`boot/installer`） | 注册设备、从 server 下载 APK、推送 APK/配置/脚本、启动 adb daemon、在工程模式里启动 eng、轮询状态 |
| boot network | host/外部代理（`boot/network`） | 只 mock/reject MDM 云端接口；不提供 APK，不依赖 server |
| eng-network | eng 进程内 | bootstrap 期间在 `127.0.0.1:18080` 提供已推送的 APK，MDM 记录指向本地 |
| bootstrap | eng 进程内 | 读配置；启动本地 APK 服务；写两个 MDM 数据库；等待 App 安装；把配置交给 App |
| App 激活 | App 进程内 | AccessibilityService 驱动工程模式界面，执行 `/data/local/tmp/tekit/activate.sh` |

bootstrap 期间 installer 只用 server 拉 APK 和注册设备；APK 推到设备后，eng 写 MDM 记录、MDM 商店下载都不再访问 server。

## 设备上的文件

| 路径 | 写入者 | 用途 |
| --- | --- | --- |
| `/data/local/tmp/tekit/tekit.apk` | installer | bootstrap 期间 `app_process` 加载的 APK，同时由 eng 本地 HTTP 服务提供给 MDM 商店 |
| `/data/local/tmp/tekit/cmdsrv` | installer | 从 APK asset 提取并 `chmod 0755` 的静态 C cmdsrv/cmdsrvpriv |
| `/data/local/tmp/tekit/bootstrap.sh` | installer | 启动 bootstrap eng 的脚本 |
| `/data/local/tmp/tekit/bootstrap.json` | installer | `BootstrapConfig`，严格 JSON |
| `/data/local/tmp/tekit/state.json` | installer + eng | 唯一部署状态；installer 写 `installer.rebootedAt`，eng 写 `phase` 和 `whitelistedThisBoot` |
| `/data/local/tmp/tekit/activate.sh` | installer + eng | App 侧激活脚本；installer 预写，eng 尝试重写 |

启动脚本：

```sh
# tekit-eng-bootstrap
#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/tekit.apk /system/bin \
    --nice-name=tekit-eng app.tekit.daemon.eng.EngMain
```

```sh
# tekit-eng
#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path="$(/system/bin/pm path app.tekit | /system/bin/head -n1 | /system/bin/sed 's/^package://')" /system/bin \
    --nice-name=tekit-eng app.tekit.daemon.eng.EngMain
```

## BootstrapConfig

installer 写：

```json
{
  "version": 1,
  "config": {
    "serverUrl": "http://192.168.110.42:8080",
    "token": "<device token>",
    "selfPackage": "app.tekit",
    "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
    "mitm": { "certs": [{ "hostPattern": "*.changyan.com", "pem": "-----BEGIN..." }] },
    "vpnPackages": ["com.iflytek.mdmstore", "com.iflytek.mdmservice"]
  },
  "selfApp": {
    "appId": 1922656,
    "name": "tekit",
    "packageName": "app.tekit",
    "downloadUrl": "http://127.0.0.1:18080/<md5>.apk",
    "versionCode": 1,
    "versionName": "0.1",
    "size": 143608066,
    "rating": 5,
    "signature": "<cert md5>",
    "md5": "<apk md5>"
  }
}
```

`selfApp.downloadUrl` 由 installer 改成 eng 本地地址；eng 启动后再次确保使用本地服务。`config` 是 App 后续直接访问 server、启动 VPN MITM 的全部配置。installer 会把 `config.serverUrl` 覆盖成自己的 `publicUrl`，因此 installer 控制面地址和设备公开地址可以不同。

## eng 启动顺序

1. 尝试写 `/data/local/tmp/tekit/activate.sh`（installer 已预写；失败只记日志）。
2. 读 `/data/local/tmp/tekit/bootstrap.json`；缺失则以普通 daemon 运行。
3. 状态文件已是 `COMPLETE` 且 App 已安装：直接作为普通 daemon 运行。
4. 写 `STARTING`；启动 `LocalApkServer`（`127.0.0.1:18080`，文件 `/data/local/tmp/tekit/tekit.apk`）。
5. 通过 cmd_skt/C cmdsrv 把 `selfApp` 写入两个 MDM 数据库，downloadUrl 指向本地；状态 `MDM_WRITTEN`。eng 在连接 cmd_skt 前自己 setprop 一次，并在 1 秒内等待 socket。之后启动 `SelfMdmWatchdog`，按 DB mtime 每 1000ms 维护 self 记录。
6. 每秒检查 App 是否安装；安装后状态 `APP_INSTALLED`。installer 点击 START 后按 Home，避免 EngineerMode 挡住后续流程。
7. 等待 App 调 `eng.bootstrapComplete`；App 先启动自己的 VPN。
8. 关闭本地 APK 服务，状态 `COMPLETE`；任何异常写 `FAILED` 与具体原因。

## boot installer

配置固定为 `data/config/installer.json`，只有：

```json
{
  "server": "http://192.168.110.42:8080",
  "publicUrl": "https://tekit.example.com"
}
```

- `server`：installer 用来注册设备、拉 bootstrap、下载 APK 的控制面地址。
- `publicUrl`：写入设备 `DeviceConfig.serverUrl` 的地址，供设备在正式拓扑里访问 server；它可以与 installer 的 `server` 不同。
- 无命令行参数。installer：

1. 等 adb 出现且只有一个在线设备；选中的 serial 绑定到之后所有 adb 命令（`adb -s <serial>`），不执行无 serial 的 shell。
2. `POST /api/v1/devices` 注册，取 token。
3. `GET /api/v1/devices/{sn}/bootstrap` 取 `selfApp`。
4. 用 token `GET /api/v1/catalog/{selfPackage}/apk` 下载 APK；下载前先查 `data/cache/installer/<md5>.apk`，大小和 MD5 都匹配时直接使用缓存，不请求 server。下载到缓存目录的临时文件，校验 `selfApp.md5` 与 `size` 后原子改名为缓存文件，再复制到 staging。
5. 推送 APK、cmdsrv、bootstrap 配置、两个脚本、预创建状态文件；chmod 0644/0755/0666。
6. 启动 shell 身份的 adb daemon，打开工程模式 Activity；推送 `tekit/ui.jar` 并在设备内执行 `uiautomator runtest`。测试类依次点击 `DEBUG&LOG` → `Adb Shell`，用 `UiObject.setText` 写入 `/data/local/tmp/tekit/bootstrap.sh`，点击 `START` 后按 Home。整个 UI 序列在设备内完成，不再从 host 反复 `uiautomator dump`，也不经过中文输入法。
7. 等状态到 `MDM_WRITTEN` 后读取 `state.json`：如果 `installer.rebootedAt` 为空且 `whitelistedThisBoot` 不为 true，就重启一次；重启完成后、启动 eng 之前写入 `rebootedAt`。等原 serial 的 adb 重新上线并等 `sys.boot_completed=1`；重启后重新推送 APK/cmdsrv/配置/脚本，再启动 adb daemon、重新打开工程模式启动 eng。eng 在确认 App 已安装且 `installer.rebootedAt` 存在后写 `whitelistedThisBoot=true`；之后不再重启。
8. 继续每秒读状态；`APP_INSTALLED`/`COMPLETE` 成功退出，`FAILED` 报 detail。cmd_skt 的 setprop 由 eng 在连接前执行一次，installer 不再循环设置。

`/data/local/tmp/tekit` 在 userdata 上，普通重启通常保留；但 OEM 清理器可能清空它，所以重启后 installer 不依赖旧文件，会重新推送。`state.json` 同时记录 installer 确认过的重启；如果目录被清空，部署状态也会丢失，下一次重跑 installer 会重新判断。

MDM 写入必须重启才生效，所以安装发生在自动重启之后；installer 不安装 APK，不启动 boot network。

## boot network

`boot/network` 是独立的外部服务，只 mock/reject MDM 云端接口：

- `api.changyan.com`：`sendMessageV3`、`checkCodeV3`、`dev/insertViolationRecord`、`uploadViolationV4` → 200 空成功体；`dev/queryApplicationByConditionV7` → 403 `Forbidden`（正式运行时由 App 的系统更新窗口决定是否放行无 `userId` 的查询）。
- `dcp.changyan.com/dcp-upload/upload` → 200 大数据空成功体。
- 其余请求 passthrough。
- 不提供 APK；boot 期间 APK 由 eng 的本地服务提供。
- 证书和路由编译进代码；配置只有 `{"listen":{"httpPort":80,"httpsPort":443}}`。

## 正式运行

App 安装后，always-on VPN 启动自己的 MITM（`BuiltinMitm` + APK 文件路由）并承担 eng-network 与 network 的职责；eng 的本地 APK 服务只用于 bootstrap，`bootstrapComplete` 后关闭。

## App 激活

App 在 eng 未连接时显示激活卡片：

1. 检查 AccessibilityService；未启用时打开系统无障碍设置页。
2. 启动工程模式 Activity；不存在时显示手动激活并允许复制 `/data/local/tmp/tekit/activate.sh`。
3. 观察窗口，依次点击 `DEBUG&LOG` → `Adb Shell` → 第一个 `EditText` 设为 `/data/local/tmp/tekit/activate.sh` → 第一个 `START`。
4. 30 秒内 eng 未 attach 则报告停在哪一步，可重试。
5. 激活成功后 App 通过 `eng.bootstrapConfig` 取 server 地址、token 与 MITM 配置并持久化；取不到则用 SN 向用户输入的 server 自行注册。
