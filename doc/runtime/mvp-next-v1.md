# mvp-next-v1

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds.

This document must be maintained in accordance with [.agent/PLANS.md](/Users/mike/projs/main/grass/.agent/PLANS.md).

## Purpose / Big Picture

`doc/runtime/grass-runtime-v2-mvp.md` 已经证明 Grass 能让 Agent 创建、测试、加载并调用自己刚生成的 package。`mvp-next-v1` 要把这个“能力生成闭环”推进到“运行时感知闭环”：Agent 不再只执行一段硬编码的四步脚本，而是能读取当前 preset，通过 lens 感知 runtime，看到 notifications / package 状态 / 最近测试结果，只拿到当前 preset 允许的工具，然后完成一次显式触发的 heartbeat。

这份计划完成后，一个完全不了解仓库的人应该能观察到两个新行为。第一，`create-runtime` 会自动带上一个内建的 `grass.core` package、默认 preset 和基础 notifications / policies / events 状态。第二，调用一次手动 heartbeat 入口时，Codex 收到的 prompt 不再是固定字符串，而是运行时按 `preset -> lenses -> prompt -> dynamic tools` 组装出来的上下文；Agent 只能看到当前 preset 允许的 lens 和 tools，并能通过 `switch-preset` 改变下一次 heartbeat 的上下文。这里的“上下文切换”限定在同一个 runtime 实例内；JVM 重启后的完整恢复不属于本阶段验收范围。

## Progress

- [x] (2026-03-29 11:29Z) 阅读 `doc/runtime/grass-runtime-v2-design.md`、`doc/runtime/grass-runtime-v2-architecture-proposed.md`、当前 `src/grass/{runtime,grass}.clj` 与 `src/grass/execution/{tools,codex}.clj` 及现有测试，确认下一阶段应先做 `preset + lens + prompt assembly + manual heartbeat`，而不是直接引入 scheduler 或完整 hook engine。
- [x] (2026-03-29 11:29Z) 新建 `doc/runtime/mvp-next-v1.md` ExecPlan，明确本阶段范围、模块边界、验收方式和暂不实现的部分。
- [x] (2026-03-29 11:36Z) 根据 review 修正计划中的关键合同缺口：明确 heartbeat 每次都必须新建 thread、control state 在本阶段只要求单进程内持续存在、preset 本阶段只暴露 `grass.core` tools 而 package tools 仍通过 `grass.core/tool-call` 间接调用，并补全 builtin `grass.core` package record 的精确形状。
- [x] (2026-03-29 12:07Z) 实现 runtime control resources：`create-runtime` 现在会自动 bootstrap `grass.core` builtin package、4 个预定义 preset、notifications/policies/outbox 状态，并新增 `switch-preset!`、`runtime-inspect`、`enqueue-notification!`、`notify!` 等 facade。
- [x] (2026-03-29 12:07Z) 实现 perception plane：新增 lens resolver、字符级 context budget、prompt assembler，以及只暴露当前 preset 允许的 `grass.core/*` 工具的 heartbeat dynamic tool registry。
- [x] (2026-03-29 12:07Z) 实现 manual heartbeat runner、heartbeat demo 和离线自动化测试；`clojure -M:test` 已覆盖 builtin bootstrap、preset visibility、prompt assembly、reserved package protection 和 fake-turn heartbeat orchestration。

## Surprises & Discoveries

