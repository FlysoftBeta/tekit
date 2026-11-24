# tekit 开发约定

新对话先读本文件，再读 [系统架构](docs/architecture.md)。本文件保存用户的长期要求与工作约束；设计、实现经验放在 `docs/` 对应主题文档里。

## 沟通与执行

- 先讲结论、行为与下一步。语言清楚简短，不用免责声明、防御性措辞或"N 项测试通过"之类的填充掩盖结果；事实、未知项和未完成项直接说明。
- 已授权的常规工作直接推进，不重复请求确认。实质阻碍说明具体动作、原因及所需信息。
- 不把设计、编译、单元测试、真机/模拟器运行混为一谈；旧路径的结果不能代替新路径的验证。
- 有意义的一批完成后，审阅范围并 commit；不 force push，不提交凭据、日志、构建产物或测试包。

## 代码原则

- 没有明确用处的路径一律删除：demo、实验开关、兼容分支、回退路径、过时工具。"可能有人用"不是保留理由；删除要彻底，不留 stub、别名或 TODO。回退路径只在实际会走到时保留。App 里的能力演示是产品需求，不属于这里说的 demo。
- 测试与自动化用的钩子可以有（例如 instrumentation 测试里驱动 eng 调用），但不能进入最终产品：只放在 `androidTest`/`debug` source set 或按构建期条件剔除，并确认 release 产物里没有；完成使命后删除。
- 职责清晰：每个状态只有一个所有者，模块之间通过窄接口和不可变快照交互，不读别人的字段。长生命周期对象用显式状态枚举/sealed 类型表达，不用标志位组合。
- 统一错误模型：所有进程共用 `protocol` 里的 `ErrorCode`，错误码同时表达"是否可能已执行"；每个边界只转换一次，不按消息文本分支。消费方只按 code 处理，不写"出错就定时重来"、空 catch 或忽略结果。资源只有一个释放点。
- 线格式严格：JSON 解码不忽略未知字段，必需字段必须存在；协议变化同步改所有端，不留旧形状兼容分支。
- 代码可读：Kotlin 遵循 official code style；不写压成一行的密集代码；注释只写不明显的原因，不写历史叙述。

## 用户目标与边界

- tekit 是 Android 玩机工具箱：Jetpack Compose App + 多个不同权限级的 daemon。`eng`/`adb` 是 APK 内的 Kotlin 代码，通过 `app_process` 运行；`cmdsrv`/`cmdsrvpriv` 是 APK asset 内的静态 C 可执行文件，由 boot installer 推送到 `/data/local/tmp/tekit` 后运行。
- daemon 角色：`adb`（shell 权限，Kotlin/app_process，可独立启动，可不在线）、`eng`（决策与生命周期中心，Kotlin/app_process，必须在线；正常由工程模式 App 以 uid 1000 启动，`adb shell` 启动时 uid 2000，root shell 启动时 uid 0）、`cmdsrv`（root，静态 C，由 eng 经工程模式 `cmd_skt` 拉起，非子进程；控制端允许 uid 0/1000/2000 + token）、`cmdsrvpriv`（静态 C，cmdsrv fork/exec 的子进程，setuid 到目标包 UID，每个包一个）。附属 daemon 顺从主 daemon 的生命周期。
- 没有 ROOT/ADB 工作模式：eng 的 uid 由启动方式决定，能力就是固定的 RPC 方法及其在目标系统上实际拥有的权限；不按模式分支。
- 不追求 capability-based 等过度抽象的权限模型；能力是按角色划分的普通 RPC 方法。
- eng 由 App 的 Accessibility 激活或 boot installer 在工程模式里拉起；拉起方式不在仓库内实现。eng 拉起 cmdsrv 的方式是固定的 `cmd_skt` 协议，接口保持可替换。

## 仓库与文档

