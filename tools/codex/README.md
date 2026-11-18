# 使用 Codex 委派任务

UI/UX 设计与架构设计之外的探索类、实现类任务可以交给 Codex；设计、审阅、集成、`docs/` 与提交由主对话负责。本文记录怎样用好它。

## 运行

```sh
tools/codex/run.sh <task-dir> <name> [low|medium|high] [--resume <prior-name>]
```

- `<task-dir>` 放在仓库外（会话 scratchpad 或 `develop/tmp/`），里面写 `<name>.body.md`（任务正文）。脚本把 `preamble.md` + 正文 + `rules.md` 拼成 `<name>.prompt.md`，输出 `<name>.log`、`<name>.session`（会话 ID）和 `<name>.result.md`（Codex 的最终消息）。只读调查或纯操作任务用不到实现规则时，建一个空文件 `<name>.norules` 跳过 `rules.md`。
- 模型固定 `gpt-6.2-sol`。PATH 上的 Codex CLI 版本太旧、不认识这个模型；脚本通过 `Get-AppxPackage OpenAI.Codex` 定位 ChatGPT/Codex 桌面版自带的 `codex.exe`（可用 `$CODEX` 覆盖）。不要为此升级 CLI。
- 实际命令是 `codex exec -m gpt-6.2-sol -c model_reasoning_effort=<effort> -c project_doc_max_bytes=0 --dangerously-bypass-approvals-and-sandbox -o <result>`。`project_doc_max_bytes=0` 让它不读 `AGENTS.md`（那里的流程约定是写给主对话的，会干扰它）。
- 强度：实现、调查、真实运行验证用 `high`；机械操作用 `low`。
- **分阶段**：`--resume <prior-name>` 在同一会话里继续之前那次运行（同一 `<task-dir>`），把 `<name>.body.md` 作为下一条消息发出，不再拼 `preamble.md`，`rules.md` 照常追加（有 `<name>.norules` 则不追加）。审阅后让它修改时优先用 resume，省掉重新调查。
- 长任务在后台运行，等完成通知；不要轮询。偶发的 `model at capacity`、TLS 握手失败是服务端问题，原样重跑即可。
- 用 Write 工具写提示文件。Windows 上用 shell heredoc 或 `sed`/`node -e` 处理含反斜杠的路径时容易被转义吃掉，路径一律写成正斜杠。

## 写提示

Codex 会忠实完成字面任务，但不会多想。设计必须由主对话做完，再写进提示：

- **给决定好的目标**：模块划分、类名、状态枚举、错误约定、行为边界。不要写"考虑一下如何改进"。架构规格以 `docs/architecture.md` 为准，提示里指明要读的章节，并把只属于本任务的细节整段写进正文。
- **给根因和证据**：如果是修 bug，写清现象、日志原文、已确认的机制和 file:line，以及期望的修法。先让只读调查任务定位根因，再派实现任务。
- **写清 Owned paths**：允许改哪些文件，并说明哪些文件别人正在改。范围要包含集成点（Gradle 模块、Manifest、接线代码、测试），否则它会改到一半停下并报告"需要别人改"。
- **写清验证方式**：具体 Gradle 任务（如 `:daemon:compileDebugKotlin`、`:protocol:test`），只跑相关的，完整 `assembleDebug` 只在结尾跑一次。
- **要求简短报告**：改了什么（文件级）、做了哪些未指定的决定、什么没验证。

## 并行

- 按模块划分 Owned paths；同一模块里按包/文件划分。共享契约（`protocol`、`bridge` 的 AIDL）先由主对话定好，再分头实现；并行时明确告诉各方对方会怎么改。
- 同一 Gradle 工程的并发构建会互相等锁，但不会损坏；提示里允许等待，禁止 `--stop` 或删除 `.gradle/`、`build/`。
- 只读调查不占构建资源，可以和实现任务并行。

## 审阅

- 看 diff，不以它的报告为准。
- 常见问题：
  - 为了让测试通过，改动线格式或放宽解码。
  - 在通用层按方法名特判。
  - 用魔数代替已有的枚举。
  - 保守地留下兼容分支、写防御性注释、吞异常。
  - 改完不重跑受影响的编译与测试。
- 它可能把报告或临时文件写进仓库，提交前删掉。
- 多个组件分别实现后，必须派一个真实运行验证任务（模拟器）把它们一起跑通；编译通过不代表能协同工作。

## 文档

`docs/` 由主对话亲自撰写。Codex 可以搜集资料（只读，输出到仓库外），不负责写设计文档：它的文字偏防御性，堆砌限定语和测试计数。