- Observation: 当前 runtime 已经支持 `lens` 和 `hook-handler` 注册，但整个仓库里还没有任何代码消费 `:lens-registry`。
  Evidence:
    [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 会重建 `:lens-registry`，但当前只有 [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 的固定 demo prompt，没有 prompt assembly 层。

- Observation: 当前 demo 把所有动态工具一次性暴露给 Codex，因此它证明的是“工具链路能跑”，不是“preset 决定 Agent 当前能做什么”。
  Evidence:
    [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 直接把 `(tools/exposed-tool-registry host-runtime)` 的全部 `:tool-definitions` 交给 `codex/thread-start`。

- Observation: `grass.execution.tools` 当前仍然是 MVP 风格的固定 meta-tool facade，不适合作为 heartbeat 时代唯一的动态工具入口。
  Evidence:
    [src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj) 的 `meta-tool-definitions` 只覆盖 `package-*` 和 `tool-call`，没有 `switch-preset`、`runtime-inspect`、`notify`，也没有按 preset 做裁剪。

- Observation: 现有测试已经足以证明 package lifecycle，但还没有任何一条测试覆盖“prompt 里应该出现哪些 lens 片段、哪些工具应该被隐藏”。
  Evidence:
    [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj) 只验证 create/test/load/tool-call 与 registries；仓库里没有 `preset_test`、`prompt_test` 或 `heartbeat_test`。

- Observation: 当前 Codex 集成把 dynamic tools 固定在 `thread-start` 调用时注入，所以如果 heartbeat 复用同一个 thread，`switch-preset` 将无法影响下一次 heartbeat 的可见工具集。
  Evidence:
    [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 在 `codex/thread-start` 时传入 `:dynamic-tools`，当前代码里没有后续更新 thread tools 的路径。

- Observation: 真实 Codex transport 不接受带 `/` 和 `.` 的 dynamic tool `name`，因此 heartbeat 需要为 `grass.core/*` tool-id 额外生成 transport-safe 名称。
  Evidence:
    2026-03-29 12:01Z 运行 `clojure -M:demo --mode heartbeat --preset coding --message "Inspect the runtime and decide the next action."` 时，服务端返回 `Invalid 'tools[49].name' ... Expected ... '^[a-zA-Z0-9_-]+$'`；修复后 heartbeat path 改为保留原始 `:tool-id`，并把 transport `:name` 映射为 `grass_core__package-test` 这类安全标识。

## Decision Log

- Decision: `mvp-next-v1` 只实现“单次手动 heartbeat”，不实现自动 heartbeat scheduler。
  Rationale: 当前最大的结构空洞在 perception 和 control 合同，而不是调度频率。先把一次 heartbeat 跑通，后续才能安全叠加 timer、notification queue 和调度策略。
  Date/Author: 2026-03-29 / Codex

- Decision: `grass.core` 以内建 package 的形式自动注入到 runtime，而不是继续把核心工具散落在 `grass.execution.tools` 的固定常量里。
  Rationale: v2 设计明确要求“内建能力也是 package”；如果下一阶段继续用硬编码列表，后续 preset、tool registry 与 runtime inspect 的语义会继续分叉。
  Date/Author: 2026-03-29 / Codex

- Decision: Preset 和 Policy 作为 runtime control resources 实现，不作为 package exports 存储。
  Rationale: 这与 [grass-runtime-v2-architecture-proposed.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-architecture-proposed.md) 的分层一致，也能避免 package 生命周期与治理资源耦合在一起。
  Date/Author: 2026-03-29 / Codex

- Decision: Context budget 在这一阶段只做一个确定性的、字符级的最小实现，不做 token-精度预算器。
  Rationale: 这一步的目标是建立 prompt assembly contract，而不是优化 prompt packing。字符级截断足以证明 preset+lens 流程真的存在。
  Date/Author: 2026-03-29 / Codex

- Decision: Manual heartbeat 的测试必须允许完全离线运行；真实 Codex 凭证只作为额外 smoke 验收，不作为自动化测试前提。
  Rationale: 仓库测试命令必须稳定、可重复，不依赖网络和外部账号状态。
  Date/Author: 2026-03-29 / Codex

- Decision: 每次 `run-heartbeat!` 都必须新建一个 Codex thread，并重新注入本次 heartbeat 对应的 dynamic tools；不得复用上一轮 heartbeat 的 thread。
  Rationale: 当前集成里 dynamic tools 绑定在 `thread-start`；只有“每次 heartbeat 一个新 thread”才能保证 `switch-preset` 影响的是下一次 heartbeat 的工具可见性，而不是一组过期工具。
  Date/Author: 2026-03-29 / Codex

- Decision: 本阶段只要求 control/perception state 在单个 runtime 实例内持续存在，不要求 JVM 重启后的完整恢复；跨进程持久化保留到后续阶段。
  Rationale: 现在的关键路径是把 heartbeat contract 建立起来，而不是同时引入 `state.edn` / `notifications.edn` / `policies.edn` 的完整持久化与恢复逻辑。若不先把这个边界写清，验收标准会自相矛盾。
  Date/Author: 2026-03-29 / Codex

- Decision: Preset 在 `mvp-next-v1` 里只直接暴露 `grass.core` tools；普通 package tools 仍通过 `grass.core/tool-call` 间接调用，不作为 heartbeat dynamic tools 直接暴露给 Codex。
  Rationale: 这样可以把“运行时治理面”和“领域能力面”分开，避免本阶段同时处理 package tool 的二次 schema 暴露、tool namespace 膨胀和 preset 组合复杂度。
  Date/Author: 2026-03-29 / Codex

- Decision: `grass.core` 是保留 package name；`package-create!` 不允许创建或覆盖 `"grass.core"`，并应返回结构化错误。
  Rationale: 本阶段把 builtin control plane 直接挂在 `:packages` 里；如果保留名不锁死，overwrite-friendly 的 package lifecycle 会允许 Agent 或用户把内建 runtime 能力整体覆盖掉。
  Date/Author: 2026-03-29 / Codex

- Decision: Heartbeat dynamic tools 对外保留稳定 `tool-id`（例如 `"grass.core/package-read"`），但实际传给 Codex transport 的 `:name` 必须使用安全映射（例如 `"grass_core__package-read"`）。
  Rationale: 真实 transport 校验不允许 `/` 和 `.` 出现在 tool `name` 中；如果坚持把 fully-qualified id 直接塞进 `:name`，真实 heartbeat smoke 会在发起 turn 前就失败。保留 `:tool-id` + safe `:name` 的双轨表示，可以同时满足运行时身份稳定性和 transport 约束。
  Date/Author: 2026-03-29 / Codex

## Outcomes & Retrospective

截至 2026-03-29 12:07Z，`mvp-next-v1` 的核心实现已经落地。`create-runtime` 现在默认带有 builtin `grass.core` package、preset registry、notifications/policies/outbox 状态；prompt assembly 会读取当前 preset 和 lens 输出组装 heartbeat 上下文；`run-heartbeat!` 支持离线注入 fake `:run-turn`，并在测试里证明本次 heartbeat 使用的是 runtime 生成的 prompt 和 preset-scoped dynamic tools，而不是旧 demo 的硬编码脚本。

本轮实现最重要的额外收获，是把“设计上稳定的 tool identity”和“真实 Codex transport 的 naming 约束”拆开处理：runtime 内部仍然使用 fully-qualified `tool-id`，heartbeat transport 则使用安全映射名。这样既保住了 v2 第一阶段的身份合同，也让真实 heartbeat path 不会在发送 dynamic tools 时直接被服务端拒绝。自动化验收目前以 `clojure -M:test` 为权威依据；真实 Codex smoke 仍然取决于外部凭证和网络状态。

## Context and Orientation

这是一个 Clojure 仓库。当前公开 runtime facade 在 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)。MVP 刚完成 package-centric state 重构：runtime 现在把 `:packages` 作为唯一 source of truth，并从中派生 `:tool-registry`、`:tool-short-name-index`、`:lens-registry` 和 `:hook-handler-registry`。`tool-call` 的主接口已经是 fully-qualified `tool-id`，例如 `"math.basic/adder"`。

当前 package lifecycle 能跑通，但 Agent 还没有真正“看到 runtime”。[src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 里的 demo 仍然向 Codex 发送一段完全预先写死的 prompt，让它顺序调用四个工具。所谓 “preset” 在本仓库里还不存在真正的数据结构；所谓 “lens” 虽然已经能被 package 注册到 `:lens-registry`，却没有任何 resolver 或 prompt assembler 去使用它们。

本计划里提到的几个词，定义如下。`Preset` 是“当前 heartbeat 应该启用哪些 lens 和哪些 tools”的控制资源；它本身不提供能力，只是引用。`Lens` 是一个把 runtime state 投影成 prompt 片段的函数，它不是顶层可调用工具。`Prompt Assembly` 是一层把多个 lens 输出、当前可用 tools、policies 和 agent directive 组合成一次 LLM 调用输入的过程。`Manual Heartbeat` 是一个显式调用的函数或 CLI，它只跑一次：读取 runtime、组装 prompt、发起一轮 Codex tool loop、把结果写回 runtime，然后结束；它不是后台线程，也不自己调度下一次运行。

本阶段还需要记住两个硬边界。第一，heartbeat 的“当前可见 tools”只包含 preset 允许的 `grass.core` tools，不直接暴露普通 package tools；Agent 若要调用某个 package tool，仍然通过 `grass.core/tool-call` 和 fully-qualified `tool-id` 完成。第二，本阶段的 runtime control state 只要求在同一个 JVM 进程、同一个 runtime 实例中持续存在；JVM 重启后的 state 恢复不属于本计划验收范围。

下一阶段涉及的仓库部分包括：

- [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)：现有 runtime facade，需要扩展 control/perception 所需的 state 与公开入口。
- [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj)：现有 runtime state helper，需要容纳 `:preset`、`:preset-registry`、`:notifications`、`:policies`、以及 builtin package bootstrap 结果。
- [src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj)：当前只提供固定 MVP meta-tools，后续需要保留兼容 facade，同时新增按 preset 裁剪的 heartbeat tool registry。
- [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj)：当前 demo 的宿主，后续应新增 heartbeat demo 或让现有 CLI 支持 heartbeat 模式。
- [src/grass/execution/codex.clj](/Users/mike/projs/main/grass/src/grass/execution/codex.clj)：Codex SDK 兼容层，manual heartbeat 会复用它初始化客户端和 thread。

## Plan of Work

### Milestone 1: 建立 v2 的 control resources 和内建 `grass.core`

这个里程碑结束后，runtime 不再只是 package store，而是开始具备 v2 所需的最小控制状态。用户可见结果是：`create-runtime` 返回的 snapshot 里除了 package registries，还会自动包含一个已加载的内建 package `grass.core`、一个默认 preset（建议是 `:home`）、预定义 preset registry、空 notifications、空或默认 policies。完成后运行测试，预期能看到对 `grass.core` 和 default preset 的明确断言。

首先新增 [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj)。这个 namespace 存放内建 lens 和 core tools 的真正实现，而不是只放 schema。至少实现以下 lens：`notifications`、`runtime-health`、`recent-activity`、`package-index`、`focus-package`、`test-results`、`runtime-overview`。至少实现以下 tools：`switch-preset`、`runtime-inspect`、`notify`，以及对现有 runtime facade 的 thin wrapper：`package-create`、`package-test`、`package-load`、`package-read`、`package-search`、`tool-call`。这些 wrapper 不应重写 package lifecycle；它们只负责把 `grass.core/*` heartbeat tool surface 转发到已经存在的 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 公开函数，例如 `runtime/package-create!`、`runtime/package-test!`、`runtime/package-load!`、`runtime/package-read`、`runtime/package-search`、`runtime/tool-call`。所有这些函数都应当遵守现有 package export 规则：lens 签名是 `(fn [runtime] -> string)`，tool 签名延续当前已加载 package tool 的 `(fn [ctx arguments] -> result)`。

随后新增 [src/grass/runtime/builtin.clj](/Users/mike/projs/main/grass/src/grass/runtime/builtin.clj)。它负责把 `grass.core` 组装成一个内建 package record，并在 `create-runtime` 时把它放入 `:packages`。不要通过 `package-create!` 向 `.grass-runtime/packages/` 写一份伪文件；这一阶段的目标是“语义上把内建能力视作 package”，不是模拟用户 package 的磁盘生命周期。具体做法是：构造一个规范化 manifest data map、一个 `:package/status :loaded` 的 package record、以及对应的 loaded exports，然后通过 `state/assoc-derived-registries` 一次性并入初始 runtime state。这个 builtin package record 必须完整满足当前 runtime contract，而不是只满足 registry rebuild 最小字段；因此至少要有 `:package/name "grass.core"`、`:package/version "0.1.0"`、`:package/description`、`:package/manifest`、`:package/files {}`、`:package/declared-namespaces ['grass.core]`、`:package/loaded-namespaces ['grass.core]`、`:package/loaded-exports ...`、`:package/status :loaded`、`:package/last-test nil`、`:package/created-at`、`:package/updated-at`。`package-read` 和 `package-search` 必须能正常返回它，而不是把它当成一个旁路对象。同时，`grass.core` 必须被视为保留 package name：`runtime/package-create!` 若收到 manifest `:name "grass.core"`，必须拒绝写入并抛出 `ex-info`，例如 `{:kind :grass/reserved-package-name :package "grass.core"}`。

新增 [src/grass/control/preset.clj](/Users/mike/projs/main/grass/src/grass/control/preset.clj)。它定义 4 个预定义 preset：`:home`、`:coding`、`:research`、`:planning`，采用 [doc/runtime/grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md) 中的默认配置。这里的 preset registry 是 runtime control resource，不是 package export。`create-runtime` 需要把 `:preset-registry` 和默认 `:preset :home` 写进 state。

同时新增 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj)。这一阶段只做最小 notification 数据模型和 helper：创建 notification、列出未处理 notification、标记 handled/dismissed。真正的异步队列和外部 ingestion 暂不实现，但 `notify` tool 至少要能把“给人类发一条消息”记录到 runtime event 和 outgoing notification sink 中；如果 runtime 创建时传入 host callback，可以把消息发出去，否则至少记录在当前 runtime state 的 `:outbox` 中。本阶段不要求把这些 control resources 落盘到 `notifications.edn` 或 `state.edn`。

最后更新 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 和 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj)。`create-runtime-state` 至少新增：

    :preset :home
    :preset-registry {...}
    :notifications []
    :policies []
    :outbox []

并且 `create-runtime` 需要自动 bootstrap builtin packages 与 presets。保留现有 `package-*` API，不在这个里程碑里破坏 MVP 行为。

### Milestone 2: 建 perception plane，让 runtime 真正会“看自己”

这个里程碑结束后，runtime 将首次具备“从 state 生成 prompt”的能力。用户可见结果是：调用 prompt assembler 能看到当前 preset 对应的 lens 输出、工具列表和 policies，并且切换 preset 后，同一个 runtime 的 prompt 片段和可用动态工具会发生变化。完成后运行测试，预期至少有一条测试明确断言 `:home` preset 看不到 `package-test`，而 `:coding` 可以看到。

新增 [src/grass/perception/lens.clj](/Users/mike/projs/main/grass/src/grass/perception/lens.clj)。它负责从 snapshot 中按名称解析 lens entries，并按 preset 中的 `:lenses` 顺序执行它们。若 preset 引用缺失 lens，应直接抛出结构化异常，而不是静默跳过，因为这会让 prompt 和 preset 配置长期漂移。

新增 [src/grass/perception/context_budget.clj](/Users/mike/projs/main/grass/src/grass/perception/context_budget.clj)。这里不要做 token 估算器；实现一个确定性的字符预算器即可：从前到后接纳 lens fragment，直到达到 `:max-chars`，超出后停止并附加一个简短的 `[truncated]` 标记。该 budgeter 的存在本身要进入测试，因为它定义了后续 prompt assembly contract 的一部分。

新增 [src/grass/perception/prompt.clj](/Users/mike/projs/main/grass/src/grass/perception/prompt.clj)。它至少提供两个入口：一个返回结构化 prompt model，另一个把它格式化成 Codex 需要的 developer instructions / user message / dynamic tools。结构化 model 至少包含：当前 preset、rendered lens fragments、visible tool definitions、policies、agent directive。这里的 visible tools 不是 `grass.execution.tools/exposed-tool-registry` 的全量，而是“当前 preset 引用的 `grass.core/*` tool ids”在 runtime tool registry 里的子集；普通 package tools 仍然只通过 `grass.core/tool-call` 被间接使用，Codex native tools 仍由宿主侧始终可用。

为了支撑这一步，新增一个专门的 heartbeat tool definition builder。推荐新建 [src/grass/execution/tool_defs.clj](/Users/mike/projs/main/grass/src/grass/execution/tool_defs.clj)，把 “runtime registry entry -> Codex dynamic tool definition + dispatch handler” 的转换放进去。`grass.execution.tools` 可以继续保留为 MVP 兼容 facade，但 heartbeat path 不应再直接依赖它那套硬编码固定列表。`mvp-next-v1` 里这个 builder 只需要覆盖 `grass.core` tools；普通 package tools 不作为 heartbeat dynamic tool definitions 直接暴露。

这个里程碑还要把 preset 的工具身份写死：preset 里的 `:tools` 存的是 fully-qualified core tool id，而不是短名。这样 `:coding` 里可以列 `"grass.core/package-create"`、`"grass.core/package-test"`、`"grass.core/package-load"`、`"grass.core/tool-call"`、`"grass.core/runtime-inspect"`、`"grass.core/switch-preset"`，避免再次引入短名歧义。不要把 `"math.adder/adder"` 这样的 package tool 直接放进 preset `:tools`；那是下一阶段才需要讨论的能力面暴露方式。

### Milestone 3: 实现单次 manual heartbeat，并证明它会用运行时 prompt 决策

这个里程碑结束后，仓库将第一次拥有一个真正的 agent loop 雏形。用户可见结果是：调用 `run-heartbeat!` 时，runtime 会读取当前 preset、组装 prompt、把当前 preset 允许的动态工具交给 Codex，执行一轮 tool loop，并把 tool calls、final response、preset 使用情况和 events 写回 runtime。完成后应有离线自动化测试，以及一条可选的真实 Codex smoke。

新增 [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj)。它提供一个主入口，例如：

    (run-heartbeat! runtime {:model "gpt-5.4"
                             :client-info {...}
                             :user-message "..."
                             :max-fragment-chars 12000
                             :run-turn nil})

默认路径使用真实 Codex client；测试路径允许通过 `:run-turn` 注入一个假的 heartbeat executor，从而离线模拟“LLM 选择了哪些工具、返回了什么文本”。每次调用 `run-heartbeat!` 都必须新建一个新的 Codex thread，并基于本次 assembled prompt 重新注入 dynamic tools；不得复用上一轮 heartbeat 的 thread。函数返回值至少包括：

    {:preset :coding
     :prompt-model {...}
     :tool-calls [...]
     :final-response "..."
     :events-appended [...]
     :runtime-state-after {...}}

这一步应复用 [src/grass/execution/codex.clj](/Users/mike/projs/main/grass/src/grass/execution/codex.clj) 的初始化逻辑，而不是重新造一个 Codex transport。把 `on-server-request` 从当前 [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 的 demo 私有函数中抽出来，改造成 heartbeat 可复用的 dispatch helper。

同时更新 [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj)。当前 `run-demo` 仍保留，用于验证 MVP；但应新增 heartbeat demo，比如 `run-heartbeat-demo`，或者让 CLI 支持 `--mode heartbeat`。这个 demo 不应再构造“按顺序执行四个固定步骤”的 prompt，而应该：

1. 预创建一个 host runtime。
2. 通过 `notify` helper 或直接写 notification，把一条消息放进 runtime，例如“请检查 math.adder package 当前状态并决定下一步”。
3. 显式设置 `:preset :coding`。
4. 调用一次 `run-heartbeat!`。
5. 打印本次 heartbeat 使用的 preset、渲染出的 lens 摘要、工具调用轨迹和 final response。

若 Codex 凭证存在，使用真实模型跑 smoke；若没有，离线测试仍是权威依据。

### Milestone 4: 用测试和文档把 v2 第一阶段合同锁死

这个里程碑结束后，任何后续贡献者都可以从测试直接读出 v2 第一阶段的硬约束。用户可见结果是：`clojure -M:test` 不仅继续覆盖 package lifecycle，也会覆盖 builtin package bootstrap、preset visibility、prompt assembly 和 manual heartbeat 的基本行为。

新增至少以下测试文件：

- [test/grass/runtime/core_test.clj](/Users/mike/projs/main/grass/test/grass/runtime/core_test.clj)：验证 `create-runtime` 后 `grass.core` 已处于 `:loaded`，并且导出了预期的 lens / tools。
- [test/grass/control/preset_test.clj](/Users/mike/projs/main/grass/test/grass/control/preset_test.clj)：验证 4 个预定义 preset 的 lens/tool 集合，特别是 `:home` 与 `:coding` 的差异。
- [test/grass/perception/prompt_test.clj](/Users/mike/projs/main/grass/test/grass/perception/prompt_test.clj)：验证 lens 渲染顺序、budget 截断、policies 始终进入 prompt、visible tools 会随 preset 变化。
- [test/grass/runtime/reserved_package_test.clj](/Users/mike/projs/main/grass/test/grass/runtime/reserved_package_test.clj)：验证 `package-create!` 与 `grass.core/package-create` 都会拒绝创建或覆盖 `"grass.core"`，并返回 `{:kind :grass/reserved-package-name :package "grass.core"}`。
- [test/grass/control/heartbeat_test.clj](/Users/mike/projs/main/grass/test/grass/control/heartbeat_test.clj)：通过 fake `:run-turn` 执行器，验证一次 heartbeat 真正使用了 assembled prompt 和 preset-scoped dynamic tools，并能记录 tool call events。

与此同时，按需更新 [doc/runtime/grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md) 和 [doc/intro.md](/Users/mike/projs/main/grass/doc/intro.md)，让文档里的当前状态不再停留在“只有 MVP”。不要在这个里程碑里扩 scope 到 scheduler 或 hook execution；文档更新只服务于已经实现的行为。

## Concrete Steps

以下命令都在 `/Users/mike/projs/main/grass` 目录执行。

1. 实现 Milestone 1 后，先跑测试，再直接查看初始 runtime snapshot 的关键字段。

       clojure -M:test
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime)] (println (pr-str (select-keys (rt/runtime-snapshot runtime) [:preset :preset-registry :notifications :policies]))) (println (pr-str (keys (:packages (rt/runtime-snapshot runtime))))))"

   预期第一行至少包含 `:preset :home`、非空 `:preset-registry`、空 `:notifications` 和空 `:policies`。第二行应能看到 `"grass.core"`。

