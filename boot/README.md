# boot

tekit 的 boot 侧：三个独立 Node.js 项目，pnpm workspace 管理。最终发布是一个 `tar.zst`，目标机只需要 Node.js，不需要安装依赖。

```
boot/
  server/      设备注册、DeviceConfig、应用目录、APK 分发（APK 只在 server 数据里）
  network/     外部 boot network：只 mock/reject MDM 云端接口，不提供 APK
  installer/   adb 首次安装：注册设备、从 server 拉 APK、推送并启动 eng
  scripts/     构建、证书注入、打包
  vite.config.mjs

data/
  config/      三个模块的配置
  server/      server 的 APK、设备与 catalog 数据
  cert/        构建时读入的证书（不提交）
```

`boot/` 与 `data/` 分离；发布包只包含 `boot` 的构建产物，不包含 `data`。

## 配置

三个模块都只读 `data/config/<module>.json`，不接受命令行参数：

```json
// data/config/server.json
{"listen":{"host":"0.0.0.0","port":8080},"publicUrl":"http://192.168.110.42:8080"}
```

```json
// data/config/network.json
{"listen":{"httpPort":80,"httpsPort":443}}
```

```json
// data/config/installer.json
{"server":"http://192.168.110.42:8080"}
```

配置只包含 listen 与模块间地址。证书、MDM 路由、下载前缀、VPN 包名、eng 本地 APK 端口都编译进代码。

## 数据

server 的数据在 `data/server`：

```
data/server/
  apps/<package>/metadata.json   {"appId":1922656,"name":"tekit","rating":5}
  apps/<package>/*.apk           server 拥有的 APK
  devices/<serial>.json          注册设备
  catalog.json                   启动扫描得到的快照
```

network 不使用 data。installer 只用临时目录。

## 构建发布

构建机需要 Node.js、pnpm、`tar`（支持 zstd）。证书放在 `data/cert/iflytek.pem`。

```bash
cd boot
pnpm install
pnpm build
```

输出：

```
boot/release/tekit-boot.tar.zst
```

发布包内容只有 `server/index.cjs`、`network/index.cjs`、`installer/index.cjs`、chunks、README 与 package.json。依赖已经由 Vite 打进 bundle；目标机不需要 `pnpm install`。

## 运行

把发布包解压到部署目录，并在其旁边放 `data/`：

```bash
mkdir -p /opt/tekit/boot
tar --zstd -xf tekit-boot.tar.zst -C /opt/tekit/boot
mkdir -p /opt/tekit/data/config /opt/tekit/data/server/apps/app.tekit
# 写 data/config/*.json，把 APK 与 metadata.json 放进 data/server/apps/app.tekit/

cd /opt/tekit
node boot/server/index.cjs
node boot/network/index.cjs
node boot/installer/index.cjs
```

## 边界

- server 是唯一拥有 APK 的模块；installer 注册设备后从 server 的 catalog 下载 APK，再推给设备。
- network 只过滤 MDM 云端接口；不提供 APK，不依赖 server。
- bootstrap 期间 eng 在 loopback 上监听推送进来的 APK，MDM 记录指向本地；installer 完成后 eng 不再依赖 server。
- 正式运行时 always-on VPN 承担 eng-network 与 network 的职责。
