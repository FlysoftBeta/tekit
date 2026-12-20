# Rewriter 运行时

Primary (Managed Profile) 的 VPN Core 启动一个设备侧 Rewriter，按 OEM API 的 host 和 path 选择本地响应、源站转发或响应改写。TLS 与响应格式的参考材料见 [Rewriter Primitive](../primitives/11-rewriter.md)，VPN 侧入口见 [VPN 运行时](vpn-runtime.md)。Core 为自身 TUN 和跨资料会话挂载的 `companion-tun` 使用同一组 Rewriter 路由。

## 设备侧监听与路由

`TekitVpnService` 为每次 Core 启动创建规则表和 `RewriterServer`。设备侧选择 `RewriterMode.CONNECT`，使用 APK 内编译的 `BuildConfig.DEFAULT_REWRITER_PEM` 和默认上游客户端。服务先在 IPv4 loopback 申请临时端口，再尝试在 `::1` 监听同一端口，IPv6 绑定失败时可使用 IPv4。服务结束时关闭监听和客户端连接。

CONNECT 使用请求中的 authority 作为目标。Server 还提供 `RewriterMode.TRANSPARENT`，按 ClientHello SNI 或 HTTP Host 获取目标。TLS 连接由服务端模式的 `SSLSocket` 接入，按 SNI 选择首个匹配的证书，无匹配时选择默认条目，平台支持时通过 ALPN 声明 `http/1.1`。同一监听也处理明文 HTTP。

`MihomoRules.render` 读取 `Rules.hostPatterns`，生成 `DOMAIN`、`DOMAIN-SUFFIX` 或 `DOMAIN-WILDCARD` 规则，由原生配置合并追加目标 `tekit-rewriter`。服务启动时将端口和规则传入 `CoreOverrides`。`VpnState.Running` 发布控制器地址、控制器密钥和 Rewriter 端口。

`RuleTable.match(host, target)` 依表中顺序选择首条启用的匹配项。Host glob 忽略大小写，path glob 区分大小写，匹配时去掉查询部分。没有匹配项时流式转发给源站。

| 操作 | 响应 |
| --- | --- |
| `Mock` | 返回规则提供的固定状态、类型与响应体 |
| `Reject` | 返回 `403 Forbidden` |
| `Handler` | 返回处理器生成的响应，返回空值时转发，抛出异常时记录日志并返回 `500` |
| `Rewrite` | 读取源站响应并尝试改写，处理器返回空值或抛出异常时保留源站响应 |
| `Passthrough` | 流式转发源站响应 |

带 `Upgrade` 的请求返回 `502`。上游客户端移除逐跳头，禁用重定向、代理和连接重试，网络拦截器将源站的 `421`、`503` 映射为 `500`。建立或执行上游请求出错时返回 `502`。

## 策略与接口

`RewriterPolicy` 由 `blockTelemetry`、`useLocalPolicy`、`localPolicy`、`hiddenPackages` 和 `localAdmin` 组成。VPN 服务在请求处理中从 `VpnStateSource.current()` 读取 App 发布的 `VpnConfig`，再合入当前窗口状态。规则表在匹配时读取开关，隐藏集合在处理响应时读取。`findProcess` 由 mihomo 使用。

| Host | Path | 响应与条件 |
| --- | --- | --- |
| `api.changyan.com` | `/mdm/teaManage/getTeaManageData` | `useLocalPolicy` 与 `localPolicy.teaManage` 启用时返回 `teamanage.json` |
| `api.changyan.com` | `/mdm/getUserStrategyListV4` | `useLocalPolicy` 与 `localPolicy.userStrategy` 启用时返回 `user.json` |
| `api.changyan.com` | `/mdm/getDevStrategyListV4` | `useLocalPolicy` 与 `localPolicy.devStrategy` 启用时返回 `dev.json` |
| `api.changyan.com` | `/mdm/site/getLatestWOBSiteListV6` | `useLocalPolicy` 与 `localPolicy.wobSite` 启用时返回 `wob.json` |
| `api.changyan.com` | `/mdm/site/getAppSiteV1` | `useLocalPolicy` 与 `localPolicy.appSite` 启用时返回 `appsite.json` |
| `api.changyan.com` | `/mdm/checkCodeV3`、`/mdm/sendMessageV3` | `localAdmin` 窗口内返回 MDM 成功响应，`checkCodeV3` 调用 `onCheckServed` |
| `api.changyan.com` | `/mdm/dev/insertViolationRecord`、`/mdm/uploadViolationV4` | `blockTelemetry` 启用时返回 MDM 成功响应 |
| `dcp.changyan.com` | `/dcp-upload/upload` | `blockTelemetry` 启用时返回 DCP 成功响应 |
| `csmp.changyan.cn` | `/admin/v3/log/upload` | `blockTelemetry` 启用时返回 CSMP 成功响应 |
| `api.changyan.com` | `/mdm/dev/queryApplicationByConditionV7` | 固定返回 `403 Forbidden` |
| `api.changyan.com` | `/mdm/loginWayV3` | 响应满足改写条件时设置 `data.isMessageLogin = 1` |
| `api.changyan.com` | `/mdm/getHidingApps` | 响应满足改写条件时合并包名，使用 `HidingStyle.API` |
| `xktptapi.changyan.com` | `/mdm/getHidingApps`、`/smdm/getHidingApps` | 响应满足改写条件时合并包名，使用 `HidingStyle.XKTPTAPI` |