2. 实现 Milestone 2 后，验证 prompt assembly 的结构和 preset 可见性。

       clojure -M:test
       clojure -M -e "(require '[grass.runtime :as rt] '[grass.perception.prompt :as prompt]) (let [runtime (rt/create-runtime)] (println (pr-str (prompt/assemble-prompt-model runtime {:max-fragment-chars 4000}))))"

   预期输出里能看到 `:preset :home`、`notifications` / `runtime-health` / `recent-activity` 相关 fragments，以及只属于 `:home` preset 的 visible tools。

3. 实现 Milestone 3 后，先跑离线自动化测试，再跑一次手动 heartbeat smoke。

       clojure -M:test
       clojure -M:demo --mode heartbeat --preset coding --message "Inspect the runtime and decide the next action."

   若 CLI 采用单独 alias，也可以替换成新增 alias，只要命令在计划落实时一并写入 `deps.edn`。预期输出里至少包含：当前 preset、rendered prompt 摘要、工具调用轨迹，以及最终响应。

4. 如果环境里配置了 Codex 凭证，再额外验证一个真实 heartbeat 会调用 preset-scoped tools。

       clojure -M:demo --mode heartbeat --preset coding --message "If math.adder is missing, create it; otherwise inspect it and report its status."

   预期 heartbeat 至少会调用 `grass.core/runtime-inspect`、`grass.core/package-search`、`grass.core/package-read`、`grass.core/package-create`、`grass.core/package-test`、`grass.core/package-load`、`grass.core/tool-call` 中的一部分，并且不会暴露不在当前 preset 里的工具。

