# OEM / Android primitives

这里查找 Android 与 OEM 接口的调用形状、调用者身份、数据格式和平台限制。
产品如何组合这些接口见 [构想、架构与实现](../README.md)。

## 调用者身份

调用者由 UID、包名和 SELinux 域共同标识。权限与域约束随调用者身份和所在用户而定。

| 身份 | UID | 典型包名与 SELinux 域 |
| --- | --- | --- |
| Android framework | 1000 | `android`，域按进程区分 |
| SPRD 工程模式 | 1000 | `com.sprd.engineermode`，`sprd_engineermode_app` 域 |
| shell | 2000 | `com.android.shell`，`shell` 域 |
| 普通 App | `userId * 100000 + appId` | 自己的包名，常见域为 `untrusted_app` |

跨用户接口的 `userId` 参数标明目标用户。调用者 UID 标明发起调用的进程身份。

## primitives

| 领域 | 接口 | 查阅内容 |
| --- | --- | --- |
| OEM 数据 | [01 Provider](01-provider.md) | 外部 ContentProvider、Android 9/10/12+ 调用签名、settings 与 `openAssetFile` |
| OEM 数据 | [02 MDM 服务](02-mdmservice.md) | `APP_INFO` 的读写列和 `HELPER_POLICY` 协议 |
| OEM 数据 | [04 MDM 鉴权 API](04-api-server.md) | 鉴权头、表单签名、登录态与应用列表 |
| OEM 数据 | [08 MDM 响应](08-rules.md) | 主机和接口路径、字段、固定响应与策略样本 |
| 设备和软件包 | [03 安装与卸载](03-install.md) | 元数据、安装白名单、PackageInstaller 会话、回执与身份 |
| 设备和软件包 | [05 设备状态](05-state.md) | settings、AppOps、组件、列表格式及生效时机 |
| 设备和软件包 | [07 隐藏 API](07-hidden-api.md) | 桩与反射、用户、工作资料和显示密度 |
| 平台进程 | [06 工程模式](06-engineer-mode.md) | 页面节点、argv runner、遮罩、UiAutomation 和完成信号 |
| 平台进程 | [09 System Context](09-system-context.md) | 无 ProcessRecord 的 system Context、`IActivityManager.startActivityAsUser` 与权限边界 |
| 平台进程 | [10 Binder 桥](10-bridge.md) | 导出 Provider、反向 attach、AIDL、fd 与跨用户限制 |
| 平台进程 | [12 SELinux](12-acl.md) | `sprd_engineermode_app` 的 CLI、跨域 Binder、fd 和文件约束 |
| 网络 | [11 Rewriter](11-rewriter.md) | HTTP/TLS 平台限制与连接 UID 查询 |

## 附带资产

- `rules/*.json` 包含五份 OEM 策略响应与三份成功响应。完整响应体随本目录保存，接口对应关系见 [响应数据资产](08-rules.md#85-响应数据资产)。
- `acl/policy-c6` 和 `acl/policy-c8` 是 vendor 二进制策略参考文件，可用 `sesearch` 和 `seinfo` 查询。见 [策略核对](12-acl.md#127-核对)。

## 组织约定

同一篇文档保留调用所需的 URI、字段、权限、边界和兼容条件。示例使用平台或 OEM 名称与通用占位值。
最小数据样本、固定响应体和平台策略资产随对应接口保存。