设备侧 `AndroidMockAssets` 在构造时从 APK 的 `mock/` 读取 `Rules.assetNames` 所列资源，缺失时 Core 启动失败。规则的固定响应在 [Rules.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/Rules.kt) 定义，平台参考数据见 [Rewriter Primitive](../primitives/11-rewriter.md) 和 [策略资源](../primitives/rules)。

本地管理员窗口属于进程状态，时长 5 分钟。Primary 的设备页在通过 Daemon 的 `system.startActivity` 打开 OEM 管理员登录页前激活窗口。`checkCodeV3` 处理器调用 `onCheckServed` 时终止窗口并取消计时。服务停止也会关闭窗口。再次激活或关闭窗口会使较早的定时回调失效。

## 响应改写边界

服务端最多缓冲 4 MiB 源站响应以尝试改写。超过上限时，先写出已读取的前缀，再继续流式输出。JSON 改写要求 POST 请求的源站响应为 HTTP 200，响应体非空，编码为 identity 或 gzip，且解码后不超过 4 MiB、JSON 根为对象。已改写响应会移除原先的 `Content-Encoding` 和 `Content-Length`，缺少内容类型时补入 `application/json;charset=utf-8`。内容条件不满足时保留源站响应，解析错误记录为 `UnexpectedOriginResponse`。

### 应用隐藏列表

`HidingRewrite` 读取 `data` 数组。存在 `status` 时要求值为 `"200"`。它选择数值 `level` 最高的一组，将当前包名集合合入该组的 `appHide`。该集合包含 `app.tekit` 和策略中的包名，去掉前后空白、空项及重复项。已有包名对应的 `hidingFlag` 被设为 `1`。新条目使用 `packageName`、空的 `appName` 和 `hidingFlag: 1`。空 `data` 数组生成 `level` 为 `0` 的一组。

`HidingStyle.API` 为新增条目写入 `com.iflytek.edu.mdm.model.AppHide`，为新组写入 `com.iflytek.edu.mdm.model.AppHideModel`。在 `HidingStyle.XKTPTAPI` 中，这两个新增对象省略 `class` 字段。没有可选数值级别或合并结果无变化时保留源站响应。

### 登录方式响应

`LoginWayRewrite` 按 `data` 的类型处理响应。缺失或为空值时创建带 `isMessageLogin: 1` 的对象，已有对象时保留其余字段并设置该字段，其他类型保留源站响应。判定使用 HTTP 状态与 `data` 结构。

## 主机侧 Boot 网络

主机 Boot Rewriter 是独立的 Node.js 进程，配置、监听器及私有协议见 [Boot README](../../boot/README.md)。它与设备侧部署使用同一打包 PEM，App 和主机通过共享的端点约定访问 Boot 网络的私有状态及 V7 passthrough。设备侧监听器处理前述 OEM API 路由，私有 Boot API 由主机侧监听器处理。

`BootNetworkRelay.available()` checks the boot host's private status endpoint over TLS with the pinned certificate. When available, the relay forwards the signed V7 request. Otherwise `ApiClient` contacts the origin and attempts one relay request on a matching Boot Network denial (HTTP 403). Direct responses are limited to 4 MiB, relay frames to 32 MiB and decompressed data to 16 MiB. [Build inputs](release.md)

## 升级注意事项

- 已有路由的策略开关按请求生效。新增 host 要随 Core 重新启动生成域名规则。手动重载 profile 和第二路 TUN 变更沿用服务启动时的 `rewriterRules`。第二路 TUN 变更使用当前已加载的 profile。
- OEM 接口变化时分别核对设备和主机端规则表。设备的资源名以 `Rules.assetNames` 为准，主机使用自身生成的响应体。
- 隐藏列表升级须核对 `level` 的数值格式、`appHide` 的合并语义，以及两个 API 风格的新增对象结构。
- 调整响应改写时须维持压缩体与解压体的上限及超限后的流式响应。新增本地登录入口须让窗口在 OEM Activity 启动时生效，并在最后一次窗口内请求后结束。

## 代码路径

| 路径 | 职责 |
| --- | --- |
| [RewriterServer.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/RewriterServer.kt)、[Tls.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/Tls.kt) | CONNECT、透明接入、TLS 和上游生命周期 |
| [Relay.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/Relay.kt)、[Http.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/Http.kt)、[Glob.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/Glob.kt) | 请求转换、HTTP 边界、glob 匹配 |
| [Rules.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/Rules.kt)、[RuleTable.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/RuleTable.kt)、[RewriterPolicy.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/RewriterPolicy.kt) | 规则、匹配与策略 |
| [JsonBodyRewrite.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/JsonBodyRewrite.kt)、[HidingRewrite.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/HidingRewrite.kt)、[LoginWayRewrite.kt](../../rewriter/src/main/kotlin/app/tekit/rewriter/rules/LoginWayRewrite.kt) | 响应解码与改写 |
| [AndroidMockAssets.kt](../../vpn/src/main/kotlin/app/tekit/vpn/AndroidMockAssets.kt)、[MihomoRules.kt](../../vpn/src/main/kotlin/app/tekit/vpn/MihomoRules.kt)、[LocalAdminController.kt](../../vpn/src/main/kotlin/app/tekit/vpn/LocalAdminController.kt) | APK 资源、域名规则和本地窗口 |
| [BootNetworkRelay.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/BootNetworkRelay.kt) · [ApiClient.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/ApiClient.kt) | Boot Network availability, relay and OEM request client |
