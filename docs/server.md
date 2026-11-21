# server

server 管理设备与应用分发：设备按 SN 注册，下发设备配置、应用目录与 APK。boot installer 与 App 都直接访问它。

实现是 `boot/server`（Node.js，CommonJS，无第三方依赖），数据是 `dataDir` 下的 JSON 与 APK 文件，无数据库。启动只读同目录的 `config.json`，不接受命令行参数。

## 启动

```bash
cd boot
pnpm install
pnpm server
```

## 配置

`boot/server/config.json`：

```json
{
  "listen": { "host": "0.0.0.0", "port": 8080 },
  "publicUrl": "http://192.168.110.42:8080",
  "adminToken": "change-me",
  "selfPackage": "app.tekit",
  "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
  "vpnPackages": ["com.iflytek.mdmstore", "com.iflytek.mdmservice"],
  "mitm": {
    "certs": [{ "hostPattern": "*.changyan.com", "pemFile": "../certs/iflytek.pem" }]
  },
  "dataDir": "./data",
  "apps": [
    {
      "apk": "../apps/tekit.apk",
      "package": "app.tekit",
      "appId": 1922656,
      "name": "tekit",
      "rating": 5
    }
  ]
}
```

- `listen`：HTTP 监听地址与端口。
- `publicUrl`：设备访问 server 的外部地址；TLS 由前置反代处理，server 本身只说 HTTP。
- `adminToken`：admin API 的 Bearer token。
- `selfPackage`：tekit 包名。
- `download`：MDM 数据库里 APK 下载地址的前缀；外部 boot network 按 `scheme://host<pathPrefix><md5>.apk` 提供 APK。
- `vpnPackages`：App 默认接入 VPN 的 MDM 包。
- `mitm.certs`：App VPN 的 HTTPS 拦截证书。`pemFile` 相对 `config.json`，PEM 包含证书链与 PKCS#8 私钥；server 启动时读入并作为 `pem` 下发。外部 boot network 的证书由它自己配置。
- `dataDir`：数据目录，相对 `config.json`。
- `apps`：启动时导入的 APK 列表；server 计算 `versionCode`、`versionName`、`size`、`md5`、`signature`，`appId`/`name`/`package`/`rating` 来自配置。已存在的版本不重复导入。

## 数据布局

```
dataDir/
  catalog.json
  devices/<serial>.json
  apps/<package>/<versionCode>.apk
```

写入使用临时文件 + rename。设备记录含 token 与可选的设备配置覆盖。

## API

鉴权：设备 `Authorization: Bearer <device token>`，admin `Authorization: Bearer <adminToken>`。

| 方法 | 路径 | 请求 | 响应 |
| --- | --- | --- | --- |
| GET | `/api/v1/health` | – | `{"version":1}` |
| POST | `/api/v1/devices` | `RegisterDeviceParams{serial,model,manufacturer,sdkInt}` | `DeviceRegistration{serial,token,serverUrl}` |
| GET | `/api/v1/devices/{serial}/bootstrap` | – | `BootstrapPayload{config,selfApp}` |
| GET | `/api/v1/devices/{serial}/config` | – | `DeviceConfig` |
| GET | `/api/v1/catalog` | – | `Catalog{apps:[CatalogApp]}` |
| GET | `/api/v1/catalog/{packageName}/apk` | – | APK 字节 |
| GET | `/api/v1/admin/apps` | – | `Catalog` |
| PUT | `/api/v1/admin/apps/{pkg}/{versionCode}/{versionName}?appId=&name=&rating=&signature=` | body 为 APK | `CatalogApp` |
| DELETE | `/api/v1/admin/apps/{pkg}` | – | `{"removed":true}` |
| GET | `/api/v1/admin/devices` | – | `{"devices":[...]}` |
| PUT | `/api/v1/admin/devices/{serial}/config` | `DeviceConfig` | 保存后的 `DeviceConfig` |
| DELETE | `/api/v1/admin/devices/{serial}` | – | `{"removed":true}` |

- 注册幂等：已存在的 SN 返回原 token。
- `BootstrapPayload{config, selfApp}`：`config` 是 App 后续直接使用的 `DeviceConfig`；`selfApp` 是 `selfPackage` 最新版本的 `MdmApp`（`downloadUrl` 按 `download` 拼好）。外部 boot network 的配置不在 server 里。
- `DeviceConfig{serverUrl, token, selfPackage, download, mitm, vpnPackages}`：App 持久化后直接访问 server、启动 VPN MITM。
- JSON 严格解码：未知字段、缺失字段、类型错误都返回 400；错误体是 `{"error","message"}`。

## 部署

server 只监听 HTTP；公网部署时放在 TLS 反代后面，并把 `publicUrl` 写成反代外部地址。`adminToken` 与证书私钥只放在不进 git 的 `config.json` / `certs/` 中。
