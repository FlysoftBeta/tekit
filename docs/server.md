# server

server 管理设备与应用分发：设备按 SN 注册，下发设备配置、应用目录与 APK。boot installer 与 App 都直接访问它。APK 只由 server 拥有。

实现是 `boot/server`（Node.js，CommonJS，无第三方依赖）。发布时由 Vite 打成 `server/index.cjs`，目标机只需要 Node.js。

## 配置

只读 `data/config/server.json`（从当前目录或部署目录搜索），不接受命令行参数：

```json
{
  "listen": { "host": "0.0.0.0", "port": 8080 },
  "publicUrl": "http://192.168.110.42:8080"
}
```

- `listen`：HTTP 监听地址与端口。
- `publicUrl`：Android 访问 server 的默认地址；boot installer 可以用自己的 `publicUrl` 覆盖写入设备的 `DeviceConfig.serverUrl`。
- 其他所有内容编译进代码：cert（`develop/release/cert/iflytek.pem` 在构建时注入）、MDM 下载前缀、VPN 包名、self 包名、eng 本地 APK 地址。

启动时会检查 `data/server/apps/app.tekit/*.apk`；找不到 self APK 直接退出，并打印实际扫描目录，避免 installer 收到无信息的 404。

## 数据

```
data/server/
  apps/<package>/*.apk           server 拥有的 APK
```

server 启动时扫描 `apps`，把 APK 分析结果放在内存；不写 catalog.json、devices/ 或任何数据库。`app.tekit` 的 appId/name/rating 编译在代码里，APK 提供 versionCode/versionName/size/md5/signature；其他 package 没有 metadata 时使用包名作为 name、appId 0、rating 5。注册设备也只在内存里，server 重启后由 installer/App 重新注册。

## API

设备用 `Authorization: Bearer <device token>`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/health` | `{"version":1}` |
| POST | `/api/v1/devices` | `RegisterDeviceParams{serial,model,manufacturer,sdkInt}` → `DeviceRegistration{serial,token,serverUrl}` |
| GET | `/api/v1/devices/{serial}/bootstrap` | `BootstrapPayload{config,selfApp}` |
| GET | `/api/v1/devices/{serial}/config` | `DeviceConfig` |
| GET | `/api/v1/catalog` | `Catalog{apps:[CatalogApp]}` |
| GET | `/api/v1/catalog/{packageName}/apk` | APK 字节；installer/App 用 |

- 注册幂等：同一 SN 返回原 token。
- `selfApp.downloadUrl` 是 `http://127.0.0.1:18080/<md5>.apk`，供 bootstrap 期间 eng 本地服务使用。
- `config.download` 是正式运行时 always-on VPN 的下载前缀；`config.mitm.certs` 是编译进 server 的证书。
- 没有 admin API、没有 admin token。应用通过 `data/server/apps` 管理。
- JSON 严格解码，未知字段/缺失字段返回 400，错误体 `{"error","message"}`。
