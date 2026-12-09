# tekit 开发约定

新对话先读本文件，再读 [系统架构](docs/architecture.md)。本文件保存用户的长期要求与工作约束；设计、实现经验放在 `docs/` 对应主题文档里。

## 沟通与执行

- 先讲结论、行为与下一步。语言清楚简短，不用免责声明、防御性措辞或"N 项测试通过"之类的填充掩盖结果；事实、未知项和未完成项直接说明。
- 已授权的常规工作直接推进，不重复请求确认。实质阻碍说明具体动作、原因及所需信息。
- 不把设计、编译、单元测试、真机/模拟器运行混为一谈；旧路径的结果不能代替新路径的验证。
- 有意义的一批完成后，审阅范围并 commit；不 force push，不提交凭据、日志、构建产物或测试包。

## 代码原则

- 没有明确用处的路径一律删除：demo、实验开关、兼容分支、回退路径、过时工具。"可能有人用"不是保留理由；删除要彻底，不留 stub、别名或 TODO。回退路径只在实际会走到时保留。App 里的能力演示是产品需求，不属于这里说的 demo。
- 测试与自动化用的钩子可以有（例如 instrumentation 测试里驱动工程模式命令服务），但不能进入最终产品：只放在 `androidTest`/`debug` source set 或按构建期条件剔除，并确认 release 产物里没有；完成使命后删除。
- 职责清晰：每个状态只有一个所有者，模块之间通过窄接口和不可变快照交互，不读别人的字段。长生命周期对象用显式状态枚举/sealed 类型表达，不用标志位组合。
- 统一错误模型：所有进程共用 `protocol` 里的 `ErrorCode`，错误码同时表达"是否可能已执行"；每个边界只转换一次，不按消息文本分支。消费方只按 code 处理，不写"出错就定时重来"、空 catch 或忽略结果。资源只有一个释放点。转换时尽量保留原始错误描述（`describe()`），只对预期的失败回退默认值，细则见 [错误信息](docs/architecture.md#错误信息)。
- 线格式严格：JSON 解码不忽略未知字段，必需字段必须存在；协议变化同步改所有端，不留旧形状兼容分支。只原样传递的载荷（如 `deploy.appConfig`）不由中转方解码，只有所有者解码，避免中转方成为跨版本契约。对外部（OEM/服务端）载荷的解析可以使用宽松解码，但要在边界归一化成严格类型。
- 代码可读：Kotlin 遵循 official code style；不写压成一行的密集代码；注释只写不明显的原因，不写历史叙述。

## 用户目标与边界

- tekit 是 Android 玩机工具箱：Jetpack Compose App + 一个 Kotlin 系统守护进程 + 一个静态 C root 守护进程 + 一个 shell 侧 bootstrap 助手 + setuid 数据库帮助进程。目标系统 SELinux 为 Permissive；实现只依赖 UID/DAC 与 Capability，不为 SELinux 写策略或绕行。
- `tek*d` 按权限级别划分；`teksystemd` 的职责按 entrypoint 划分：
  - `teksystemd`（Kotlin，`app_process`，uid 1000）：系统侧决策中心。entrypoint：`tekboot`（部署期，`app.tekit.daemon.boot.TekbootMain`）与 `tekdaemon`（运行期，`app.tekit.daemon.daemon.TekdaemonMain`）；两者共用 core。**所有 Android Permission 相关工作都在这里**（system Context + hidden API）：无障碍/AppOps/always-on VPN/assistant/广播（含 OEM silent install 通知）/启动 App/重启。`tekdaemon` 自己不持久化状态，App 是运行期状态的 source of truth。
  - `tekadbd`（Kotlin，`app_process`，uid 2000）：由 installer 用 `adb shell` 启动的 bootstrap 助手，用系统 `UiAutomation` 驱动工程模式 UI，把 `sh <release>/teksystemd boot`（`<release>` 是它自己 APK 所在的 `current/` 或 `incoming/`）送进 Adb Shell；与 App 激活共用 `android/activation` 的 `EngineerModeAutomator`。
  - `tekrootd`（静态 C，uid 0，只依赖 CAP_SETUID）：由 teksystemd 经工程模式 `cmd_skt` 拉起，有控制者时驻留，失去控制者 60s 后退出；允许 teksystemd 在此期间重连；**只做文件/DAC 工作**：文件操作、fork/setuid 出 filed/MDM helper、转发 helper 帧。不调用任何 Android 系统服务，不执行 settings/appops/am/reboot。
  - `tekfiled`（静态 C，uid 2000）：`/data/local/tmp/tekit` 下的文件操作。
  - `tekmdmstored` / `tekmdmserviced`（native helper，分别对应两个 OEM MDM 包的 UID）：`tekrootd` fork 自身并 setuid，SQLite 直接链入 C，只操作自己包的数据库。
- `state/` 只有部署状态（`deploy.json`，含 `deployId`、installer 的 deploy 种子与 status，由 tekadbd 采纳 installer 推送的 `deploy-seed.json` 而来；交接完成后 deploy 段清空）、自更新临时状态（`update.json`）、通信凭据（`token`）与短命上传文件；**没有配置**。跨版本状态格式变化必须先备份到 `state/backup/`，可回滚；冻结契约、版本化记录的升级步骤与更新状态机见 [升级与迁移契约](docs/upgrade.md)，改动前先读。
- 不追求 capability-based 等过度抽象的权限模型；能力按角色划分的固定 RPC 方法。
- 工程模式 `cmd_skt` 协议保持可替换；拉起方式不在仓库内实现。

## 仓库与文档

- 目录：`android/`（Gradle 工程：`protocol` 协议与 RPC、`hidden-api` 隐藏 API 编译桩、`bridge` App↔teksystemd AIDL、`activation` App 与 tekadbd 共用的工程模式激活逻辑、`daemon` 的 Kotlin teksystemd/tekadbd/帮助进程与 `src/main/cpp` 静态 C tekrootd/tekfiled、`mitm` 路由表与 MITM、`okhttp` vendored OkHttp（移除证书 blocklist）、`mihomo` Go 内核与 JNI、`vpn` VpnService、`app` Compose App）、`boot/`（pnpm workspace：`network`、`installer` 两个独立 Node.js 项目，Vite 打包）、`mock/`（network 模块的固定 mock 响应）、`data/`（运行时配置与配置示例，与代码/发布包分离）、`docs/`（设计文档）、`tools/`（构建与 Codex 委派）。
- `docs/` 只放设计文档：设计意图、具体实现、子系统架构与被否决方案。不写开发日志、进度、测试通过数。改代码时同步改对应文档；文档描述现状，不追加历史。

### 文档要求

- **只写现状，不写历史叙事**：不写“不再/以前/旧方案不…”这类否定对比；直接说明现在做什么。只有真正保留的兼容路径才注明用途。
- **写前对照代码**：字段与协议、配置 schema、文件路径与权限、阶段名、进程/角色名、构建测试命令，都以当前代码和产物为准，不凭印象。
- **配置项同步所有位置**：删除/新增配置字段时，同步 protocol、installer/network、`data/config.examples/`、各 README 与 AGENTS；示例必须是代码实际接受的形状。
- **同一事实全仓一致**：同一路径、阶段列表、命令、限制等出现在多个文档时全部同步；改前先 grep 全仓，确认没有旧字段、旧版本号、旧进程名、旧 API 的残留。
- **进程名与角色名不同要写明**，例如 MDM helper 是协议角色名，实际进程是 `tekrootd`。
- **构建与测试命令必须完整可执行**，并写明前置条件（例如 boot 测试会先生成 mock/证书模块，需要 `develop/release/cert/iflytek.pem`）。
- **不写会过期的内容**：版本号、编号、大小上限、目录树等硬事实必须与代码或构建产物核对；目录/文件用相对链接，新增或删除文档时更新 `docs/architecture.md` 的文档索引。
- 私有构建物放 `develop/release`：`cert/`（TLS 证书）、`keystore/`（Android 签名）、`keystore.properties`、`mdm-sdk.properties`（OEM MDM SDK 凭据，构建时注入 App）、`out/`（构建输出）；整个目录不提交。
- 过程记录、实验证据放 `develop/tmp/`，不提交。

## 开发机与构建

- Android SDK：`%LOCALAPPDATA%\Android\Sdk`（platform 37.2、build-tools 37.0.0、NDK 30.0.16248370）。JDK 用 Android Studio 自带的 `C:\Program Files\Android\Android Studio\jbr`（`JAVA_HOME` 必须设置）。Go 在 `C:\Program Files\Go`（mihomo 构建用）。sdkmanager 的包名含 `;`，在 Git Bash 里用 `--package_file=` 传。缺工具可直接用 winget / Windows sudo 安装。
- 构建：Android 在 `android/` 下 `./gradlew assembleDebug`；JVM 单测 `./gradlew :protocol:test :activation:test :daemon:testDebugUnitTest :vpn:test :mitm:test :okhttp:jvmTest`。App `minSdk` 是 28（Android 9），C daemon 由 AGP 的 CMake/NDK 构建（SDK 里需要 `cmake;3.22.1`），静态可执行文件只存在于 `android/daemon/build/native/<abi>/tekrootd`，不进入 APK；它由 `tools/release/update-package.js` 打包进 `tekit/current/`。项目根的 `node build.js all` 构建 APK、Vite bundle、设备更新包，并打出 `develop/release/out/tekit-update.tar.zst` 与 host 部署包 `tekit.tar.zst`（host 包的设备载荷只有内嵌的 `data/installer/update.tar.zst`）；发布物包含两个压缩包与 `SHA256SUMS`，APK 在更新包内。打包在 Windows 上固定用系统自带的 bsdtar（`%SystemRoot%\System32	ar.exe`，内置 zstd），在 Git Bash 或 PowerShell 里都能跑。boot 侧依赖先 `cd boot && pnpm install`；目标机只需要 Node.js。两个 boot 项目只读 `data/config/*.json`，不接受命令行参数；证书、路由、下载前缀编译进代码。同一工程不要并发跑多个 Gradle 构建（会互相等锁）。
- 迭代时只跑相关模块的编译与测试，完整构建在一批结束时跑一次。
- 发布：构建（`node build.js all`）可以自行执行；**上传与更新版本必须由用户明确说明**才做，构建完成不等于可以上传，上传请求也不包含改版本。版本在 `android/app/build.gradle.kts` 的 `versionCode` / `versionName`，单独一个 commit。产物用 gh CLI 上传到本仓库 `FlysoftBeta/tekit` 的 release，发布前先把版本 commit 推到 `origin main`，tag 为 `tekit-<versionName>`、标题 `tekit <versionName>`、说明 `tekit <versionName> (versionCode <n>)`，资产是 `develop/release/out/` 下的 `tekit-update.tar.zst`、`tekit.tar.zst` 与 `SHA256SUMS`（打包步骤生成，不手写）：新版本用 `gh release create tekit-<v> -R FlysoftBeta/tekit --target main --title "tekit <v>" --notes "tekit <v> (versionCode <n>)" <资产...>`；用户明确要求覆盖已有版本时才用 `gh release upload tekit-<v> -R FlysoftBeta/tekit --clobber <资产...>`。
- 同一次发布同时发到 Gitee 的 `hi-flysoft/study`（默认分支 `master`），tag、标题、说明和 GitHub 相同；Gitee 单个附件上限 100 MB，所以资产是 `develop/release/out/volumes/` 下的全部分卷与 `SHA256SUMS`（GitHub 仍上传整包）。用 Gitee CLI（`npm install -g @gitee/gitee-cli`，`gitee auth login` 用个人访问令牌登录，`gitee config set default_repo hi-flysoft/study`）；它不能上传附件，附件走 v5 API。PowerShell 中在项目根执行：
  ```powershell
  gitee release create -R hi-flysoft/study --tag tekit-<v> --target master -n "tekit <v>" -b "tekit <v> (versionCode <n>)"
  $id = (gitee release view tekit-<v> -R hi-flysoft/study --json=id | ConvertFrom-Json).id
  $token = gitee auth token
  foreach ($f in Get-ChildItem develop/release/out/volumes) { curl.exe -sSf --form-string "access_token=$token" -F "file=@$($f.FullName)" "https://gitee.com/api/v5/repos/hi-flysoft/study/releases/$id/attach_files" }
  ```
  Gitee 仓库附件总配额 1 GB，每个版本的分卷约 190 MB；上传报“超出仓库附件配额”时，**必须直接删除旧版本的全部附件（保留 release 本身）腾出空间，从最旧的版本开始，够用为止，再继续上传；不要询问用户，不要停下来等确认**，这是已授权的常规发布步骤。上传前先确认本版本没有残留同名附件（重试会产生重复），重复的只保留一份。删除附件用 curl 逐个 `DELETE https://gitee.com/api/v5/repos/hi-flysoft/study/releases/<id>/attach_files/<附件id>?access_token=<token>`（返回 204 即成功）；PowerShell 里遍历附件列表时用 `curl.exe ... | ConvertFrom-Json` 后 `foreach`，不要把 `gitee api` 的数组结果经管道展开。
  覆盖已有版本时，先用 `gitee api /repos/hi-flysoft/study/releases/$id/attach_files` 查出同名附件的 `id`，逐个 `gitee api /repos/hi-flysoft/study/releases/$id/attach_files/<附件id> -X DELETE`，再执行上面的上传循环。
- Gitee 只保留当前版本：新版本的附件全部上传成功后，删除 `hi-flysoft/study` 的其他所有 release（只删 Gitee，GitHub 的 release 全部保留）：
  ```powershell
  $releases = gitee api "/repos/hi-flysoft/study/releases?per_page=100" | ConvertFrom-Json
  foreach ($r in $releases | Where-Object { $_.tag_name -ne "tekit-<v>" }) { gitee api "/repos/hi-flysoft/study/releases/$($r.id)" -X DELETE }
  ```
- 模拟器端到端验证用 AVD `tekit36`（android-36 google_apis x86_64，默认 `emulator-5556`）跑 `"C:\Program Files\Git\bin\bash.exe" tools/e2e/run.sh`（PowerShell 里的 `bash` 可能是 WSL，不能直接用）：构建安装 App 与 androidTest APK、用 test APK 的 `FakeCmdSkt` 模拟工程模式命令服务、按场景起停 daemon、逐场景输出 PASS/FAIL；不要动其他 AVD。默认 non-interactive，不使用 Computer Use 抢鼠标、键盘或切窗口。OEM MDM/工程模式/网络劫持/tekadbd 的 UiAutomation 只在真机验证。
- Python 用 `C:\src\depot_tools\python3.bat`；不用 WindowsApps 空别名。