## Validation and Acceptance

只有当下面这些行为都能被观察到时，`mvp-next-v1` 才算完成。

第一，runtime 创建后自动带上 `grass.core` 内建 package，并且这个 package 通过和普通 package 一样的 registry 路径把 core lenses 和 core tools 暴露出来。一个只看 `runtime-snapshot` 的人，应该能看到 `:packages` 中有 `"grass.core"`，并且 `:tool-registry` / `:lens-registry` 已经包含对应导出。

第二，preset 真正成为能力选择器。切换 `:preset` 后，prompt assembly 输出的 lens fragments 和 visible dynamic tools 都会发生变化；例如 `:home` 里不应直接看到 `grass.core/package-create`、`grass.core/package-test`、`grass.core/package-load` 这类 package 维护工具，而 `:coding` 应该看到它们。这些 `grass.core/package-*` 和 `grass.core/tool-call` 都是对现有 runtime facade 的 wrapper，不是新的底层 lifecycle 实现。

第三，`grass.core` 作为 builtin package 必须受到保留名保护。调用 `grass.core/package-create` 或底层 `runtime/package-create!` 试图创建/覆盖 `"grass.core"` 时，runtime 必须拒绝，并返回带有 `:kind :grass/reserved-package-name` 与 `:package "grass.core"` 的结构化错误。

