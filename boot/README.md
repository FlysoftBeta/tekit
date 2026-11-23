# boot

tekit 的 boot 侧：三个独立 Node.js 项目，pnpm workspace 管理。最终发布是一个 `tar.zst`，目标机只需要 Node.js，不需要安装依赖。

```
boot/
  server/      设备注册、DeviceConfig、应用目录、APK 分发（APK 只在 server 数据里）
  network/     外部 boot network：只 mock/reject MDM 云端接口，不提供 APK
  installer/   adb 首次安装：注册设备、从 server 拉 APK、推送并启动 eng
  scripts/     Vite 构建与证书注入
  vite.config.mjs

data/
  config/      三个模块的运行时配置
  server/      server 的 APK

develop/release/
  cert/        构建时读入的私有 TLS 证书（不提交）
  keystore/    Android 签名 keystore 与 keystore.properties（不提交）
  out/         构建产物（不提交）
```

## 配置

三个模块都只读 `data/config/<module>.json`，不接受命令行参数：

```json
// data/config/catalog.json
{"listen":{"host":"0.0.0.0","port":8080},"publicUrl":"http://192.168.110.42:8080"}
```

```json
// data/config/network.json
{"listen":{"httpPort":80,"httpsPort":443}}
```

```json
// data/config/installer.json
{"catalog":"http://192.168.110.42:8080","publicUrl":"https://tekit.example.com"}
```

`installer.server` 是 installer 控制面地址；`installer.publicUrl` 是写入设备的 `DeviceConfig.serverUrl`，两者可以不同。配置只包含 listen、模块间地址与设备公开地址；证书、MDM 路由、下载前缀、VPN 包名、eng 本地 APK 端口都编译进代码。

## 数据

server 的数据在 `data/catalog`：

```
data/catalog/
  apps/<package>/*.apk           server 拥有的 APK
```

server 启动时把 apps 下的 APK 扫描进内存；不写 catalog.json、devices/ 或任何数据库。`app.tekit` 的 appId/name/rating 编译在 server 里，APK 本身提供版本、签名和 md5。

network 不使用 data。installer 只用临时目录。

## 构建发布

构建证书放在 `develop/release/cert/iflytek.pem`，签名 keystore 与密码在 `develop/release/keystore*`；都不提交。

项目根目录提供全局构建脚本：

```bash
cd ..
node build.js all        # Android APK + boot bundles + develop/release/out/tekit.tar.zst
node build.js android    # 只构建 APK
node build.js boot       # 只构建 boot bundles 到 boot/release
node build.js package    # 用现有产物打包
```

也可以 `pnpm build` 只构建 boot 侧；产物为 `boot/release`，全局打包再读它。

最终产物：

```
develop/release/out/tekit.tar.zst
```

包含 `tekit/boot`（三个 Node 模块的 Vite bundle）、`tekit/data/catalog/apps/app.tekit/1.apk`、`tekit/data/config.examples/*.json` 与说明文档。目标机只需要 Node.js，不需要安装依赖；运行时配置从示例复制到 `data/config`。

## 运行

```bash
mkdir -p /opt/tekit
tar --zstd -xf develop/release/out/tekit.tar.zst -C /opt/tekit --strip-components=1
mkdir -p /opt/tekit/data/config
cp /opt/tekit/data/config.examples/catalog.json /opt/tekit/data/config/catalog.json
cp /opt/tekit/data/config.examples/network.json /opt/tekit/data/config/network.json
cp /opt/tekit/data/config.examples/installer.json /opt/tekit/data/config/installer.json

cd /opt/tekit
node boot/catalog/index.cjs
node boot/network/index.cjs
node boot/installer/index.cjs
```

## 边界

- server 是唯一拥有 APK 的模块；installer 注册设备后从 server 的 catalog 下载 APK，再推给设备。
- network 只过滤 MDM 云端接口；不提供 APK，不依赖 server。
- bootstrap 期间 eng 在 loopback 上监听推送进来的 APK，MDM 记录指向本地；installer 完成后 eng 不再依赖 server。
- 正式运行时 always-on VPN 承担 eng-network 与 network 的职责。
