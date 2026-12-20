# tekit

`app.tekit` 使用同一份 APK，在两个 Android 用户中承担不同职责。Managed Profile 中的 **Primary** 保存产品配置，提供 Dock、设置页和 VPN 核心。Main User 中的 **Companion** 负责系统入口、自动激活和 VPN 转发。Daemon 按用户范围提供系统操作。

从[术语表](docs/glossary.md)和[架构](docs/architecture/README.md)了解角色及状态归属。按任务查阅[文档地图](docs/README.md)、[平台接口与资产](docs/primitives/README.md)、[实现索引](docs/implementation/README.md)。协作规则见 [AGENTS.md](AGENTS.md)。

## 部署边界

3.0.0 面向全新部署。跨主版本的资料、应用安装位置、设备策略与运行状态不提供自动迁移。配置记录按独立的格式版本校验，详见[状态与配置](docs/implementation/state.md)。[应用更新](docs/idea/update.md)适用于相同部署结构内的包替换。

在适配的 Android 9 设备上，解锁 Main User、关闭锁屏界面并停留在 Main User，然后在设备上授权 Host 的 ADB 连接。Bootstrap 使用指针指定的工作资料。没有指针时，Bootstrap 请求 Android 创建工作资料，成功后写入指针，再安装 Primary 并登记 Profile Owner。流程见 [首次安装](docs/idea/first-install.md)。

Host 使用 Node.js 20 或更高版本。在项目根目录准备本地配置，将 `apk` 设置为签名部署 APK 的路径。若设备已安装 `app.tekit` 且 Bootstrap 要新建工作资料，使用与设备上现有基准 APK 完全相同的文件。已有配置时直接核对其内容。

```powershell
New-Item -ItemType Directory boot/config -Force | Out-Null
Copy-Item boot/config.example/installer.json boot/config/installer.json -Confirm
```

配置完成后运行 `node boot/installer/index.js`。设备端验证资料的 Profile Owner 和就绪状态，并等待 Primary 页面回执。Host 核对回执中的资料和版本、资料标记及安装结果，另外报告 Daemon 辅助启动的观测结果。Daemon 会话由 Primary 与 Daemon 建立。[Companion 设置](docs/idea/companion.md)负责 Main User 的安装与配置。参数和排错见 [Host 使用说明](boot/README.md)与[设备端部署](docs/implementation/bootstrap-helper.md)。

Work profile registration grants Primary Profile Owner authority. In Main User, the launcher, Assistant and VPN require tekit as Device Owner or Profile Owner, with an active admin component and access to local VPN policy. When that authority is missing, these entry points show read-only guidance.

On Primary's Network page, tap **Connect Companion** (连接 Companion). Companion requires live preferences from Primary to open Dock, attempt automatic Activation or use Main User VPN forwarding. Primary's saved VPN switch controls whether the VPN runs. Disconnecting from either side clears access to those preferences and stops Main User forwarding. [Companion connection](docs/idea/companion.md#connect-companion) · [Network UI](docs/implementation/ui.md#network-ui)

## 开发验证

在 `local.properties` 设置 Android SDK 路径 `sdk.dir`。JDK、Go、NDK、模块依赖和完整测试命令见[构建](docs/implementation/build.md)。

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :protocol:test :activation:testDebugUnitTest :bootstrap:testDebugUnitTest `
  :daemon:testDebugUnitTest :app:testDebugUnitTest :vpn:testDebugUnitTest `
  :mihomo:testDebugUnitTest :rewriter:test :okhttp:jvmTest
```

Debug APK 面向 `x86_64`，Release APK 面向 `arm64-v8a`。设备管理身份、OEM 权限和跨用户行为需要在目标设备上单独验证。

## 交付

`node tools/release/package.js` 构建并签名 Release APK，将归档、校验文件和分卷写入 `develop/release/out/`。签名输入、包结构与独立的上传步骤见[发布](docs/implementation/release.md)。
