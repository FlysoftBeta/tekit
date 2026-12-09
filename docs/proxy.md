# 网络页

网络页由 App 的 Compose UI、嵌入式 mihomo 内核和 metacubexd 静态资源组成。它不引入独立的代理进程，也不修改 VPN 的 Android 生命周期。

## 页面与数据来源

- App 启动 mihomo 时，`TekitVpnService` 把 metacubexd 资源安装到 device-protected `files/mihomo/ui`，再把该目录作为 `external-ui` 交给内核。mihomo 在 controller 上以 `/ui` 提供页面。
- `VpnState.Running` 携带 controller 地址、随机 secret 和 MITM 端口，是网络页的唯一数据源。页面用 GeckoView 加载：

  ```text
  http://<controller>/ui/#/setup?hostname=<host>&port=<port>&secret=<secret>
  ```

  metacubexd 用 hash 路由，只有 `/setup` 在已有保存端点时仍处理连接参数：检查 API 成功后按 URL 更新已保存端点的 secret 并进入 `/overview`，因此每次 VPN 启动换 secret 后页面仍能连到当前控制端点。页面加载绕过 HTTP 缓存，避免 App 更新后旧 `index.html` 引用已删除的文件。
- 资源在 `android/vpn/src/main/assets/metacubexd`，取自 metacubexd release 的 `compressed-dist.tgz`，另有两个自有文件：
  - `config.js` 在 `theme` 未设置时写入 `corporate`，用户在页面里选的主题保留；
  - `sw.js` 清空缓存并注销自身，替换升级设备上 yacd 在同一 URL 注册的 service worker，也让 metacubexd 不跨版本缓存资源。`workbox-*.js` 和静态托管用的 `200.html`、`404.html` 不打包。

  更新版本时保留这两个文件，并修改 `UiAssets` 的 `VERSION`。aapt 默认忽略下划线开头的目录，`vpn` 与 `app` 用 `ignoreAssetsPattern` 保留 `_nuxt`。
- VPN 处于 `Stopped`、`Starting` 或 `Failed` 时不创建 GeckoView，只显示对应状态。
- 网络页顶栏有两个动作：编辑配置、重新加载内核。“获取请求来源”开关在系统页的“网络”分区，遥测与本地策略开关在“高级系统设置”分区。

## GeckoView 显示

- 整个 App 进程共用一个 `GeckoRuntime`（`DashboardRuntime`）；网络页每次进入创建一个 `GeckoSession`，离开时关闭。
- GeckoView 用 TextureView 后端（`BACKEND_TEXTURE_VIEW`），和其余 Compose UI 一起合成；默认的 SurfaceView 在窗口上打洞，离开网络页时会闪一帧黑屏。
- GeckoView 在首帧绘制前用页面背景色（Material `surface`）覆盖，加载中在顶部显示圆角的“正在加载”提示，页面加载失败或内容进程崩溃时在底部显示错误。
- GeckoView 不自带网页弹窗，`<select>` 菜单、`alert`、`confirm`、`prompt` 经 `WebPromptDelegate` 交给 Compose 对话框：单选 `<select>` 点一项即确定，多选勾选后点“确定”，`<optgroup>` 显示为分组标题；页面撤回弹窗或网络页关闭时对话框随之关闭并回复 dismiss。其他类型的弹窗直接 dismiss。
- 网页的 CSS 像素跟随系统显示密度，也就是系统页的“缩放倍数”（最小宽度随之变化）。Gecko 只在首次读取时取显示密度并一直沿用，网络页因此在 runtime 就绪后以及每次密度变化时，用 `GeckoPreferenceController.setGeckoPref` 把 `layout.css.devPixelsPerPx` 设为当前 `density`（`DashboardRuntime.applyDensity`），已打开的页面按新比例重新布局。

## controller override

用户配置不能移动或关闭 metacubexd 使用的控制端点。`mergeProfile` 在把 profile 交给 mihomo 前：

- 删除用户配置里的 `external-controller*`、`external-ui*`、`secret`；
- 写入 `127.0.0.1:9097`、每次启动生成的随机 secret 和已安装的 metacubexd 目录；
- 把 MITM 主机规则插到用户 `rules` 前面，保证 `api.changyan.com` 等流量仍进入内置 MITM；
- `CoreOverrides.findProcess` 为 `false` 时写入 `find-process-mode: off`，为 `true` 时保留用户配置的模式（默认 `strict`）。

这条合并路径同时服务 metacubexd 和 MITM 规则，不另设覆写机制。

## 请求来源

mihomo 以 `cmfa` tag 构建，规则匹配需要进程名时只调用 `process.DefaultPackageNameResolver`，自己不查 netlink。`libmihomo` 加载时 `MihomoCore.nativeInit` 缓存 `JavaVM` 与回调方法并注册该 resolver（`owner.go`）；resolver 取 TUN 栈记录的原始源/目的地址（`RawSrcAddr`/`RawDstAddr`，fake-ip 改写不影响），在内核线程上 attach JVM、调 `MihomoCore.resolvePackage`，结束后 detach。规则匹配发生在出站拨号之前，连接在查询期间被扣住，所属应用的 socket 仍存在。

