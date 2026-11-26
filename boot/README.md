# boot

tekit 的 host 侧：三个独立 Node.js 项目，pnpm workspace 管理。发布包只需要目标机有 Node.js，不需要安装依赖。

```text
boot/
  catalog/     独立应用源：manifest + 第三方 APK
  network/     bootstrap 期间的 MDM 云端接口 mock / V7 拒绝 + TLS 私有状态/转发 API
  installer/   adb 首次部署：本地 APK、tekrootd/teksystemd、工程模式、bootstrap、状态
  scripts/     Vite、证书/ mock 数据注入、uiautomator helper 构建、测试入口
  vite.config.mjs
```

## 配置

三个模块只读 `data/config/<module>.json`，不接受命令行参数。未知字段一律报错。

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
  "listen": { "httpPort": null, "httpsPort": 443, "privatePort": 44752 },
  "mocks": {
    "teaManage": true,
    "userStrategy": true,
    "devStrategy": true,
    "wobSite": true,
    "appSite": true
  }
}
```

- `listen.httpPort` 默认 `null`（关闭明文监听）；`listen.httpsPort` 默认 `443`（MITM 监听）；`listen.privatePort` 默认 `44752`（TLS 私有 API）。三者为 `null` 表示关闭，至少保留一个。
- `mocks` 的五个布尔默认 `true`。对应五个固定 mock 端点（host 均为 `api.changyan.com`）：
  `getTeaManageData`、`getUserStrategyListV4`、`getDevStrategyListV4`、`getLatestWOBSiteListV6`、`getAppSiteV1`。
  关闭的端点不匹配内置路由，按未命中路由转发上游。
- 内置路由（与设备侧 App 网络模块一致）：4 个 MDM 空成功 + dcp 上传空成功 + 上述 5 个 mock；
  `POST /mdm/dev/queryApplicationByConditionV7` 一律 403，原始 form body 记录到
  `data/network/v7/<时间戳>-<随机>.form`（目录自动创建；写失败只记日志，不影响 403）。
- mock JSON 在构建时从仓库根 `mock/*.json` 生成 `network/src/mock.data.js`（gitignore，格式同 `cert.data.js`），运行时不需要 `mock/`。
- 私有 API（`listen.privatePort`，同一证书）：
  - `GET /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` → `{"network":"tekit","role":"boot","version":1}`，
    `Content-Type: application/json;charset=utf-8`。
  - `WS /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough`：客户端文本帧
    `{"id":N,"method","url","headers":[[k,v]],"bodyBase64"}`，host 原样请求源站后回
    `{"id":N,"status","headers":[[k,v]],"bodyBase64"}`。帧并发处理，支持 ping/pong/close。
    请求/响应均丢弃 hop-by-hop 头；错误以 `status: 502` 和同样的 id 返回。
- 未命中路由仍然直连上游（上游 DNS 用内置公共解析器，不读配置）。

### installer

```json
// data/config/installer.json
{
  "appConfig": {
    "catalogs": [],
    "download": { "scheme": "https", "host": "api.changyan.com", "pathPrefix": "/tekit/apk/" },
    "mocks": { "teaManage": true, "userStrategy": true, "devStrategy": true, "wobSite": true, "appSite": true }
  }
}
```

`appConfig` 会原样写进设备的 `state/bootstrap.json`（`protocol.BootstrapConfig` version 3，`appConfig` 为
`protocol.AppConfig`）。`catalogs` 可以为空（没有 catalog 也能安装）；`download`、`mitm`、`mocks` 可省略，
省略时 bootstrap 配置里就没有该字段。`mitm.certs` 是 bootstrap 网络校验的信任锚，需要时填入
`*.changyan.com` 的 PEM（示例不含证书内容）。installer 不需要 server 地址，也不下载 APK；只读发布包里的
`apk/tekit.apk`。

## 数据

```text
data/catalog/apps/<package>/*.apk   catalog 的第三方应用
data/config/                        运行时配置
data/network/v7/*.form              network 记录的 V7 form body
```

catalog 启动时扫描 `data/catalog/apps`；不写数据库。tekit APK 不在 catalog 数据里，只在发布包的 `apk/tekit.apk`。
installer 使用临时目录；设备端文件统一部署到 `/data/local/tmp/tekit`。network 的 mock 数据编译进 bundle。

## 设备端部署布局

```text
/data/local/tmp/tekit/                 0777
  current/     tekit.apk  tekrootd  teksystemd(脚本)  version.json   0755/0644
  staging/     incoming.tar.zst / next/...                            0777
  previous/    更新回滚用                                              0777
  state/       bootstrap.json  state.json  token  update.json          0777
  ui.jar  ui.xml  bootstrap.sh           installer 辅助，bootstrap 完成后清理
```

- `current/teksystemd` 由 installer 生成固定脚本：
  `exec /system/bin/app_process -Djava.class.path=/data/local/tmp/tekit/current/tekit.apk /system/bin --nice-name=teksystemd app.tekit.daemon.systemd.SystemdMain "$@"`
- `current/version.json` 为 `protocol.ReleaseManifest`；`state/bootstrap.json` 为 `protocol.BootstrapConfig`；
  `state/state.json` 为 `protocol.BootstrapStatus`；`state/token` 为 32 位 hex。
- installer 流程：wait-for-device → 设备信息 → 解析 APK（复用 `catalog/src/apk.js`）→ 建目录并清理
  旧散落 `tekit-*`/`current/*` → push current/state/bootstrap.sh/ui.jar → `am start` 工程模式并用
  `uiautomator runtest ui.jar -c app.tekit.bootstrap.BootstrapUi -e command "sh /data/local/tmp/tekit/bootstrap.sh"` →
  轮询 `state/state.json`；看到 `app_installed` 后 `am start -n app.tekit/.MainActivity`（一次），`complete` 后
  清理 `ui.jar`/`bootstrap.sh`/`ui.xml` 并退出，`failed` 带 detail 报错，1800s 超时。不重启设备、不轮询白名单、
  不启动 adb daemon、不注册 server。

## 构建发布

构建证书在 `develop/release/cert/iflytek.pem`，签名 keystore 与密码在 `develop/release/keystore*`；都不提交。
`boot/scripts/build.js` 依次生成 mock 数据、证书模块、uiautomator helper，再执行 Vite 打包。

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

不包含源码、证书私钥、keystore、`mock/`。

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

测试：`cd boot && node --test`（测试会自行生成 mock 数据；TLS 测试需要 openssl 生成临时自签证书，
没有时跳过）。`pnpm test` 额外要求 `develop/release/cert/iflytek.pem`。

## 边界

- catalog 只提供第三方应用 manifest 与 APK，不拥有 tekit APK，不参与 tekit 安装。
- installer 从发布包 `apk/tekit.apk` 部署 tekit，并从 APK assets 提取 `assets/tekrootd/<abi>/tekrootd`；
  没有 catalog 也能安装。
- network 只 mock/reject MDM 云端接口并提供 bootstrap 私有 API；不提供 APK，不依赖 catalog。
- 正式运行由 App 的整机 VPN + MITM 承担 MDM 代理与 APK 下载。