第四，prompt assembly 不是静态字符串。它必须由当前 preset、runtime state、notifications、policies 和 visible tools 共同构成，并且保留一个最小但确定性的 context budget 合同。

第五，manual heartbeat 运行一次时，Agent 拿到的是 runtime 组装出的 prompt 和当前 preset 允许的动态工具，而不是仓库里某段硬编码顺序脚本。一次 heartbeat 至少要能返回 final response、记录 tool calls，并把相关 event 写回 runtime。若 heartbeat 中调用了 `switch-preset`，该切换应在当前 runtime state 中生效，并影响下一次 heartbeat；当前这一次 heartbeat 的 dynamic tools 不会被中途热更新。

第六，整个阶段的自动化验收是 `clojure -M:test` 零失败，并至少包含 builtin bootstrap、preset visibility、prompt assembly、reserved package protection 和 manual heartbeat 五类测试。额外的真实 Codex smoke 是推荐项，不是唯一验收依据。所有这些验收都以“同一个 runtime 实例内”的连续行为为准，不要求 JVM 重启后恢复到相同 control state。

## Idempotence and Recovery

这一阶段的大多数步骤都应该是幂等的。重复调用 `create-runtime` 只是构造一个新的内存 runtime；重复组装 prompt 只读 state，不会产生副作用；重复执行同一条离线 heartbeat test 也不应依赖外部网络状态。

