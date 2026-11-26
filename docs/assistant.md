# 隐藏入口、自动安装与部署增强

本文定义 tekit 0.14 的新入口、应用隐藏、MDM 自动下载、installer 文本可靠性和本地 APK 导入方案。

## 目标

1. engineering mode 的 uiautomator 文本注入不再依赖长字符串，提高部署可靠性。
2. App 接入应用后自己下载 APK，通过 mdmservice 的 `IMdmInterface.silentInstall` 交给 MDM 安装，并广播刷新白名单；不使用 `am`。
3. tekit 不再出现在桌面和应用商店图标中；长按 Home 打开 tekit 自己的 assistant 抽屉，抽屉提供应用启动和 tekit 控制台入口。
4. 从 APK 文件导入不再崩溃，失败以可读错误显示。
5. 以上能力不依赖 adb 在线；只在 bootstrap 阶段使用 installer 的 adb，运行期全部由 App/eng/cmdsrv 完成。

## 1. assistant 入口

### 组件

新增 `app.tekit.AssistantActivity`：

- `android.intent.action.ASSIST` + `DEFAULT` intent filter；
- `exported=true`；
- `excludeFromRecents=true`；
- `launchMode=singleTop`；
- 不声明 `MAIN/LAUNCHER`。

`MainActivity`：

- 移除 `MAIN/LAUNCHER` intent filter；
- 保留 APK `ACTION_VIEW` filter；
- `exported=true`，供 `AssistantActivity`、安装完成后自身入口和外部 APK 打开使用。

### 设置系统 assistant

eng 启动时通过 root cmdsrv 执行：

```text
settings put secure assistant app.tekit/app.tekit.AssistantActivity
```

- 使用固定组件名，不接受 App 输入，避免通用 root 执行接口。
- 在 App 安装前后都可写；组件在安装后生效。
- 失败只记录拓扑/日志，不影响 eng 主流程；installer 的 adb 可作为人工恢复手段。
- Android 9 长按 Home 由 `AssistManager` 读取 `Settings.Secure.ASSISTANT`；不依赖语音交互服务。

### 抽屉

`AssistantActivity` 显示简洁的应用抽屉：

- 顶部搜索框，按名称/包名过滤；
- 4 列图标网格；
- 点击应用调用 launcher intent；
- 固定第一项“tekit 控制台”打开 `MainActivity`；
- 返回键退出；
- 不显示自身启动图标。

## 2. 应用商店隐藏

### 隐藏层级

| 位置 | 手段 |
| --- | --- |
| launcher 图标 | 移除 `MAIN/LAUNCHER`，只保留 assistant/VIEW |
| 应用商店列表 | `mdm_store.db` 的 `HIDE_APP_DB` |
| 云端返回 | self `APP_INFO.SHOW_HIDING=1` |
| 桌面 mdm_appInfo | 不使用；无 launcher 入口已不可见 |

### HIDE_APP_DB

表结构：

```sql
CREATE TABLE HIDE_APP_DB (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  LEVEL INTEGER NOT NULL,
  PACKAGE_NAME TEXT,
  HIDING_FLAG INTEGER NOT NULL
);
```

写入规则（幂等）：

```sql
DELETE FROM HIDE_APP_DB WHERE PACKAGE_NAME='app.tekit' AND LEVEL=1;
INSERT INTO HIDE_APP_DB (LEVEL, PACKAGE_NAME, HIDING_FLAG) VALUES (1, 'app.tekit', 1);
```

- `LEVEL=1` 是覆盖层，优先于基础清单；
- `HIDING_FLAG=1` 表示隐藏；
- 不修改其他包、不删除其他规则；
- 由 mdmstore 的 cmdsrvpriv 执行，只允许写 `app.tekit`。

`APP_INFO.SHOW_HIDING` 在 self 记录写入时置 1，表示云端过滤；它不是桌面隐藏的唯一实现。

### 触发时机

- eng 普通启动后：设置 assistant、写 HIDE_APP_DB、同步 self `SHOW_HIDING`；
- bootstrap 完成后：再次执行同样的幂等操作；
- 失败只记录，不阻塞 App 连接和 MDM 能力。

## 3. MDM 自动下载

### 数据表

mdmservice 数据库：

```sql
CREATE TABLE REMOTE_APP_INFO (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  APP_ID INTEGER NOT NULL,
  APP_NAME TEXT,
  PACKAGE_NAME TEXT,
  ICON_URL TEXT,
  DOWNLOAD_URL TEXT,
  SIZE INTEGER NOT NULL,
  VERSION_CODE INTEGER NOT NULL,
  VERSION_NAME TEXT,
  RATING INTEGER NOT NULL,
  APP_TYPE INTEGER NOT NULL,
  FORCE_INSTALL INTEGER NOT NULL,
  FORCE_INSTALL_RANK INTEGER NOT NULL,
  TYPE INTEGER NOT NULL
);
```

### App 自己安装

App 不需要 `am`，也不依赖 mdmservice 的 `RemoteDownloadService`：

