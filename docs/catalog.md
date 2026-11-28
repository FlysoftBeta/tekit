# catalog

catalog 是独立的应用源服务，不是 tekit 安装服务器。它提供应用 manifest 和 APK，由 App 作为多个 catalog 之一使用。tekit APK 由 installer 发布包携带；catalog 只管理第三方应用。

## 配置

只读 `data/config/catalog.json`，不接受命令行参数：

```json
{
  "listen": { "host": "0.0.0.0", "port": 8080 },
  "publicUrl": "http://192.168.110.42:8080"
}
```

- `listen`：HTTP 监听地址与端口。
- `publicUrl`：生成绝对 `apkUrl` 时使用；应指向客户端可访问的 origin，可带部署前缀。
- 证书、VPN 包名、下载前缀等是编译进包的固定常量；tekit 安装版本由 installer 定义。

## 数据

```text
data/catalog/
  apps/<package>/*.apk
  apps/<package>/metadata.json   # 可选
```

- 每个目录名是 packageName。
- 每个 `*.apk` 是一个版本。
- `metadata.json` 可选，字段：`appId`、`name`、`rating`；显式 `name` 优先。
- 缺少 name 时从 APK 的 `AndroidManifest.xml` + `resources.arsc` 解析 `application android:label`；再次失败才使用包名。
- 缺少 metadata 时使用 appId 0、rating 5。
- APK 的 versionCode/versionName/size/md5/签名证书 MD5 从 APK 读取。
- catalog 启动时扫描目录到内存；不写数据库。

## manifest

```http
GET /api/v1/manifest
```

App 的 `AppConfig.catalogs` 每项是服务器根地址，必须以 `/` 结尾（例如 `http://192.168.1.2:8080/`）。
App 固定追加 `api/v1/manifest` 后请求，不识别完整 manifest 地址，也不做 URL 归一化；服务器根路径 `/`
不是 App 使用的接口。

响应：

```json
{
  "name": "tekit catalog",
  "apps": [
    {
      "appId": 0,
      "name": "示例应用",
      "packageName": "com.example.app",
      "versionCode": 102,
      "versionName": "1.0.2",
      "size": 1234567,
      "rating": 5,
      "signature": "<cert md5>",
      "md5": "<apk md5>",
      "iconUrl": null,
      "apkUrl": "http://192.168.110.42:8080/api/v1/catalog/com.example.app/apk",
      "source": "catalog"
    }
  ]
}
```

- `apkUrl` 是绝对 URL，由 `publicUrl` + APK 路由生成。
- `iconUrl` 当前为 null；字段已保留给后续图标支持。
- `source` 是 catalog 标识；App 不按来源判断更新或展示来源，只按 versionCode 取最高版本。
- 同一 package 只返回最高 versionCode。

## API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/` | 返回 404；App 不使用根路径，只请求 `/api/v1/manifest` |
| GET | `/api/v1/health` | `{"version":1}` |
| GET | `/api/v1/manifest` | 聚合 manifest |
| GET | `/api/v1/catalog` | 兼容旧接口；需要 device token，App 新版本不使用 |
| GET | `/api/v1/catalog/{packageName}/apk` | 公开 APK 下载，返回最高版本 |
| POST | `/api/v1/devices` | 迁移期遗留，installer/App 新版本不使用 |
| GET | `/api/v1/devices/{serial}/bootstrap` | 迁移期遗留，installer 新版本不使用 |
| GET | `/api/v1/devices/{serial}/config` | 迁移期遗留 |

新 App 只依赖 `/api/v1/manifest` 和 manifest 中的 `apkUrl`；这两个接口公开，不要求 device token。

旧 device/bootstrap 接口保留用于旧 App/旧 installer 迁移，后续版本删除；当前 App 与 installer 不使用它们。

## APK 下载

- `GET /api/v1/catalog/{packageName}/apk` 直接流式返回最高版本 APK。
- `Content-Type: application/vnd.android.package-archive`。
- 不存在 package 返回 404 `NOT_FOUND`。
- 文件名不存在返回 404。
- packageName 做路径安全校验。

## 构建与发布

```bash
node build.js boot
```

Vite 打包：

```text
boot/catalog/index.cjs
```

发布包中：

```text
boot/catalog/index.cjs
data/config.examples/catalog.json
data/catalog/apps/          # 空目录，管理员放第三方 APK
```

catalog 不包含 tekit APK。tekit 的设备载荷只在部署包内：

```text
data/installer/update.tar.zst   # tekit/current/ 四文件
```

## 与其他组件的边界

- installer：不访问 catalog。tekit 安装不依赖任何 catalog。
- App：把 catalog 服务器根地址写入 `AppConfig.catalogs`；可配置多个，也可以为空；App 追加 `api/v1/manifest` 请求。
- App 应用列表：所有 catalog（按包名取最高 versionCode）+ 本地导入 APK + App 自己维护的 `managedApps`；PackageManager 只查询 `managedApps` 里的包，不读 MDM 数据库。
- catalog 不参与 MDM 白名单、不签发设备 token、不管理设备。
- catalog 与 tekit 版本独立：可以换 catalog 而不换 tekit APK，反之亦然。

## 失败与诊断

- 404 时服务端打印 `METHOD path -> status`。
- manifest 为空是合法状态；App 仍会显示已安装的 tekit 托管应用与本地 APK。
- 启动时不要求存在 tekit APK；catalog 只管理第三方应用。
- APK 分析失败会导致启动失败并打印具体文件，避免运行期才发现坏 APK。