- 目录：`android/`（Gradle 工程：`protocol` 协议与 RPC、`hidden-api` 隐藏 API 编译桩、`bridge` App↔eng AIDL、`daemon` 的 Kotlin eng/adb 与 `src/main/cpp` 静态 C cmdsrv/cmdsrvpriv、`mitm` 路由表与 MITM 代理、`mihomo` Go 内核与 JNI、`vpn` VpnService、`app` Compose App）、`boot/`（pnpm workspace：`catalog`、`network`、`installer` 三个独立 Node.js 项目，Vite 打包）、`data/`（运行时配置与 catalog 数据，与代码/发布包分离）、`docs/`（设计文档）、`tools/`（构建与 Codex 委派）。只有 Android 侧是 Kotlin；boot 侧全部是 Node.js。
- `docs/` 只放设计文档：设计意图、具体实现、子系统架构与被否决方案。不写开发日志、进度、测试通过数。改代码时同步改对应文档；文档描述现状，不追加历史。
- 私有构建物放 `develop/release`：`cert/`（TLS 证书）、`keystore/`（Android 签名）、`keystore.properties`、`out/`（构建输出）；整个目录不提交。
- 过程记录、实验证据放 `develop/tmp/`，不提交。

## 开发机与构建

- Android SDK：`%LOCALAPPDATA%\Android\Sdk`（platform 37、build-tools 37.0.0、NDK 30.0.16248370）。JDK 用 Android Studio 自带的 `C:\Program Files\Android\Android Studio\jbr`。Go 在 `C:\Program Files\Go`（mihomo 构建用）。sdkmanager 的包名含 `;`，在 Git Bash 里用 `--package_file=` 传。缺工具可直接用 winget / Windows sudo 安装。
- 构建：Android 在 `android/` 下 `./gradlew assembleDebug`；JVM 单测 `./gradlew :protocol:test`。App `minSdk` 是 28（Android 9），C daemon 由 AGP 的 CMake/NDK 构建（SDK 里需要 `cmake;3.22.1`），静态可执行文件进入 APK assets。项目根的 `node build.js all` 构建 APK、Vite bundle 并打出 `develop/release/out/tekit.tar.zst`（含 APK）；`node build.js android|boot|package` 分别构建。boot 侧依赖先 `cd boot && pnpm install`；目标机只需要 Node.js。三个项目只读 `data/config/*.json`，不接受命令行参数；证书、路由、下载前缀编译进代码。同一工程不要并发跑多个 Gradle 构建（会互相等锁）。
- 迭代时只跑相关模块的编译与测试，完整构建在一批结束时跑一次。
- 当前没有接入真机；模拟器镜像在 SDK `system-images/`（android-36 google_apis 可 `adb root`）。端到端验证用 AVD `tekit36`（android-36 google_apis x86_64，默认 `emulator-5556`）跑 `"C:\Program Files\Git\bin\bash.exe" tools/e2e/run.sh`（PowerShell 里的 `bash` 可能是 WSL，不能直接用）：构建安装 App 与 androidTest APK、按场景起停 daemon、逐场景输出 PASS/FAIL；不要动其他 AVD。默认 non-interactive，不使用 Computer Use 抢鼠标、键盘或切窗口。
- Python 用 `C:\src\depot_tools\python3.bat`；不用 WindowsApps 空别名。

## 委派（Codex）

- UI/UX 设计与架构设计之外的探索类、实现类任务可以直接交给 Codex；UI/UX 与架构设计由主对话完成。
- 委派时：主对话负责架构设计、接口契约、取舍、拆分、审阅、集成与 commit，不把核心架构决策委派出去；`docs/` 由主对话亲自撰写。用法、提示写法、并行与审阅要点见 [tools/codex/README.md](tools/codex/README.md)。
- 模型用 `gpt-6.2-sol`，使用 ChatGPT 桌面版自带的 Codex CLI（`tools/codex/run.sh` 自动定位）；不要升级或改用 PATH 上的旧 CLI。
- 不频繁询问进度；有独立工作继续推进，等待使用合理长超时，不忙轮询。