`grass.core` bootstrap 的实现必须防止重复注册。如果代码路径里可能多次调用 builtin bootstrap helper，它应当以 package name 为键覆盖同一个 `"grass.core"` package record，而不是不断追加重复 package 或 duplicate registry entries。

manual heartbeat smoke 如果使用真实 Codex 凭证，最安全的重试方式是创建一个新的 runtime 再运行一次，而不是复用一次已经被 Agent 改写过的运行时。这样可以排除前一次 heartbeat 留下的 notifications、events 或 current-package 状态干扰。

如果中途发现 preset 配置、core package export ids 和 heartbeat tool builder 的命名体系不一致，优先统一 tool identity，再继续写 prompt assembly。不要先在三个地方各自做字符串转换，否则后续切换 preset 时会同时出现“看得到但调不到”和“调得到但 prompt 里没列出”的双重漂移。

## Artifacts and Notes

本阶段结束后，一个成功的 prompt model 片段应接近下面的结构：

    {:preset :coding
     :lens-fragments
     ["[notifications]\n- human: Inspect math.adder"
      "[package-index]\n- grass.core\n- math.adder"
      "[focus-package]\ncurrent-package: math.adder"
      "[test-results]\nmath.adder last-test: passed"]
     :visible-tools
     [{:name "grass.core/package-read" ...}
      {:name "grass.core/package-test" ...}
      {:name "grass.core/package-load" ...}
      {:name "grass.core/tool-call" ...}
      {:name "grass.core/runtime-inspect" ...}
      {:name "grass.core/switch-preset" ...}]
     :policies []
     :agent-directive "You are operating inside preset :coding. Decide the next action based on the rendered runtime context."}

