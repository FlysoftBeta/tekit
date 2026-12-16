# OEM / Android primitives

这组文档记录平台与 OEM 侧的能力边界：每个 primitive 能做什么、最小调用形状、权限与
SELinux/uid 限制、OEM 数据格式和已知坑。它不是 tekit 的架构或契约文档：进程划分、RPC 契约、
状态文件、安装/更新与发布决策以 [architecture.md](../architecture.md)、
[contracts.md](../contracts.md) 和 [bootstrap.md](../bootstrap.md) 为准。

## 调用者身份

正文用 uid、调用者包名与 SELinux 域标明调用者；权限和 SELinux 行为由这两者共同决定：

| 身份 | uid | 典型包名 / 域 |
| --- | --- | --- |
| system appId | 1000 | framework 包 `android`；工程模式页面启动的进程在 `sprd_engineermode_app` 域 |
| shell | 2000 | `com.android.shell`；`shell` 域 |
| 普通 App | 应用 uid | 自己的包名；`untrusted_app` 域；跨用户为 `userId * 100000 + appId` |

跨用户接口的 `userId` 是目标用户参数，与调用者 uid 是两个维度。

工程模式页面/进程是 SPRD 的 `com.sprd.engineermode`（uid 1000、`sprd_engineermode_app` 域），
是平台 vendor 进程。

## primitives

| 文件 | 能力 |
| --- | --- |
| [01-provider.md](01-provider.md) | 通过 `getContentProviderExternal` 打开并调用外部 ContentProvider（9/10/12+ 的各签名、settings、`openAssetFile`） |
| [02-mdmservice.md](02-mdmservice.md) | `com.iflytek.mdmservice` 的 `APP_INFO` 列与 CRUD、`HELPER_POLICY` 行与写入形状 |
| [03-install.md](03-install.md) | 包安装与卸载：元数据、白名单、PackageInstaller session、回执、卸载，uid/session 归属 |
| [04-api-server.md](04-api-server.md) | OEM MDM API：鉴权头与表单签名、登录态、应用列表接口、响应解码 |
| [05-state.md](05-state.md) | 设备状态：settings、AppOps、组件开关、列表格式、异步生效、常驻应用 |
| [06-engineer-mode.md](06-engineer-mode.md) | SPRD 工程模式：页面结构与节点、argv runner、遮罩、UiAutomation、完成信号 |
| [07-hidden-api.md](07-hidden-api.md) | hidden API 桩与反射、用户/managed profile、显示密度 |
| [08-rules.md](08-rules.md) | OEM MDM 接口、响应数据资产与外部输入约束 |
| [09-system-context.md](09-system-context.md) | 无 ProcessRecord 的 system Context：创建、`am start`、能力与限制 |
| [10-bridge.md](10-bridge.md) | Binder 桥：导出 provider、反向 attach、AIDL 与 fd 规则、跨用户约束 |
| [11-rewriter.md](11-rewriter.md) | 本地 rewriter 的协议/TLS 平台约束、连接来源 uid 查询 |
| [12-acl.md](12-acl.md) | `sprd_engineermode_app` 的 SELinux 边界、CLI、跨域 binder/fd/文件通信 |

## 附带资产

- `rules/*.json`：五份 OEM 策略响应参考体与三份成功响应参考体，由 [08-rules.md](08-rules.md#85-响应数据资产)
  使用。响应数据是 primitive 的一部分，可以据此重建 rewriter 行为。
- `acl/policy-c6`、`acl/policy-c8`：两份 vendor 层参考策略，配合 [12-acl.md](12-acl.md#127-核对) 的
  `sesearch`/`seinfo` 命令使用。它们是二进制策略文件，原样拷贝。

## 组织约定

1. 只写 primitive：接口/文件格式、列与键映射、调用形状、权限与 SELinux/uid 限制、OEM 坑；
   tekit 的业务状态机、默认值选择、UI 与契约不写进这里。
2. 推不出来的事实要写全：provider 的 URI/键/列、请求签名、响应字段、安装会话流程。
3. 代码片段最小、自包含，只演示平台调用形状；路径与包名用通用占位或平台/OEM 实际名称。
4. 有坑就给能直接抄的完整小实现，例如 `/proc/net` 解析、UiAutomation 连接。
5. 文案描述当前事实；相对链接必须可解析，代码围栏成对。
