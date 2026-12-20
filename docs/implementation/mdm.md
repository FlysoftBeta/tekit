# MDM 应用目录与列表同步

Daemon 通过 OEM provider 读写目录，Primary (Managed Profile) 获取应用列表、展示变更并提交用户选择。目录描述目标包和目录版本，Main User 的软件包服务提供已安装版本。安装和卸载见 [installation.md](installation.md)，RPC 数据字段见 [protocol.md](protocol.md)。

## 目录读写与刷新

`MdmCatalog` 通过 `ProviderClient` 访问 `MDM_SERVICE_APP_INFO_AUTHORITY` 的 `/policy`。OEM provider 用 camelCase 键写入，用大写下划线列名返回和筛选数据，例如 `packageName` 对应 `PACKAGE_NAME`，按包筛选使用 `PACKAGE_NAME=?`。写入字段为 `appId`、`name`、`icon`、`packageName`、`downloadUrl`、`type`、`size`、`versionCode`、`versionName`、`isLimitVersion`、`appSignature`、`md5`、`rating`。`isLimitVersion` 写 NULL，缺失列和 NULL 读为对应类型默认值，图标默认 null。

查询顺序由 provider 决定。插入返回的 URI 标识 provider 的 `_id`。upsert 先更新，匹配行数为零时插入。每次写入独立执行，批次部分成功后可按包重试。MDM 刷新是独立操作，固定等待 2 秒，服务无完成回调，以 provider 回读为准。

| 路径 | 刷新时机 |
| --- | --- |
| `mdm.rowWrite` | upsert 后 |
| `mdm.rowDelete` | 至少删除一行后 |
| `mdm.install` | 安装会话完成后 |
| `mdm.uninstall` | 卸载后 |
| `mdm.appListApply` | 提交所选变更并按条件维护 self row 后 |
| `update.install` | Companion 已安装时，在它的目录回写后、Primary 安装前。Companion 缺位时，在 Primary 安装后 |
| `companion.setup` | 已安装检查分支或 Companion 安装分支完成后 |
| `companion.remove` | helper-policy 记录清理后，以及 self row 删除后。均要求 MDM 服务已安装 |

`HelperPolicyStore` 管理 OEM helper-policy 记录，两条 tekit 记录由 Companion 移除流程清理。相关职责见 [removal.md](removal.md) 和 [daemon.md](daemon.md)。

## RPC 与安装归属

- `ifly.login` 返回 OEM 登录状态，列表同步要求有效的用户、学校和班级信息。
- `mdm.apps` 折叠同包多行并保留最高 `versionCode`，排除空白包名及 `app.tekit`，最多返回 1024 个包。更多结果通过 `truncated` 标记。每项把目录 `row` 与 Main User 的 `installedVersionCode`、`installedVersionName` 配对。未安装的两项为 null，空白版本名回退到版本号文本。
- `mdm.rowWrite` 写入目录并刷新。拒绝空白包名、`app.tekit`、非正版本、负大小和非有限评分。
- `mdm.rowDelete` 按包删除目录行，拒绝 `app.tekit`，删除实际命中时刷新。
- `mdm.install` 校验目录已有对应包名和版本，再安装到 Main User 并刷新。结果版本来自 Main User 的安装回读。系统应用安装和更新只读取已有目录行，目录变更由登记或清单同步发起。
- `mdm.uninstall` 卸载 Main User 的包并刷新，目录行由 `mdm.rowDelete` 清理。两项包操作均拒绝 `app.tekit`，tekit 安装由 `companion.setup` 和 `update.install` 负责，Companion 卸载由 `companion.remove` 负责。

## 应用列表中的数据来源

| 列表 | 数据来源与范围 |
| --- | --- |
| 我的应用 | `ProfileApps.list` 查询 Managed Profile，展示 tekit 以外的非系统包。启动和卸载走当前资料的 Android 接口 |
| 域外应用 | `OutsideApps` 将 `mdmScope`、`managedApps` 和 `installClaims` 的包名与 `mdm.apps` 的回读组合。分别展示目录登记、Main User 安装以及待确认状态 |
| 系统应用 | `SystemApps` 展示 OEM 目录中排除域外应用范围及 `app.tekit` 后的条目。安装或更新使用目录中的下载信息 |

域外应用在找到目录行时显示已登记，并用该行附带的安装版本判断是否已安装。完整回读中没有对应行时，目录显示未登记，安装状态显示未知。回读缺失或被截断且未找到对应行时，目录状态也显示未知。目录登记与删除、包安装与卸载各自报告结果。

## tekit 自身目录行

`SelfRegistration` 管理 `packageName=app.tekit` 的 self row。构建信息取自已附着会话或安装回读，由 `SelfMetadata` 提供 `versionCode`、`versionName`、`size`、`signature` 和 `md5`。tekit 的目录包身份固定，Companion (Main User) 与 Primary 的安装存在性和各位置的观测版本以各用户的包查询为准。