1. App 从 catalog 下载 APK，校验 size/md5，存入私有 `files/apps/<md5>.apk`。
2. App 把同一文件复制到公开目录：

```text
/data/local/tmp/tekit/apk/<md5>.apk
```

   - 文件权限 `0644`，供 mdmservice 读取；
   - 已存在且 MD5 一致时复用。
3. eng 写 `APP_INFO`；`REMOTE_APP_INFO` 作为 best-effort 元数据。
4. App 绑定导出服务：

```text
com.iflytek.mdmservice/com.iflytek.mdmservice.service.MdmSdkService
```

   通过 `com.iflytek.mdmservice.IMdmInterface` 的 `silentInstall(String)`（transaction 6）把公开 APK 路径交给 MDM 安装。
5. 安装完成后发送白名单刷新：

```java
Intent intent = new Intent("com.iflytek.mdm.intent.ACTION_REFRESH_SERVICE_DATA");
intent.setComponent(new ComponentName(
    "com.iflytek.mdmservice",
    "com.iflytek.mdmservice.receiver.MdmRefeshServiceData"));
intent.putExtra("isOnlyWhiteList", true);
intent.putExtra("syncApplist", 1);
intent.putExtra("serviceSyncWhiteUrl", true);
context.sendBroadcast(intent);
```

   - `MdmRefeshServiceData` 在目标 ROM 中 `exported=true` 且无权限限制；
   - 发送方是 App，不经 adb、不经 root、不执行 `am`。
6. 移除应用后也发送同样的刷新，使 ROM 白名单立即更新。

### REMOTE_APP_INFO

`REMOTE_APP_INFO` 仍由 eng 写入，作为 MDM 自己的远程应用元数据；App 不再通过 root `am` 启动 `RemoteDownloadService`。写入失败不影响 App 自己下载/安装。

### 协议

```text
eng.mdmRemote(MdmRemoteApp) -> MdmRemoteResult
```

`MdmRemoteApp` 是 REMOTE_APP_INFO 的显式字段。只有 mdmservice 目标接受写入；mdmstore 返回 `BAD_REQUEST`。

## 4. uiautomator 可靠性

### 问题

engineering mode 的 `Adb Shell` 输入框用 `UiObject.setText` 接收完整 `bootstrap.sh` 文本时，部分 ROM 上字符顺序错乱；文本越长概率越高，且 START 前无法察觉。

### 方案

`bootstrap.sh` 已由 installer 通过文件推送写好，不需要再通过输入框传输脚本。输入框只输入固定短命令：

```text
sh /data/local/tmp/tekit/bootstrap.sh
```

`BootstrapUi`：

1. 找到 `EditText`；
2. 清空输入框；
3. `setText(command)`；
4. `getText()` 回读，按 trim 比较；不一致则重试；
5. 仍不一致时逐字符 `setText(prefix)`，每步回读并纠正；
6. 只有最终精确相等才点击 `START`；否则抛错并带上实际文本，由 installer 显示。

命令是最小 ASCII 串，不含中文、引号、换行；失败时可从 installer 日志定位。

## 5. APK 导入稳定性

### 失败面

- `ACTION_VIEW` URI 无持久读权限；
- APK 不是合法包；
- 签名读取异常；
- 图标解码异常；
- `PackageManager` 抛 `SecurityException/RuntimeException`。

### 处理

- `MainActivity.apkUri()` 对 `getType` 包 `SecurityException`；
- `LocalCatalog.import` 捕获 `Exception`，转换为 `RpcException`；
- `signingCertificateMd5` 捕获签名读取异常，返回 null；
- `AppListViewModel.importLocalApk` 捕获 `Exception`，显示错误而不是崩溃；
- 无法解析/无签名的 APK 可出现在列表，但接入按钮禁用并显示原因；
- 导入始终先写临时文件，校验 MD5 后原子改名。

## 6. 权限与边界

- assistant 设置使用 root cmdsrv；应用下载/安装由 App 通过公开 Binder 与广播完成，不引入通用 root shell。
- HIDE_APP_DB 只允许 `app.tekit`，不提供任意包隐藏。
- 自动下载只允许当前订阅记录，URL 来自 AppConfig/MDM 记录。
- 无 adb 运行期依赖；bootstrap 除外。
- 失败不阻塞 App 与 eng 的 Binder/MDM 基础链路。

## 7. 验证清单

- installer：输入框回读精确匹配后才启动；字符错乱重试；长脚本不再进输入框。
- App：无 launcher 图标；长按 Home 打开抽屉；抽屉启动应用；可进入 tekit 控制台。
- app store：HIDE_APP_DB 有 `app.tekit/level=1/flag=1`；列表不显示 tekit。
- 接入应用后公开路径有 APK，`MdmSdkService.silentInstall` 被调用，白名单广播已发送，无需手动点击。
- 从文件管理器打开 APK 不崩溃；损坏 APK 显示错误。
- release 构建、boot 测试、App 编译、installer uiautomator jar 重建。