一次成功的 heartbeat 返回值应接近下面的形状：

    {:preset :coding
     :tool-calls [{:name "grass.core/package-read" ...}
                  {:name "grass.core/runtime-inspect" ...}]
     :final-response "math.adder is loaded and exports math.adder/adder."
     :events-appended [{:event/type :heartbeat-start ...}
                       {:event/type :tool-called ...}
                       {:event/type :heartbeat-finished ...}]}

## Interfaces and Dependencies

本次实现不引入新的第三方依赖，继续使用 [deps.edn](/Users/mike/projs/main/grass/deps.edn) 里现有的 Clojure 与 codex-sdk 依赖即可。这里真正需要稳定下来的，是 v2 第一阶段的内部接口。

在 [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj) 中定义至少等价于下面行为的函数：

    (notifications-lens runtime-snapshot) => string
    (runtime-health-lens runtime-snapshot) => string
    (recent-activity-lens runtime-snapshot) => string
    (package-index-lens runtime-snapshot) => string
    (focus-package-lens runtime-snapshot) => string
    (test-results-lens runtime-snapshot) => string
    (runtime-overview-lens runtime-snapshot) => string

    (switch-preset-tool ctx {:keys [preset]}) => {:preset ... :switched true}
    (runtime-inspect-tool ctx {:keys [path]}) => EDN-friendly value
    (notify-tool ctx {:keys [message level]}) => {:queued true ...}

    ;; thin wrappers around existing runtime facade functions
    (package-create-tool ctx {:keys [files]}) => delegates to grass.runtime/package-create!
    (package-test-tool ctx {:keys [package]}) => delegates to grass.runtime/package-test!
    (package-load-tool ctx {:keys [package]}) => delegates to grass.runtime/package-load!
    (package-read-tool ctx {:keys [package]}) => delegates to grass.runtime/package-read
    (package-search-tool ctx {:keys [query]}) => delegates to grass.runtime/package-search
    (tool-call-tool ctx {:keys [tool-id tool-name arguments]}) => delegates to grass.runtime/tool-call

在 [src/grass/runtime/builtin.clj](/Users/mike/projs/main/grass/src/grass/runtime/builtin.clj) 中定义至少等价于下面行为的 helper：

    (builtin-package-records) => {"grass.core" package-record}
    (bootstrap-builtins state) => state-with-grass-core-and-derived-registries

