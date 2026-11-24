# boot

tekit 的 host 侧：三个独立 Node.js 项目，pnpm workspace 管理。发布包只需要目标机有 Node.js，不需要安装依赖。

```text
boot/
  catalog/     独立应用源：manifest + 第三方 APK
  network/     bootstrap 期间的 MDM 云端接口 mock/reject
  installer/   adb 首次部署：本地 tekit APK、工程模式、bootstrap、状态
  scripts/     Vite、证书注入、uiautomator helper 构建
  vite.config.mjs
```

## 配置

三个模块只读 `data/config/<module>.json`，不接受命令行参数。

### catalog

```json
// data/config/catalog.json
{
  "listen": { "host": "0.0.0.0", "port": 8080 },
  "publicUrl": "http://192.168.110.42:8080"
}
```

### network

```json
// data/config/network.json
{
  "listen": { "httpPort": 80, "httpsPort": 443 }
}
```

### installer

```json
// data/config/installer.json
{
  "appConfig": {
    "catalogs": ["http://192.168.110.42:8080/api/v1/manifest"]
  }
}
```

`appConfig` 的 `download` 和 `mitm` 可省略，App 使用编译默认值。installer 不需要 server 地址，也不再下载 APK。

## 数据

```text
data/catalog/apps/<package>/*.apk   catalog 的第三方应用
data/config/                        运行时配置
```

catalog 启动时扫描 `data/catalog/apps`；不写数据库。tekit APK 不在 catalog 数据里，只在发布包的 `apk/tekit.apk`。

network 不使用 data。installer 使用临时目录；设备端文件统一部署到 `/data/local/tmp/tekit`。

## 构建发布

构建证书在 `develop/release/cert/iflytek.pem`，签名 keystore 与密码在 `develop/release/keystore*`；都不提交。

```bash
node build.js android    # APK
node build.js boot       # catalog/network/installer bundle + uiautomator jar
node build.js package    # develop/release/out/tekit.tar.zst
node build.js all
```

installer 的 uiautomator helper 需要 JDK + Android SDK，构建时编译并打进 installer bundle。

发布包：

```text
tekit/
  apk/tekit.apk
  boot/catalog/index.cjs
  boot/network/index.cjs
  boot/installer/index.cjs
  boot/installer/tekit-uiautomator.jar
  data/config.examples/*.json
  data/catalog/apps/
```

不包含源码、证书私钥、keystore。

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

- catalog 只提供第三方应用 manifest 与 APK，不拥有 tekit APK，不参与 tekit 安装。
- installer 从发布包 `apk/tekit.apk` 部署 tekit；没有 catalog 也能安装。
- network 只 mock/reject MDM 云端接口；不提供 APK，不依赖 catalog。
- bootstrap 期间 eng 在 loopback 上提供 APK；installer 完成后不再依赖远程服务。
- 正式运行由 App 的整机 VPN + MITM 承担 MDM 代理与 APK 下载。