- 开关是 `AppConfig.findProcess`（系统页“获取请求来源”，默认关闭）。关闭时 `CoreOverrides.findProcess=false`，内核以 `find-process-mode: off` 运行，`MihomoCore.ownerResolver` 为空；开启时 `TekitVpnService` 创建 `ConnectionOwners` 并设为 resolver。启动与每次内核重载都按当前配置重新决定；App 改开关后若 VPN 在运行会自动重载。
- uid 查询：Android 9 读 `/proc/net/tcp`、`tcp6`（UDP 读 `udp`、`udp6`），按本地端口匹配，本地地址相同优先、通配绑定（`0.0.0.0`/`::`）次之；IPv4 连接在 v6 表里以 `::ffff:a.b.c.d` 出现，IPv4 源两张表都查。Android 10 起应用不能读这些表，改用 `ConnectivityManager.getConnectionOwnerUid`（只回答当前 VPN 应用）。
- uid → 名称：`getInstalledPackages(0)` 按 `sharedUserId`（没有则包名）分组，组里只有一个包用包名，多个包用 `sharedUserId` 字符串；以 app id（`uid % 100000`）为键缓存。`ConnectionOwners` 注册 `PACKAGE_ADDED/REMOVED/REPLACED/CHANGED`，收到即丢弃缓存，下一次查询重建，避免重装后 uid 变化导致名字错配。VPN 停止或开关关闭时注销接收器。
- PROCESS-NAME 规则因此写包名，例如 `PROCESS-NAME,com.tencent.mm,PROXY`；共享 uid 的系统组件写 `sharedUserId`，例如 `android.uid.system`。

## 配置目录

配置编辑器直接操作 mihomo 的 home：device-protected `files/mihomo`。

- 树根显示用户文件；mihomo 生成的 `ui/`、`cache.db`、`.cache`、隐藏文件和临时文件不显示。
- `MihomoConfigStore` 负责文件操作：
  - 只接受相对路径，拒绝绝对路径、`..` 和指向根目录之外的 symlink；
  - 文本上限 1 MiB，拒绝 UTF-8 非法和含 NUL 的文件；
  - 保存写临时文件、fsync 后原子 rename；
  - 新建文件/文件夹、重命名、递归删除、刷新。
- 编辑器左侧是文件树，右侧是等宽字体文本区；有未保存修改时返回或切换文件会先确认。重命名在文件有未保存修改时禁用。
- `profile.yaml` 是 mihomo 的启动配置。编辑器打开时若不存在会用默认内容创建；保存 `profile.yaml` 后调用 `MihomoCore.validate`，无效配置显示 mihomo 的错误但文件仍然保存，方便继续修改。

## 内核重载

重载是内核动作，不是 VPN 重启：

- `VpnController.reload` 发送 `ACTION_RELOAD`，只在 `VpnState.Running` 时接受。
- `TekitVpnService` 在同一个 worker 上重新读取 `profile.yaml` 与 `AppConfig.findProcess`，然后用当前的 `CoreOverrides`（只更新 `findProcess`）调用 `MihomoCore.start`。TUN fd、controller、secret 和 MITM 端口保持不变，Android VPN 接口不重建。
- 内核侧对同一个 TUN fd 的 reload 走 `Tun.Equal` 的复用路径；解析失败发生在 `hub.ApplyConfig` 之前，旧内核继续运行。
- `KernelReloadState` 表达 Idle / Running / Succeeded / Failed，网络页据此显示进度和错误。成功提示自动消失，失败保留到用户关闭或下一次重载。

## 构建与 ABI

- GeckoView 依赖按构建类型拆分：debug 使用 x86_64（模拟器 e2e），release 使用 arm64-v8a（发布更新包只携带 arm64-v8a `tekrootd`）。每个 APK 只包含一个 ABI 的 mihomo/GeckoView native 库。
- native 库与 dex 不压缩、页对齐地存放在 APK 里（AGP 默认打包），GeckoView 和 mihomo 的 `System.loadLibrary` 直接从 APK 映射加载。APK 本身因此较大，体积由更新包的 zstd 压缩负责：zstd 对未压缩的 `libxul` 比 APK 内的 deflate 小得多，见 [构建](architecture.md#构建)。
- GeckoView 的版本在 `android/gradle/libs.versions.toml`；Mozilla Maven 仓库在 `android/settings.gradle.kts` 配置。
- debug APK 不能直接在 arm64 真机上运行 GeckoView；真机使用 release 构建。

## 验证

模拟器 e2e 的 `DashboardTest` 覆盖：

- profile 故意设置 `external-controller`、`external-ui`、`secret` 后，controller 仍在 `127.0.0.1:9097`，`/ui/` 和 `/version` 可访问；
- GeckoView 实际加载 metacubexd，并由它连上 mihomo 控制端点；
- 修改 profile 的 `mode` 后重载生效，且 VPN 不重启；
- 非法 profile 重载失败后旧内核仍可访问。

命令：

```bash
cd android
./gradlew :vpn:test :app:assembleDebug :app:assembleDebugAndroidTest
cd ..
"C:\Program Files\Git\bin\bash.exe" tools/e2e/run.sh --no-build
```