其中 `package-record` 必须是当前 runtime contract 的完整 record，而不是简化对象，至少满足：

    {:package/name "grass.core"
     :package/version "0.1.0"
     :package/description "Grass core runtime capabilities"
     :package/manifest {...}
     :package/files {}
     :package/declared-namespaces ['grass.core]
     :package/loaded-namespaces ['grass.core]
     :package/loaded-exports {:tools [...] :lenses [...] :hook-handlers []}
     :package/status :loaded
     :package/last-test nil
     :package/created-at "..."
     :package/updated-at "..."}

在 [src/grass/control/preset.clj](/Users/mike/projs/main/grass/src/grass/control/preset.clj) 中定义至少等价于下面行为的接口：

    (default-presets) => {:home {...} :coding {...} :research {...} :planning {...}}
    (resolve-preset snapshot preset-id) => preset-map or throw
    (switch-preset! runtime preset-id) => {:preset preset-id :switched true}

在 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj) 中定义至少等价于下面行为的 helper：

    (enqueue-notification! runtime {:type ... :source ... :content ...}) => notification
    (unread-notifications snapshot) => [...]
    (mark-notification! runtime notification-id new-status) => updated-notification

在 [src/grass/perception/lens.clj](/Users/mike/projs/main/grass/src/grass/perception/lens.clj) 中定义至少等价于下面行为的 helper：

    (resolve-lens-entries snapshot preset) => [lens-entry ...]
    (render-lens-fragments snapshot lens-entries) => [{:name ... :text ...} ...]

在 [src/grass/perception/context_budget.clj](/Users/mike/projs/main/grass/src/grass/perception/context_budget.clj) 中定义至少等价于下面行为的 helper：

    (apply-budget fragments {:max-chars n}) => {:fragments [...] :truncated? boolean}

在 [src/grass/perception/prompt.clj](/Users/mike/projs/main/grass/src/grass/perception/prompt.clj) 中定义至少等价于下面行为的接口：

    (assemble-prompt-model runtime {:max-fragment-chars n}) => {:preset ... :lens-fragments ... :visible-tools ... :policies ... :agent-directive ...}
    (prompt-model->codex-turn prompt-model) => {:developer-instructions ... :user-message ... :dynamic-tools [...]}

在 [src/grass/execution/tool_defs.clj](/Users/mike/projs/main/grass/src/grass/execution/tool_defs.clj) 中定义至少等价于下面行为的 helper：

    (visible-tool-definitions runtime preset) => [{:name ... :description ... :input-schema ... :handler ...}]

这里的 `preset` 输入只解析 `grass.core/*` 工具引用；若 preset 引用了非 `grass.core/*` tool id，本阶段应直接抛结构化异常，而不是试图自动暴露 package tools。

这里的 `:name` 必须使用稳定 fully-qualified identity，例如：

    "grass.core/package-read"
    "grass.core/switch-preset"

对 `mvp-next-v1` 而言，`visible-tool-definitions` 的输出只应覆盖 `grass.core/*` 这类控制面工具；`"math.adder/adder"` 仍然是通过 `grass.core/tool-call` 的 `:tool-id` 参数被间接引用，而不是直接出现在 heartbeat dynamic tools 里。

在 [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj) 中定义至少等价于下面行为的接口：

    (run-heartbeat! runtime {:model "gpt-5.4" :user-message "..." :max-fragment-chars 12000})
    => {:preset ...
        :prompt-model ...
        :tool-calls ...
        :final-response ...
        :events-appended ...
        :runtime-state-after ...}

并且该函数必须满足：

    ;; each heartbeat creates a fresh Codex thread
    (not (identical? (:thread first-run) (:thread second-run)))

这里的 thread identity 不一定要暴露给最终用户返回值；测试也可以通过注入 spy/stub `:run-turn` 或包装 `codex/thread-start` 来断言“每次 heartbeat 一个新 thread”。

如果需要离线测试，`run-heartbeat!` 应接受一个可选注入：

    :run-turn (fn [{:keys [developer-instructions user-message dynamic-tools on-server-request]}] => {:tool-calls ... :final-response ...})

这样 [test/grass/control/heartbeat_test.clj](/Users/mike/projs/main/grass/test/grass/control/heartbeat_test.clj) 就可以完全绕过网络，直接验证 heartbeat orchestration 合同。

Revision note: 2026-03-29 / Codex. 根据 review 修正了 4 个关键合同：明确每次 heartbeat 必须新建 thread、把 control state 的持久化边界限制在单 runtime 实例内、规定 preset 在本阶段只直接暴露 `grass.core` tools，以及补全 builtin `grass.core` package record 的精确形状。这样可以避免实现时在 thread 复用、tool exposure 和 builtin package 结构上产生多条岔路。

Revision note: 2026-03-29 / Codex. 计划已更新为“实现进行中”状态：补记了 builtin/preset/perception/heartbeat 已完成的进度，记录了 Codex transport 对 dynamic tool 名称的约束，并把最终采用的 `tool-id + transport-safe name` 双轨表示写入 Decision Log，方便后续贡献者继续扩展真实 heartbeat smoke。
