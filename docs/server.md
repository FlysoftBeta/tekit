# server

server 管理设备与应用分发：设备按 SN 注册，下发设备配置、应用目录与 APK。boot installer 与 App 都直接访问它。

实现是 `android/server`（Kotlin/JVM，JDK `HttpServer` + `protocol` 的 DTO），数据是目录里的 JSON 与 APK 文件，无数据库。

## 启动

```sh
cd android
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew :server:installDist
server/build/install/server/bin/server --data <dir> --listen 0.0.0.0 --port 8080
```

`<dir>/config.json` 首次启动自动生成，需要手工填 `adminToken` 与证书：

```json
{
  "version": 1,
  "publicUrl": "http://192.168.1.10:8080",
  "adminToken": "<随机串>",
  "selfPackage": "app.tekit",
  "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
  "vpnPackages": ["com.iflytek.mdmstore", "com.iflytek.mdmservice"],
  "mitm": { "certs": [{ "hostPattern": "*.changyan.com", "pem": "-----BEGIN..." }] }
}
```

- `download`：MDM 数据库里 APK 下载地址的前缀。外部 boot network 会用 `scheme://host<pathPrefix><md5>.apk` 提供 APK。
- `mitm.certs`：HTTPS 拦截证书（链 + PKCS#8 私钥的 PEM），由 server 下发给 installer 与 App。必须使用目标 MDM 应用信任的证书。
- 部署在 TLS 反代后面时把 `publicUrl` 写成外部地址；server 本身只说 HTTP。

## 数据布局

```
<dir>/config.json
<dir>/catalog.json              # 包名 -> 版本列表（元数据）
<dir>/apps/<pkg>/<versionCode>.apk
<dir>/devices/<serial>.json     # 注册信息、设备 token、配置覆盖
```

## API

所有请求/响应体是严格 JSON（未知字段拒绝）。设备接口要求 `Authorization: Bearer <deviceToken>`；admin 接口要求 `Authorization: Bearer <adminToken>`。错误响应同为 JSON：`{"error":"<码>","message":"..."}`，HTTP 状态 400/401/403/404/409/500。

### 设备

| 方法 | 路径 | 请求 | 响应 |
| --- | --- | --- | --- |
| GET | `/api/v1/health` | – | `{"version":1}` |
| POST | `/api/v1/devices` | `RegisterDeviceParams{serial,model,manufacturer,sdkInt}` | `DeviceRegistration{serial,token,serverUrl}` |
| GET | `/api/v1/devices/{serial}/bootstrap` | – | `BootstrapPayload` |
| GET | `/api/v1/devices/{serial}/config` | – | `DeviceConfig` |
| GET | `/api/v1/catalog` | – | `Catalog{apps:[CatalogApp]}` |
| GET | `/api/v1/catalog/{packageName}/apk` | – | APK 字节 |

- 注册幂等：已存在的 SN 返回原 token。
- `BootstrapPayload{config, selfApp, bootNetwork}`：`config` 是 App 后续直接使用的 `DeviceConfig`；`selfApp` 是 `selfPackage` 最新版本的 `MdmApp`（`downloadUrl` 按 `download` 拼好）；`bootNetwork{serverHost, apkPathPrefix, targets, certs}` 供 installer 组装 `BootstrapConfig`。
- `DeviceConfig{serverUrl, token, selfPackage, download, mitm, vpnPackages}`：App 持久化后直接访问 server、启动 VPN MITM。

### admin

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/admin/apps` | 应用目录 |
| PUT | `/api/v1/admin/apps/{pkg}/{versionCode}/{versionName}?appId=&name=&rating=&signature=` | body 为 APK，server 计算 `size`/`md5` 并落盘 |
| DELETE | `/api/v1/admin/apps/{pkg}` | 删除该包全部版本 |
| GET | `/api/v1/admin/devices` | 设备列表 |
| PUT | `/api/v1/admin/devices/{serial}/config` | body `DeviceConfig`，设备级覆盖 |
| DELETE | `/api/v1/admin/devices/{serial}` | 删除设备 |

应用目录返回每个包 `versionCode` 最大的版本。`signature` 是 APK 签名证书的 DER MD5（小写 hex），`md5` 是 APK 文件 MD5。

上传示例：

```sh
tools/server/upload-app.sh --server http://127.0.0.1:8080 --admin-token <token> \
  --apk path/to/app.apk --package com.example.app --app-id 1001 --name Example
```

`tools/server/upload-app.sh` 调用 Node 脚本分析 APK（版本、签名证书 MD5），不需要手工填元数据。

## 设备接入流程

1. boot installer `POST /devices` 注册，取 bootstrap 数据，把 `selfApp` 写进 MDM 数据库（由 eng 执行），APK 由外部 boot network 提供。
2. tekit App 安装后从 eng 取 `BootstrapConfig`，持久化 server 地址、token 与 MITM 配置。没有 bootstrap 的设备也可以在 App 的「应用」页输入 server 地址，由 App 用 SN 注册并拉取配置。
3. 用户勾选要接入管理的应用：App 从 `/catalog/{pkg}/apk` 下载并校验 md5，组装 `MdmApp`（`downloadUrl` 按 `download` 拼好），经 eng 写入 MDM 数据库。MDM 商店之后经由 App 的 VPN MITM 下载。
4. 设备卸载/换机由 admin 删除设备记录。

App 拉目录与下载 APK 都需要设备 token；token 在注册响应里只返回一次，丢失后由 admin 重新注册或删除设备记录后重来。
