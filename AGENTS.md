# tekit agent 工作约定

本文件是本项目的 agent 工作方式。root agent 与所有 subagent 都适用。
产品事实以 `docs/` 和当前代码为准；代码、提交与发布规则以本文件为准。
编码任务同时遵守文末的 [Engineering principles](#engineering-principles-for-coding-tasks)。

## 0. 按完整目标推进

- 用户要求设置 goal 时，以完整交付目标建立或更新 goal，写明优先级、验收条件和已知限制。分阶段持续实施、审查、简化、验证和同步文档，直到逐项验收完成。单次构建、某个 agent 收尾或一轮 smoke 通过只说明对应部分的结果。
- 用户在执行中询问进度或原因时，先简短回答，再继续推进。用户要求暂停时立即暂停，收到继续指令后从当前阶段接续。新要求调整相应范围和优先级，保留其余已确认目标。
- 某条路径受阻时，核对实际调用链和已有证据。排除走不通的路径，改走可行路径，同时推进不依赖该阻塞的工作。只有剩余工作确实需要用户决策、授权或外部条件时才停下，说明具体阻塞与未完成项。
- 以接手者能直接看懂的职责划分为准。审查角色、状态所有者和模块边界，合并重复判定，删掉失效路径。用最简单的完整实现解决当前问题，避免为不可达情形反复核验、预留抽象或搭建额外基础设施。

## 1. 目录边界

- 只读当前项目目录，以及任务明确需要的参考资料；项目外的旧 tekit `android/`、`boot/` 只在任务明确要求时读。
- 禁止在 Desktop、用户目录、`C:\` 或全盘做递归查找。
- 禁止读不相干的目录或其他项目。
- 需要范围外文件时，先说明路径和用途，不自行扩大搜索。
- subagent 的 prompt 必须写清允许读写的路径。
- 未经用户明确要求，不启用 NTFS 压缩，不修改卷、目录或文件的压缩属性。磁盘不足时报告实际缺口，只清理可确认归属本次任务且已用完的临时产物。

## 2. 任务拆分与 subagent

- 大型或复杂任务分阶段交给 **Sol High** subagent（`gpt-6.2-sol`，推理等级 `high`）实施。root 负责拆分任务、明确契约、安排依赖顺序、审查、串行构建和最终集成。模型或推理等级按用户最新指定执行。
- root 可以直接搭小骨架、做小修复、运行构建和测试、提交改动。审查发现的简单问题可以就地修复，大块实现或返工交给对应 subagent。
- 优先延续已有分工，按业务链或模块复用对应的 agent。模拟器和设备 smoke 交给专门的测试 agent，产品实现、架构审查和文档继续由各自的 agent 负责。
- 两种切法：
  - **按业务切面（意图）**：一个 subagent 负责一条业务链的完整性与一致性，适合梳理和 review；可以在链上跨模块读，输出以结论、缺口、证据为主。
  - **按架构位置**：一个 subagent 负责一个模块/边界内的实现；不要在多个模块间跳来跳去。
- 并行条件：
  - 相关模块的 contract 已经明确；
  - 实现顺序没有依赖或冲突；
  - 两个 subagent 不会改同一文件/同一状态所有者。
- 不满足并行条件时一律分 phase；前一个 phase 的接口和构建稳定后再开下一个。
- 同一工程的 Gradle 构建和 Gradle 测试由 root 串行执行。已构建产物的设备验证按第 5 节与独立开发并行。
- subagent 同样遵守目录边界、备忘录、文档现状和构建规则。

## 3. 备忘录与待办

- root 认为值得记录的（分析、契约草稿、待办、上下文摘要、实验结论）统一放项目内 `develop/tmp/`。
- 这些不是验收报告，也不是 `docs/` 文档；只给 agent 在遗忘、上下文失真、不清晰时自己读。
- 子代理的备忘录同样放 `develop/tmp/`，不写进 `docs/`。
- `develop/tmp/` 不提交。

## 4. 先规划，再修改

跨模块、契约、架构、数据迁移、发布格式、权限/状态所有者这类修改，先做详细架构规划和业务链梳理，说明：

- 目标与非目标；
- 涉及模块、状态所有者、契约；
- 分 phase 的顺序与并行条件；
- 验证方式；
- 风险与回退边界。

新方案在修改前向用户确认。用户已明确要求或已确认的架构、破坏性变更、阶段顺序和实施范围，按该决定直接推进。常规实现细节自行处理，只有实质改变已确认范围、契约或风险时才重新提出相应决策。小范围、低风险、契约明确的修复可以直接做。范围拿不准时先梳理影响。

用户明确指定破坏性升级和迁移边界时，直接按目标契约实现，只保留要求的迁移基础设施。不要自行添加兼容层、旧数据接管或双轨运行路径。

## 5. 多 agent 等待与集成

- root 在等待期间继续安排独立工作，不接管或重复实现已委派的任务。没有可并行项时用较长超时耐心等待（例如 `wait_agent` 的 `timeout_ms: 1200000`）。超时后检查实际状态，避免频繁轮询或为索取进度中断 agent。
- **smoke 与开发并行。** 启动前固定本轮被测 APK、测试 APK 和其他实际输入，记录对应代码版本及未提交差异。后续构建可能覆盖这些文件时，先将本轮产物复制到 `develop/tmp/` 下的独立目录，让设备 agent 只使用该副本。
- smoke 运行期间，凡是无需等待该结果、契约明确且不影响本轮输入的实现、审查、文档和下一批构建都继续推进。只让依赖该结果的步骤等待。保持 Gradle 串行，避免同时启动多个模拟器实例。
- 每批完成后，root 审查最终 diff，串行运行相关构建和测试，核对设备日志、产物及覆盖范围。smoke 结果只归于实际测试的产物，后续变更触及被测行为时，对新产物重跑对应验证。subagent 的结论不能替代 root 验收。

## 6. 汇报与中断

- **只有 root 负责中途汇报。** 每次派发或续派任务都明确要求 subagent 除非被中断，否则只在 final wrap up 时一次性汇报，不发中间进度、消息或阶段小结。收尾说明实际改动、检查结果、未验证范围和阻塞。
- root 简短报告有实质变化的进展、关键发现、方向调整或需要用户决定的问题。用户询问整体进度时，按完整目标逐项说明已实现、已验证、尚缺什么和下一步，不能只汇报当前 smoke 或单个 agent 的工作。
- 区分已知事实与推测。回答耗时问题时依据实际记录，缺少记录就说明无法精确统计。最终交付独立说明结果、重要假设、验证范围与遗留问题。

## 7. 文档与注释

文档和注释只描述当前事实/行为：

- 不写“不再 / 以前 / 旧方案 / 改成 / 仍然 / 之前”这类只有知道修改过程才成立的否定对比；
- 不写修改过程、未采用方案、临时决定、测试通过数、日期、进度；
- 不写“实测/当时”这类会过期的描述；必要保留的兼容路径只写用途和边界；
- 文档按业务语义分组，不按改动轮次或文件清单组织；
- 使用[术语表](docs/glossary.md)中的准确名称，区分产品界面用语和 Android 平台概念。用户要求整体重写时，按业务链和文档分层重组全文，并核对依赖表、入口和交叉引用；
- 路径、命令、配置、进程名、字段以当前代码/产物为准；同一事实全仓一致；
- primitive 只写接口/格式/调用形状/OEM 坑；实现选择、路径、状态机放在架构/流程文档；
- primitive 自包含：被其引用的最小响应数据、策略样例、固定响应体和平台策略资产属于 primitive 本身，必须随 primitive 保留并可直接用于重建对应实现（例如 rewriter）；不得仅因其他目录存在同名文件就删除、去重或改成外部引用；
- 改完自检：相对链接可解析、命令可执行、配置示例是代码实际接受的形状、没有旧字段/旧版本号残留。

## 8. 验证、提交与发布

- 区分编译、单测、真机/模拟器运行；旧路径的结果不能替代新路径验证。
- 设备矩阵优先 AOSP Android 9（API 28）。报告实际使用的镜像和 API 级别，区分纯 AOSP、Google APIs 与 OEM 真机。OEM 接口可在测试中用行为等价的替身隔离，明确替身覆盖的行为与尚需目标设备验证的部分。
- 本机模拟器有崩溃和冻结风险。优先复用项目的[模拟器运行器](docs/implementation/emulator.md)，使用隔离的临时数据、有限超时和定向清理。遇到反复卡死时保留证据，将排查交给设备 agent，主线继续开发与可独立执行的验证。
- 每批独立验收、独立提交。某阶段失败时，将修复或必要的代码回退限定在该阶段，保留其他已验收工作和用户改动。
- 自动提交与推送：一批改动完成、相关构建/测试通过并看过 diff 后，root 直接提交并推送到当前分支的远端同名分支，不需要再询问用户。
  - 一个提交只含一个主题，信息沿用 `feat:` / `fix:` / `docs:` / `version:` 前缀；只暂存本次任务的文件，工作区里不属于本次任务的改动不提交，并告知用户。
  - 构建或测试失败、任务未完成、用户要求先不提交时，不提交也不推送。
  - 推送被拒绝时先 fetch 并 rebase，重新验证后再推送；有冲突且无法确定取舍时停下来询问用户。
  - subagent 不提交、不推送，由 root 统一处理。
  - 自动推送只针对分支提交，不包括 tag、release、版本号变更和合并到其他分支。
- 不 force push，不提交凭据、日志、构建产物或临时文件。
- 版本号变更、上传、覆盖已有 release 必须由用户明确要求；构建完成不等于可以上传。
- 用户只说“构建”时，默认按 [docs/implementation/release.md](docs/implementation/release.md) 的 Build and package 执行完整 release 打包（`node tools/release/package.js`），产物在 `develop/release/out/`；构建不等于发布：不创建或上传 GitHub/Gitee release，不推送 release 资产，不改版本号。只有用户明确说“发布/上传”才执行文档里的上传步骤；明确说“只编译/只 assembleRelease”才只跑 Gradle。

## 9. subagent 任务模板

每个 subagent 任务至少包含：

```text
目标 / 业务链：
允许读写的路径：
已有契约 / 状态所有者：
不在范围内：
验收方式（构建/测试/产物）：
并行 / 顺序约束：
汇报约束：除非被中断，否则仅在 final wrap up 时汇报，禁止发送中途进度或消息。
```

派发和续派时写清对应模块及可写文件、与其他 agent 的分工、由 root 执行的验证。设备任务指明固定产物、镜像、测试范围和允许操作的实例。所有 subagent 同样遵守目录边界、`develop/tmp/` 备忘录、文档现状、构建、提交与汇报规则。

## 10. 跨边界接口与概念命名

- 设备端实现直接调用相应的 Android API 或系统服务接口。资料中用 `pm grant` 等 CLI 演示操作时，使用命令背后的接口。主机部署和设备测试中的命令示例不能直接搬进产品代码。
- 跨边界的 imperative 接口（App→daemon、main↔managed、系统服务等）默认采用最简单直接的调用形状：调用方只表达目标操作和必要参数，内部顺序、清理、失败处理、异步收尾全部由 callee 调度。不要设计让调用方选择内部步骤或计划的协议。
- 只有需要频繁双端互动、协商或另一端配合的接口（例如 VPN fd/owner、双端状态同步）才做专门的握手或状态机设计；不要把这套复杂度套到一次性销毁、恢复、更新等 imperative 操作上。
- 不同边界或不同语义的操作必须分别命名、分别建模，不能共用一个总称。销毁、清理应用、恢复设置、删除 profile、更新等动作按实际语义命名；不要都叫 `teardown`，也不要使用 `teardown.main`/`teardown.managed` 或共用的 `TeardownResult`/`TeardownStep` 等类型。
- 结果、失败类型和 UI 文案随操作语义分开。一个操作的结果只描述该操作；callee 的内部阶段由日志或错误消息承载，不作为调用方选择的 step 列表公开。
- 命名以当前概念为准，不复用历史总称承载新语义，避免隔代混淆。

## 11. 文档 skill 与修改约定

- 由于是系统修改项目，因此只有 Primitive 能用的，你才能用。
- 文档必须严格分层，分为 Primitive（你能做什么）、Idea 构想（意图 + 大致的拼法）、架构（与思路相对，思路是一个链条，架构是立体的）、实现（接口约定、升级注意、代码路径）。
  - 按“一个产品的每个维度”组织。
  - 图示标注：构想 → 什么招数效果（Intent）；架构 → 思路（一句话思路）。
- 概念设计/文档编写技巧：不要将看似一致（直觉上相同）、但实质不同的东西混用一个名称，容易误解。实质不同：在代码中的地位不同，做的事情完全是两个代码路径。
- 接受用户的缩略化表达。
- 修改时注意区分：什么改过、什么没改过，什么可以参考，什么不值得；特别是改了一半时，认清旧状态（现状）；有没有已经踩过的坑可以参考，哪个更优先。
- Side note：为什么要做严格约定呢？宁愿增加每一步的繁琐程度，避免滚雪球。

# Engineering principles (For coding tasks)

- **Understand before changing; scope to blast radius.** Inspect the code,
  contracts and conventions the change touches, expanding wider when
  dependents, dependencies or risks require it; rely on documented
  standard-library behavior rather than inspecting runtime internals. Resolve
  routine details independently; surface consequential uncertainty rather than
  silently guessing.
- **Choose the simplest complete solution.** Implement the current requirement
  fully and directly with existing capabilities, adding abstractions,
  configuration or extension points when a current requirement needs them.
  Avoid defense-for-defense spirals: if a defensive wrapper or test harness
  starts needing its own recovery state machine, quarantine or meta-tests,
  simplify the guard instead of stacking layers on it. When using TDD, refactor
  after
  green when warranted, rerun affected tests, and simplify before review.
- **One owner; derive mirrored state.** Check whether existing state already
  determines a new field or flag; derive display status and generated text from
  authoritative inputs instead of syncing copies. Preserve independent
  authority, immutable history (e.g., saved run configs), external contracts,
  and caches whose consistency cost is justified and stated. Reuse definitions
  (e.g., labels, messages, calculations) when meaning, source and lifetime
  match; keep them separate when those differ, even if values look identical.
- **Trust by data provenance, not project size.**
  - External data (e.g., network/URLs, third-party files, archive entries, CI
    metadata, model output) is untrusted at every scale: validate at entry,
    contain paths, use data-only deserializers, bound timeouts and resource
    quotas at service or I/O boundaries (without inventing magic-number caps
    inside leaf helpers), and guard against SSRF when a service, privileged
    component or automatic fetch (e.g., previews, agent tools) follows untrusted
    URLs.
  - Keep regardless of provenance or outer checks: parameterized queries,
    argument-array exec, context-aware output encoding or HTML sanitization,
    and authorization with tenant scope at data access or mutation.
  - Treat local host, user-owned storage and private callers as non-adversarial
    unless running with elevated privilege, in shared temp dirs or under an
    explicit threat model: validate persisted files for corruption or schema
    errors on load, while skipping local-user anti-tamper checks, unverified
    runtime version gates, symlink bans and arbitrary caps on trusted data.
- **Validate once per invariant; synchronize real concurrency.** Enforce
  documented public API preconditions without narrowing valid caller inputs;
  once a specific invariant is enforced at runtime
  (beyond erased type annotations) and nothing can mutate or alias it before
  use, trust it across internal layers until crossing a privilege boundary.
  Synchronize shared mutable state and handle cancellation and staleness where
  the system's execution model overlaps threads, async tasks, workers,
  processes or replicas (a local CLI needs none unless parallel runs share
  state, e.g., `make -j`). Put timeouts on external and network waits. Remove a
  check as unreachable only when local control flow or runtime-checked types
  (excluding unchecked casts) prove it, or after verifying all callers of an
  internal symbol (caller search alone cannot prove unreachability for exported
  APIs, reflection or dynamic dispatch).
- **Expose failures cleanly; protect state and dispatched effects.**
  - Handle boundary and real OS/I/O/network errors with always-on paths, never
    strippable assertions (Python `-O`, C `NDEBUG`, Java/Swift `assert`) or
    server-crashing panics on request input.
  - Guard destructive actions: never overwrite unreadable user data, replace
    critical files atomically, and verify ownership before deleting or killing
    targets matched by name, glob, path or PID.
  - Match failure scope to runtime: services fail the affected request/job with
    safe errors and secret-free logs (exiting the process only on bad startup
    config or corrupted process state); interactive apps surface errors and
    preserve user work; CLIs, batch jobs and research runs fail fast unless
    per-item error collection is part of the contract.
  - Prefer types for internal invariants; use runtime checks (always-on outside
    hot loops) for non-obvious invariants whose violation would silently
    corrupt results (e.g., tensor shapes, unexpected NaN/inf, conservation,
    split disjointness), without fallback branches or repeating what types and
    immediate callers guarantee.
  - Never mask defects by swallowing errors, coercing required values or
    invalid outputs (including `NaN`) to defaults, silently stripping or
    repairing invalid fields, or returning silently on broken preconditions.
    Catch errors to handle them, clean up resources or wrap context before
    propagating.
  - Never re-check preconditions or roll back to undo a dispatched irreversible
    side effect, or fall back by silently changing destination, precision or
    configuration. On uncertain dispatch, query status, require explicit choice
    or retry only with an idempotency key; bounded retries on idempotent calls
    and contract-required observable degradation are fine.
- **Keep changes focused; change unreleased contracts directly.** Remove
  obsoleted code and imports; include adjacent cleanup needed for coherence and
  leave unrelated code alone. Respect contracts used by a published release,
  deployed consumer, live production data or active experiment artifacts (name
  the obligation beside any kept upgrade path). Change unreleased formats and
  APIs directly without shims, checking tags or consumers when altering a
  persisted format or external interface whose status is unclear.
- **Test real behavior.** Prefer public interfaces and extend existing
  scenarios over parallel fixtures. Consolidate duplicate same-layer tests
  while keeping distinct cases, regressions and security/integration
  boundaries. Retire superseded or implementation-restating tests (compiling or
  preserving test count does not justify keeping one), and avoid constructing
  synthetic states that no caller, external input or I/O/crash fault can
  produce.
- **Ground findings in reachable paths.** Treat a "what if X" without a
  concrete end-to-end trigger path (e.g., real input, concurrent actors in the
  supported runtime, duplicate delivery past existing dedup, I/O failure or
  crash) as a hypothesis rather than a reason for a "just-in-case" branch. In
  reviews, report reachable bugs/exposures (with trigger path) and harmful
  over-defense as defects; ask what would confirm a security or data-loss path
  that depends on unseen code; omit other hypotheses unless risk analysis is
  requested, and never report unproven hypotheses as prioritized findings.
- **Verify proportionately; report without boilerplate.** Run proportionate
  checks and complete agreed verification (simplicity does not justify skipping
  them); reuse passing evidence only when nothing it depends on changed. Keep
  reports concise: state checks run with outcomes, any material
  skipped/unverified scope, and assumptions made instead of speculative
  branches, omitting inapplicable categories.
