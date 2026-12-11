# boot

tekit 的 host 侧：两个独立 Node.js 项目，pnpm workspace 管理。发布包只需要目标机有 Node.js，不需要安装依赖。

```text
boot/
  network/     bootstrap 期间的 MDM 云端接口 mock / V7 拒绝 + TLS 私有状态/转发 API
  installer/   adb 首次部署：解压 update 包、推送 tekrootd/teksystemd/APK、启动 tekadbd、写部署记录
  scripts/     Vite、证书/ mock 数据注入、测试入口
  vite.config.mjs
```

## 配置

两个模块只读 `data/config/<module>.json`，不接受命令行参数；network 的配置会做字段校验，
installer 的 `appConfig` 原样透传，只有设备上的 App 按 `protocol.AppConfig` 校验。

### network

```json
// data/config/network.json
{
  "listen": { "httpPort": null, "httpsPort": 443, "privatePort": 44752 },
  "mocks": {
    "sendMessage": true,
    "checkCode": true,
    "insertViolationRecord": true,
    "uploadViolation": true,
    "queryApplication": true,
    "teaManage": true,
    "userStrategy": true,
    "devStrategy": true,
    "wobSite": true,
    "appSite": true,
    "dcpUpload": true
  }
}
```

- `listen.httpPort` 默认 `null`（关闭明文监听）；`listen.httpsPort` 默认 `443`（MITM 监听）；`listen.privatePort` 默认 `44752`（TLS 私有 API）。三者为 `null` 表示关闭，至少保留一个。
- 内置路由（与设备侧 App 网络模块一致，`mocks` 里每个路由一个布尔，默认 `true`）：
  - `api.changyan.com`：`sendMessage`（`/mdm/sendMessageV3`）、`checkCode`（`/mdm/checkCodeV3`）、
    `insertViolationRecord`（`/mdm/dev/insertViolationRecord`）、`uploadViolation`（`/mdm/uploadViolationV4`）空成功；
    `queryApplication`（`/mdm/dev/queryApplicationByConditionV7`）回 403，不读取、不记录、不转发（boot network 无状态）；
    `teaManage`、`userStrategy`、`devStrategy`、`wobSite`、`appSite`（`getTeaManageData`、`getUserStrategyListV4`、
    `getDevStrategyListV4`、`getLatestWOBSiteListV6`、`getAppSiteV1`）返回 `mock/*.json`。
  - `dcp.changyan.com`：`dcpUpload`（`/dcp-upload/upload`）空成功。
  - 关闭的路由不匹配，按未命中路由转发上游。字段名与 App 的 `protocol.MockEndpoint` 路由一致。
- mock JSON 在构建时从仓库根 `mock/*.json` 生成 `network/src/mock.data.js`（gitignore，格式同 `cert.data.js`），运行时不需要 `mock/`。
- 私有 API（`listen.privatePort`，同一证书）：
  - `GET /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status` → `{"network":"tekit","role":"boot","version":1}`，
    `Content-Type: application/json;charset=utf-8`。
  - `WS /edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough`：客户端文本帧
    `{"id":N,"method","url","headers":[[k,v]],"bodyBase64"}`，host 原样请求源站后回
    `{"id":N,"status","headers":[[k,v]],"bodyBase64"}`。帧并发处理，支持 ping/pong/close。
    请求/响应均丢弃 hop-by-hop 头；错误以 `status: 502` 和同样的 id 返回。只转发到 `api.changyan.com`
    （`network/src/upstream.js` 的 `RELAY_HOSTS`），其他 host 一律 502。
- 未命中路由仍然直连上游（上游 DNS 用内置公共解析器，不读配置）。

### installer

```json
// data/config/installer.json
{
  "appConfig": {
    "localPolicy": { "teaManage": true, "userStrategy": true },
    "allowBluetooth": false,
    "alwaysRunApps": [],
    "logCollect": { "enabled": false, "keywords": [] },
    "findProcess": false
  }
}
```

`appConfig` 会原样写进部署记录种子 `state/deploy-seed.json` 的 `deploy` 段，由 tekadbd 采纳为 `state/deploy.json`（`protocol.DeployRecord` version 4，
`deploy.appConfig` 是 JSON 对象，tekadbd 与 teksystemd 不解析它）。App 首次启动时按 `protocol.AppConfig` 严格解码：
`blockTelemetry`、`useLocalPolicy`、`localPolicy`（`teaManage`、`userStrategy`、`devStrategy`、`wobSite`、`appSite`）、`usbDebugging`、`allowDocumentsUi`、`allowBluetooth`、`alwaysRunApps`、`logCollect`（`enabled`、`bootTrigger`、`keywords`、`presets`（`FORCE_STOP`、`CRASH`、`APP_START`、`PACKAGE_CHANGE`）、`postTriggerSeconds`、`retentionDays`，同样可只写其中几项）、`autoActivation`、`findProcess`、`blockVpnConsent` 都可省略，由 App 的编译默认值补齐；
解码失败时部署失败，installer 报告 App 给出的原因。下载地址（`https://api.changyan.com/tekit/apk/`）是编译进包的固定常量，不是配置项。MITM 证书编译进 App/daemon 包
（来自 `develop/release/cert/iflytek.pem`），不是配置项。installer 不需要 server 地址，也不下载
APK；只读 `<data>/installer/update.tar.zst`（tekit-update 格式，与 App 自更新包相同）。