| 调用方 | 写入或删除时机 |
| --- | --- |
| `companion.setup` | 从 Primary 会话记录候选构建，安装后核对版本和摘要 |
| `update.install` | Companion 已安装时写入目标构建并按安装回读修订。符合恢复条件时以调用时捕获的 Companion 会话恢复 |
| `mdm.appListApply` | Companion 已安装时，从 Primary 会话重建 |
| `companion.remove` | MDM 服务已安装且前置清理成功时删除。失败恢复取相应 Companion 会话 |

self row 展示字段由 `SelfRegistration` 计算，安装事实、行写入及目录刷新由调用方协调。列表同步候选排除 `app.tekit`。Companion 缺位时，列表同步跳过 self row，显式移除负责清理。

## 应用列表计划与提交

`mdm.appListPlan` 和 `mdm.appListApply` 要求 Primary 会话已附着，通过 `callWithFile` 接收一个 gzip 描述符。上传上限为压缩 4 MiB、解压 16 MiB。空输入、gzip 或严格 JSON 格式错误、非法包名和 `dataList` 重复包名均为 `BAD_REQUEST`。包名须匹配 `[A-Za-z0-9._]{1,255}`，`keepPackages` 去空白和去重后也按同一规则验证。验证完成后才读取 provider。

`AppListPayload` 带 `dataList` 和 `keepPackages`。`AppListEntry` 带 `appId: Long`、`name`、`iconUrl`、`packageName`、`downloadUrl`、`signature`、`md5`、`size: Long`、`versionCode: Int`、`versionName`、`rating: Double`、`source: Int`。转换目录行时 `source` 对应 `type`，`rating` 转为 `Float`，其余字段按 DTO 语义映射。

| 当前目录与输入 | 变更 |
| --- | --- |
| 输入有包，目录缺位 | `INSERT`，字段变更列表为空 |
| 目录中的名称或版本号不同 | `UPDATE`，列出变化字段，提交时写入整行 |
| 当前包未出现在输入且不在保留集合 | `DELETE` 候选 |

计划按包名排序，`synced` 为 `dataList.size`。Plan 只读。Apply 用互斥锁串行执行读取、重新计算和写入，按当前计划匹配 `params.selected` 的 `(packageName, change)`。提交后按 Companion 安装状态维护 self row，随后刷新并返回 `synced, inserted, updated, deleted, rows`。`rows` 源于最后一次 provider 回读。

Primary 登录校验要求非空且非 `"0"` 的 `userId`，并具备学校与班级信息。OEM V7 请求配置由构建提供，签名请求配置缺失时返回 `INTERNAL`，见 [release.md](release.md)。响应解析接受顶层或 `data` 内的 `list`、`dataList`，按机型和授权类型筛选并统计不可用和重复条目。

`PrimaryAppList` 保存最近一次取得的计划、该批条目和当次 Daemon 会话。提交时检查审核页持有的是同一个计划对象、输入条数与 `synced` 一致且会话可用。重新获取列表会使上一份计划失效，即使两次返回的变更相同。屏蔽项由 `PrimaryState` 在本地保存。

保留集合为 `managedApps`、`mdmScope` 和 `installClaims` 中的包名。提交时通过 `PackageOperations.withLock` 与域外安装和目录操作串行，使用当前产品记录重建保留集合。提交返回的 `synced` 须匹配该批输入条目数。

App 网络客户端要求 HTTPS 和非环回目标，最多跟随三次 HTTPS 跳转。响应限制为压缩 4 MiB、解压 16 MiB，错误摘要上限为 4 KiB。

## 升级与代码位置

- `/policy` 和字段大小写由 OEM provider 决定。增加字段时核对读列、写入键和缺省语义。新增目录修改路径需确定刷新时机及失败后的回读与重试行为。
- 压缩边界、名称检查和严格 JSON 是 RPC 输入契约，变更列表 DTO 时 Primary 编码和 Daemon 解码需同步升级。
- 目录与 RPC 见 [MdmCatalog.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmCatalog.kt)、[MdmAppHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmAppHandlers.kt)、[MdmHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/MdmHandlers.kt) 和 [SelfRegistration.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/SelfRegistration.kt)。
- 列表同步见 [AppListHandlers.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListHandlers.kt)、[AppListCodec.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListCodec.kt)、[AppListValidation.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListValidation.kt)、[AppListPlan.kt](../../daemon/src/main/kotlin/app/tekit/daemon/mdm/AppListPlan.kt) 和 [PrimaryAppList.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/PrimaryAppList.kt)。
- OEM API 与网络请求见 [MdmApi.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/MdmApi.kt)、[ApiClient.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/ApiClient.kt) 和 [AppListDecoder.kt](../../app/src/main/kotlin/app/tekit/primary/mdm/AppListDecoder.kt)。
- 应用列表数据见 [ProfileApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/ProfileApps.kt)、[OutsideApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/OutsideApps.kt) 和 [SystemApps.kt](../../app/src/main/kotlin/app/tekit/primary/apps/SystemApps.kt)。