## 数据

```text
data/config/                        运行时配置
data/installer/update.tar.zst       installer 的设备更新包
```

tekit APK 只存在于 `data/installer/update.tar.zst` 内。installer 使用临时目录；设备端文件统一部署到 `/data/local/tmp/tekit`。
network 的 mock 数据编译进 bundle，运行时不读 `data/`。

## 设备端部署布局

```text
/data/local/tmp/tekit/                 0777
  current/     tekit.apk  tekrootd  teksystemd(脚本)  version.json   0755/0644
  staging/     incoming.tar.zst / next/...                            0777
  previous/    更新回滚用                                              0777
  incoming/    设备上已有完整 release 时，installer 推送的新 release                   0755
  state/       deploy-seed.json  deploy.json  update.json  token  backup/  0777
```

- `teksystemd` 由 `tools/release/update-package.js` 生成并放进更新包，installer 原样推送，从自己所在的 release 目录
  （`current/` 或 `incoming/`）启动，第一个参数 `boot|daemon` 选择 entrypoint：

  ```sh
  #!/system/bin/sh
  release=${0%/*}
  main=app.tekit.daemon.daemon.TekdaemonMain
  [ "$1" = boot ] && { main=app.tekit.daemon.boot.TekbootMain; shift; }
  exec /system/bin/app_process -Djava.class.path="$release/tekit.apk" /system/bin --nice-name=teksystemd "$main" "$@"
  ```

- `current/version.json` 为 `protocol.ReleaseManifest`；`state/deploy.json` 为 `protocol.DeployRecord`
  （`deployId` 标识一次 installer 运行，`deploy.appConfig` 为 installer 配置，`deploy.release` 为期望的 release，
  `status.phase` 从 `starting` 推进到 `complete`/`failed`），由 tekadbd 持 `tekdeploy` 锁从种子采纳，installer 不写；
  `state/token` 为 32 位 hex，installer 只在设备没有合法 token 时写入。
- installer 流程：wait-for-device → 设备信息 → 解压并校验 `<data>/installer/update.tar.zst`（严格四文件、
  version.json、APK md5、teksystemd 脚本、rootd ELF 架构与设备 ABI 匹配）→ 建目录（已有
  `deploy.json` 先备份到 `state/backup/installer-<ts>/`）→ 每个文件先 `rm -f` 再 push 四文件（设备没有 release 或 release 不完整时到
  `current/`，否则到新建的 `incoming/`，由新 release 自己的 tekboot 持实例后与 `current/` 交换）、缺失时的 `state/token`、
  `state/deploy-seed.json`（phase=starting，带 `deployId`）→ `adb shell` 用推送上来的 APK 以 `app_process` 启动 tekadbd →
  每 1s 轮询 `state/deploy.json`（只认本次 `deployId`）：`launching/booting/network_checked/mdm_written/installing/app_installed` 继续，
  `complete` 退出，`failed` 带 detail 报错，1800s 超时。

## 构建发布

构建证书在 `develop/release/cert/iflytek.pem`，签名 keystore 与密码在 `develop/release/keystore*`；都不提交。
`boot/scripts/build.js` 依次生成 mock 数据、证书模块，再执行 Vite 打包。

```bash
node build.js android    # APK（native 二进制在更新包中）
node build.js boot       # network/installer bundle
node build.js update     # develop/release/out/tekit-update.tar.zst
node build.js package    # tekit-update.tar.zst + develop/release/out/tekit.tar.zst
node build.js all
```

发布包：

```text
tekit/
  boot/network/index.cjs
  boot/installer/index.cjs
  data/installer/update.tar.zst
  data/config.examples/*.json
```

不包含源码、证书私钥、keystore、`mock/`、散装 APK 或 native 二进制。host 包内嵌的
`data/installer/update.tar.zst` 与独立发布的 `tekit-update.tar.zst` 是同一个文件。

## 运行

从 Gitee 下载的是分卷，先按序合并：`cat tekit.tar.zst.0* > tekit.tar.zst`。

```bash
mkdir -p /opt/tekit
tar --zstd -xf develop/release/out/tekit.tar.zst -C /opt/tekit --strip-components=1
mkdir -p /opt/tekit/data/config
cp /opt/tekit/data/config.examples/network.json /opt/tekit/data/config/network.json
cp /opt/tekit/data/config.examples/installer.json /opt/tekit/data/config/installer.json

cd /opt/tekit
node boot/network/index.cjs
node boot/installer/index.cjs
```

测试：`cd boot && node --test`（会先生成 mock 数据与证书模块，因此需要 `develop/release/cert/iflytek.pem`；
TLS 测试还需要 openssl 生成临时自签证书，没有时跳过）。

## 边界

- installer 从 `<data>/installer/update.tar.zst` 部署 tekit 的四个文件。
- network 只 mock/reject MDM 云端接口并提供无状态的 bootstrap 私有 API；不提供 APK。
- 正式运行由 App 的整机 VPN + MITM 承担 MDM 代理。
