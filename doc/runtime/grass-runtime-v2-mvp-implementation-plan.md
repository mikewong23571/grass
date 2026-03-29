# mvp-impl

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds.

This document must be maintained in accordance with [.agent/PLANS.md](/Users/mike/projs/main/grass/.agent/PLANS.md).

## Purpose / Big Picture

`doc/runtime/grass-runtime-v2-mvp.md` 定义的不是“把代码拆得更漂亮”，而是一个用户可观察的最小闭环：Agent 能搜索已有 package，提交一个完整 package spec，运行测试，加载导出项，调用刚加载出来的 tool，观察结果，再继续覆盖同一 package 版本完成下一轮修复。这个闭环一旦成立，Grass 就具备了“能力可以自己长出来并立刻被使用”的最小证明。

这份计划落地后，一个完全不了解仓库的人应该能用 `math.basic` 这样的示例包证明两件事。第一，`package-create -> package-test -> package-load -> tool-call` 可以从头到尾跑通。第二，runtime 以 fully-qualified `tool-id`，也就是 `"math.basic/adder"` 这样的标识作为稳定身份，而不是依赖全局唯一的短名 tool。这样两个 package 同时导出 `"parse"` 或 `"adder"` 也不会互相覆盖。

## Progress

- [x] (2026-03-29 10:42Z) 阅读 `.agent/PLANS.md`、`doc/runtime/grass-runtime-v2-mvp.md`、现有 MVP 实现文档，以及当前 runtime 与测试代码，确认计划必须建立在现有原型之上而不是从零假设。
- [x] (2026-03-29 10:42Z) 运行 `clojure -M:test` 验证基线；当前仓库测试通过，因此本计划是“从工作原型迁移到正确 MVP 合同”。
- [x] (2026-03-29 10:42Z) 将原先的纲要式说明重写为正式 ExecPlan，并将计划标题定为 `mvp-impl`。
- [x] (2026-03-29 10:51Z) 基于 review 修正计划中的关键缺口：补回 `package-read` 的对外接口地位，明确 namespace 污染处理、package 覆盖后的 registry 失效规则，以及 `ctx/:call-tool` 的精确合同。
- [x] (2026-03-29 10:56Z) 再次收紧计划中的剩余歧义：将 namespace ownership 写成硬约束，明确 repair loop 需清理“旧加载 namespace 与当前声明 namespace 的并集”，并固定 `tool-create` 只保留为 `grass.execution.tools` 中的普通 helper。
- [x] (2026-03-29 11:12Z) 将 runtime 拆成 facade + internal helpers：新增 `src/grass/runtime/{state,manifest,package_store,test_runner,loader,dispatch}.clj`，并把顶层 state 切到 package-centric 结构，由 `:packages` 派生 `:tool-registry`、`:tool-short-name-index`、`:lens-registry`、`:hook-handler-registry`。
- [x] (2026-03-29 11:12Z) 实现新的 manifest/export contract，支持 `:type :tool|:lens|:hook-handler`，兼容 legacy `:tool-name` 读取，并把仓库内 package fixtures 与 `tool-create!` 生成器切到新形状。
- [x] (2026-03-29 11:12Z) 补齐 MVP 缺失行为：`tool-call` 主路径改为 fully-qualified `tool-id`，保留唯一短名兼容分支并在多匹配时抛 `:grass/ambiguous-tool-name`；`package-read` / `package-search` 返回结构化 export summary；`package-load!` 注册 tool、lens、hook-handler 三类导出。
- [x] (2026-03-29 11:12Z) 完成 repair-loop 与 namespace cleanup 迁移：同版本覆盖时保留旧 `:package/loaded-namespaces` 以便下一次 test/load 清理旧 namespace，同时覆盖后立即清空已加载导出并重建 derived registries。
- [x] (2026-03-29 11:12Z) 更新 `grass.execution.tools` 固定 meta-tool 集、`grass.grass` demo prompt、运行时测试与工具层测试；`clojure -M:test` 现为 21 tests / 61 assertions 全绿，并额外跑通一次 `math.basic` 的 create/test/load/tool-call smoke。

## Surprises & Discoveries

- Observation: 仓库里已经存在一条可运行的 package lifecycle 原型，因此主要工作不是“首版实现”，而是“修正合同并收敛结构”。
  Evidence:
    [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj) 已经有一个测试从 `package-create!` 一路跑到 `tool-call`。

- Observation: 当前 runtime 用裸 `tool-name` 构建 `:tool-index`，所以它本质上不支持两个已加载 package 同时导出同名 tool。
  Evidence:
    [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 里的 `tool-index-for-packages` 在发现重复导出名时直接抛错，而不是记录歧义关系。

- Observation: 当前 manifest parser 和 loader 只理解 tool export，但 MVP 文档要求 manifest contract 至少能表达 `tool`、`lens`、`hook-handler` 三类导出。
  Evidence:
    [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 里的 `validate-export` 只校验 `:tool-name`、`:var`、`:description`、`:input-schema`，没有 `:type` 分支。

- Observation: `tool-create` 在不同测试里会生成相同 namespace，因此测试进程中的 namespace 污染是真实现象，迁移时不能依赖“每个测试生成的 namespace 都唯一”。
  Evidence:
    `clojure -M:test` 的基线输出里出现了重复的 `Testing grass.runtime.generated.adder-test`。

- Observation: 旧计划把 `tool-create` 继续算作固定 meta-tool，却漏掉了 `package-read`，这与 MVP 范围文档直接冲突。
  Evidence:
    [doc/runtime/grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md) 明确要求六个对外接口包含 `package-read`，而不包含 `tool-create`。

- Observation: 仅按“当前 manifest 声明的文件扫描 namespace 再 remove-ns”仍然不足以支撑 repair loop，因为上一个版本里已删除或已改名的 namespace 会漏清理。
  Evidence:
    当前实现会在 package state 里保存 `:package/loaded-namespaces`，说明 runtime 已经具备记录“上一次真正加载过哪些 namespace”的机制，这些 namespace 不能在覆盖时被忽略。

- Observation: `clojure.test/run-tests` 在嵌套调用时会污染外层测试计数，除非显式重绑 `clojure.test/*report-counters*`。
  Evidence:
    第一次重构后，`package-test!` 中预期失败的 package test 会把整个仓库测试跑红；在 `src/grass/runtime/test_runner.clj` 增加 `t/*report-counters*` 绑定后恢复正常。

- Observation: 想在成功测试时保持 `:output` 为空并不划算，因为 `clojure.test` 的 pass/fail 计数和打印逻辑都走 `report`；硬拦截会导致 summary 丢失 `:pass`。
  Evidence:
    一次尝试只转发 `:fail` / `:error` 报告后，`package-test!` 的成功 summary 变成了 `{:pass 0}`，最终选择保留捕获到的原始测试输出，并在断言中只校验结构化字段。

## Decision Log

- Decision: 保留 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 作为公开 facade namespace，同时把内部职责拆到 `src/grass/runtime/` 下的新 helper namespaces。
  Rationale: [src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj)、[src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 和现有测试都直接依赖 `grass.runtime`。保留入口可以在不打断调用方的前提下完成收敛。
  Date/Author: 2026-03-29 / Codex

- Decision: 以 `tool-id = "<package>/<tool>"` 作为 runtime 内部和 `tool-call` 的唯一稳定标识；裸 `tool-name` 只保留为兼容输入，并且仅在唯一匹配时成功。
  Rationale: 这是当前原型与 MVP 合同之间最重要的行为差异，也是支持同名导出的唯一可靠方式。
  Date/Author: 2026-03-29 / Codex

- Decision: 在本次 MVP 中正式支持 `lens` 和 `hook-handler` 的 manifest contract 与 registry 注册，但不实现 prompt assembly 或 hook execution。
  Rationale: `doc/runtime/grass-runtime-v2-mvp.md` 明确要求它们出现在 contract 中，同时也明确把真正的执行语义排除在当前 MVP 外。
  Date/Author: 2026-03-29 / Codex

- Decision: `package-read` 必须进入固定的 Codex 可见 meta-tool 集，而 `tool-create` 如果保留，也只能作为兼容 helper 或测试便利接口，不能继续算作 MVP 的固定对外接口。
  Rationale: `doc/runtime/grass-runtime-v2-mvp.md` 已经把 MVP 的六个对外接口写死；如果固定工具集里缺少 `package-read`，Agent 就拿不到检查 package 状态所需的标准入口。
  Date/Author: 2026-03-29 / Codex

- Decision: `package-load!` 必须继续要求 package 已通过最近一次 `package-test!`。
  Rationale: 当前原型已经遵守这一规则，它也正好支撑“创建/修复 -> 测试 -> 加载”的闭环，不需要为 MVP 放宽。
  Date/Author: 2026-03-29 / Codex

- Decision: 覆盖一个已经 `:loaded` 的 package 后，旧导出必须立刻从顶层 derived registries 中失效，而不是等到下次 `package-load!` 再被动替换。
  Rationale: 否则 `:packages` 已经代表了新源码，`tool-registry` 却仍可调用旧实现，runtime 会处于自相矛盾状态。
  Date/Author: 2026-03-29 / Codex

- Decision: `ctx/:call-tool` 的稳定签名固定为 `(fn [tool-ref arguments] ...)`，其中 `tool-ref` 是字符串，优先传 fully-qualified `tool-id`，短名只作为兼容输入。
  Rationale: 组合调用是 MVP 闭环的一部分；如果不把签名写死，后续 package 示例、测试和 dispatch 实现会反复返工。
  Date/Author: 2026-03-29 / Codex

- Decision: package namespace ownership 是硬约束。一个 package 的 `:entry.files` 与 `:tests.files` 声明出的 namespace 集，不能与其他 package 冲突；若冲突，`package-create!` 必须失败并给出冲突 package 与 namespace。
  Rationale: repair loop 依赖 `remove-ns` 清理旧代码；若 namespace 可以跨 package 共享，清理就不再安全。
  Date/Author: 2026-03-29 / Codex

- Decision: `tool-create` 最终保留为 `grass.execution.tools` 中的普通 helper 函数与可选测试便利接口，但不进入固定 meta-tool 集，也不出现在 demo 主路径和 MVP 验收路径中。
  Rationale: 这样既能保留仓库里已有的简化构造能力，又不会继续污染 MVP 对外合同。
  Date/Author: 2026-03-29 / Codex

- Decision: package overwrite 时要继承旧 package record 的 `:package/loaded-namespaces`，但不能继承旧 `:package/loaded-exports`。
  Rationale: repair loop 需要下一次 `package-test!` / `package-load!` 先清掉上一个版本留下来的 namespace；而旧导出又必须在 overwrite 后立刻从顶层 registry 失效。
  Date/Author: 2026-03-29 / Codex

- Decision: `package-test!` 的 `:output` 保留完整的 `clojure.test` 文本输出，成功和失败场景都一致捕获；调用方若只关心结构化状态，应读取 `:summary` 与 `:failures`。
  Rationale: 这样最稳妥，避免与 `clojure.test/report` 的内部计数机制打架，同时仍然给 Agent 留下足够调试信息。
  Date/Author: 2026-03-29 / Codex

## Outcomes & Retrospective

截至 2026-03-29 11:12Z，这份 ExecPlan 对应的 MVP 迁移已经落地。runtime 现在以 `:packages` 为 source of truth，并从 package metadata 派生 tool/lens/hook registries；`tool-call` 主路径改为 fully-qualified `tool-id`；`package-read` / `package-search`、meta-tool wiring、demo fixture 与仓库测试都已经切到新合同。

这次实现真正填平的不是“代码结构更好看”，而是用户可观察的闭环差距：同版本覆盖修包、重新测试、重新加载、再通过 `"<package>/<tool>"` 调用刚修好的能力已经由自动化测试证明。额外补上的 namespace ownership 校验与旧 namespace 清理，让这个 repair loop 在同 JVM 进程里也不依赖运气。

当前剩余的非阻塞风险主要在未来扩 scope 时的执行语义：`lens` 和 `hook-handler` 已经进入 manifest contract 与 registry，但 prompt assembly / hook execution 仍然没有实现，这与本计划的 MVP 边界保持一致。

## Context and Orientation

这是一个 Clojure 仓库。当前 runtime 原型大部分实现都在 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 一个文件里。在本仓库里，“package” 指的是位于 `.grass-runtime/packages/<package>/<version>/` 的一个目录树，里面至少包含 `package.edn` manifest、`src/` 下的源码文件，以及可选的 `test/` 文件。“manifest” 指 `package.edn` 里的 EDN 数据，它告诉 runtime 应该加载哪个 namespace、应该跑哪些测试、以及哪些导出项应该暴露给 runtime。

当前原型已经支持基础生命周期。`create-runtime` 创建一个带 atom state 的 runtime；`package-create!` 负责校验 files 并写入 workspace；`package-test!` 通过 `load-file` 加载 entry 和 test files，再调用 `clojure.test`；`package-load!` 解析 export var 并写入 `:tool-index`；`tool-call` 通过短名查找已加载 tool 并传入 `ctx` 调用。`package-read` 与 `package-search` 目前也已经存在，但返回的信息还偏薄。

Codex 可见的顶层 meta-tools 定义在 [src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj) 中。当前实现暴露的是 `package-create`、`package-test`、`package-load`、`tool-call`、`package-search`、`tool-create`，但目标 MVP 合同要求固定对外接口是 `package-create`、`package-test`、`package-load`、`tool-call`、`package-read`、`package-search`。这意味着计划必须把 `package-read` 提升进固定工具集，并把 `tool-create` 降级为非 MVP 的兼容 helper。与此同时，[src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 里的 demo prompt 还在要求模型使用裸 `tool-name` 调 `tool-call`，这与目标 MVP 合同也不一致。

测试主要在 [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj) 与 [test/grass/tools_test.clj](/Users/mike/projs/main/grass/test/grass/tools_test.clj)。这些测试证明当前原型是“能跑的”，但也把旧合同固化了下来：manifest 仍使用 `:tool-name`，`package-load!` 返回的是短名列表，`tool-call` 也是通过 `{:tool-name "adder"}` 来触发。

本计划里提到的“registry”是指从 package metadata 派生出来的查找索引，而不是独立 source of truth。` :packages` 才是最终真相。`:tool-registry` 是 `tool-id -> export entry` 的映射。`:tool-short-name-index` 是 `tool-name -> [tool-id ...]` 的辅助索引，只用于兼容查找和短名歧义检测。`:lens-registry` 和 `:hook-handler-registry` 分别记录非 tool 导出项。所谓“短名歧义”，就是多个已加载 package 同时导出相同短名，比如 `"parse"`，此时 runtime 必须拒绝裸短名调用，并要求调用方改用 fully-qualified `tool-id`。

## Plan of Work

### Milestone 1: 先把 runtime contract 调整到 package-scoped export 模型

这个里程碑结束后，runtime state 的骨架要先与 MVP 文档对齐，后续工作才能是增量叠加，而不是不断返工纠偏。用户可见结果是：package metadata 开始承载更完整的 export 信息，runtime 也能表达多种 export 类型，即使其中只有 tool 真的可执行。完成后运行 `clojure -M:test`，预期是原有测试在更新到新合同后继续通过，并新增至少一个 red-green 测试证明 `tool-call` 会优先走 `tool-id`。

第一步是在不破坏公开接口的前提下拆出内部模块。把 manifest parsing 和 state helper 从 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 拆到 `src/grass/runtime/` 下的新 namespace。新增 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 负责 runtime 初始状态、snapshot、event append 和 derived registry rebuild。新增 [src/grass/runtime/manifest.clj](/Users/mike/projs/main/grass/src/grass/runtime/manifest.clj) 负责 files normalization 与 manifest parsing。`src/grass/runtime.clj` 保持原来的对外入口，只是内部改成委托。

随后把 top-level state 从当前的 `:tool-index` 模型升级为 package-centric 模型。每个 package record 至少要保留：规范化后的 files、解析后的 manifest、manifest 声明出的 namespace 集、最近一次真正加载过的 namespace 集、lifecycle status、最近一次测试结果、最近一次加载出的 export metadata。顶层 runtime snapshot 至少应具有以下结构：

    {:runtime/id "rt_..."
     :runtime/workspace-dir "/abs/path/.grass-runtime"
     :packages {"math.basic" {...}}
     :tool-registry {"math.basic/adder" {...}}
     :tool-short-name-index {"adder" ["math.basic/adder"]}
     :lens-registry {"csv-preview" {...}}
     :hook-handler-registry {:after-tool-execute [{...}]}
     :events [...]
     :current-package nil}

manifest parsing 也要在这一阶段切到目标合同。主形状采用 [doc/runtime/grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md) 中定义的 export 形式，也就是每个 export 都有 `:type`、`:name`、`:var`、`:description`；tool 额外要求 `:input-schema`，hook-handler 额外要求 `:hook-point`。迁移阶段可以临时接受 legacy `:tool-name` 并把它规范化成 `{:type :tool :name ...}`，但本仓库中的 fixtures、demo package 和 `tool-create` 生成的 manifest 必须在本里程碑内全部改成新形状，不能让双格式长期共存。

`package-create!` 也要顺手升级。它除了写文件以外，还要把解析后的 manifest 存进 package state、记录新的 declared namespace 集、校验这些 namespace 不与其他 package 冲突、清掉同版本 package 旧的 load data、把 package status 重置为 `:created`、更新 `:current-package`，并记录 `:package-created` event。这里的“清掉旧 load data”不是只清 package record 里的几个字段，而是要立即触发一次 derived registry rebuild，使这个 package 之前注册过的 tools、lenses、hook-handlers 立刻从顶层 registry 中消失，直到它重新通过测试并再次 `package-load!`。它仍然必须保持 overwrite-friendly，也就是说对同一 package 和 version 重复调用依然是幂等覆盖，而不是强行要求新版本号。

### Milestone 2: 让 package-test! 和 package-load! 真正成为 lifecycle transition

这个里程碑结束后，`package-test!` 与 `package-load!` 不再只是零散副作用，而是明确地推动 package 生命周期向前。用户可见结果是：`package-read` / `package-search` 能反映 package 当前状态，`package-load!` 可以从一个 manifest 里注册 tool、lens、hook-handler 三类导出。完成后运行 `clojure -M:test`，预期新增关于 `package-read`、`package-search`、多类型 export 注册的测试全部通过。

新增 [src/grass/runtime/package_store.clj](/Users/mike/projs/main/grass/src/grass/runtime/package_store.clj) 管理 package 目录定位、文件写入和文件路径解析。新增 [src/grass/runtime/test_runner.clj](/Users/mike/projs/main/grass/src/grass/runtime/test_runner.clj) 负责按 manifest 顺序加载源码和测试文件，并运行 `clojure.test`。新增 [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj) 负责 export var resolve 与 registry entry normalization。对外暴露的 `package-create!`、`package-test!`、`package-load!` 仍然保留在 `grass.runtime`，但它们应该只剩下 orchestration 逻辑。

`package-test!` 继续在当前 JVM 进程内通过 `load-file` 和 `clojure.test` 执行，这与现有原型保持一致。需要改的是返回数据与状态回写。保留现在已有的 `:summary` 和 `:output`，但在存在失败或错误时补充结构化 failure detail，方便 Agent 根据测试反馈修包。测试结果写回 `[:packages package :package/last-test]`，package status 改为 `:tested` 或 `:test-failed`，同时记录一个携带 summary 的 `:package-tested` event。

同进程执行带来的 namespace 污染不能只停留在“已知问题”。在这个里程碑里必须补一个明确的清理策略：test runner 和 loader 在每次重新加载 package 之前，都要取“该 package 上一次真正加载过的 namespace 集”和“当前 manifest 的 `:entry.files` 与 `:tests.files` 声明出的 namespace 集”的并集，并在必要时先调用 `remove-ns` 清掉这些旧 namespace，再进行 `load-file`。这样同版本覆盖后的 `package-test!` 才不会吃到前一次加载留下来的旧 vars、旧测试定义，也不会因为 namespace 改名或文件删除而漏清理。`math.basic` 的 repair-loop 测试必须专门证明这条规则真的生效，至少覆盖“修改实现但保持同名 namespace”和“删除或改名旧 namespace”两个场景。

`package-load!` 只能在 package 当前状态为 `:tested` 时继续执行。它要按 manifest 中 entry files 的顺序 `load-file`，再逐个 resolve export var，并按 export type 归一化 registry entry。tool export 需要产出包含 fully-qualified `tool-id`、短名、源 package、var symbol、description、input schema 的 entry。lens export 以 lens name 为键，记录 package、var 和 description。hook-handler export 则按 `:hook-point` 分组，因为同一个 hook point 允许有多个 handler。加载完成后，顶层 registry 必须根据“所有已加载 package 的 metadata”整体重建，而不是只局部更新当前 package，这样 runtime state 才能真正从 `:packages` 推导出来。

这个里程碑里还要补厚 `package-read` 和 `package-search`。`package-read` 至少返回 package、version、description、status、基于 manifest 的 export summary、最近一次测试结果、文件列表。`package-search` 至少返回 package 列表，每项包含 status、version 和简要 export summary。调用者看这两个接口时，不应该再需要自己猜“这个包接下来该测试、该加载、还是已经能调用了”。

### Milestone 3: 把执行入口切换到 fully-qualified tool-id，并让歧义可观察

这个里程碑结束后，MVP 最重要的功能差距会被真正填平：package tool 通过 `"<package>/<tool>"` 被调用，短名只剩兼容语义。用户可见结果是：两个 package 可以同时导出同名 tool 而不互相踩踏，调用者在使用短名遇到歧义时能收到确定性的错误，而不是隐式覆盖或随机行为。完成后运行 `clojure -M:test`，预期至少有一个新增测试加载两个导出 `"parse"` 的 package，并证明 `{:tool-name "parse"}` 会失败，而 `{:tool-id "csv-tools/parse"}` 与 `{:tool-id "json-tools/parse"}` 都能成功。

新增 [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj) 统一处理 tool lookup、兼容解析、runtime context 构造和 `:tool-called` event 记录。随后更新 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 中公开的 `tool-call`，使其主合同变为 `{:tool-id ..., :arguments ..., :session ...}`，同时兼容 `{:tool-name ...}`。查找规则必须写死并通过测试覆盖。

如果请求里带了 `:tool-id`，就直接从 `:tool-registry` 里找；找不到时抛出 `ex-info`，并在 ex-data 中写明 `:kind :grass/unknown-tool`。

如果请求里只有 `:tool-name`，就查 `:tool-short-name-index`。零匹配时抛 `:grass/unknown-tool`。唯一匹配时自动解析到对应 `tool-id` 再执行。多匹配时抛 `:grass/ambiguous-tool-name`，并把所有候选 fully-qualified IDs 放进 ex-data，方便调用方立刻重试。

runtime invocation context 也要同步切换。`ctx` 里的 `:call-tool` 合同明确固定为 `(fn [tool-ref arguments] ...)`，其中 `tool-ref` 是字符串；如果传 fully-qualified `tool-id`，直接按主路径解析；如果传短名，则走兼容分支并可能抛出歧义错误。仓库内所有新示例和新测试都应优先使用 fully-qualified ID，避免继续把短名当主路径。与此同时，`ctx` 中的 `:package-create`、`:package-test`、`:package-load`、`:package-read`、`:package-search` 仍然保留，确保 package 内部逻辑可以参与自生长闭环。

[src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj) 也必须跟着更新。固定对外 meta-tool 集调整为 `package-create`、`package-test`、`package-load`、`tool-call`、`package-read`、`package-search`。`tool-call` 的 schema 要以 `tool-id` 作为主要输入字段，把 `tool-name` 降为可选兼容字段。`normalize-meta-tool-arguments` 需要把 `toolId`、`tool-id` 等 wire 变体归一化到 `:tool-id`。`tool-create!` 保留为 `grass.execution.tools` 中的普通 helper 函数，可用于局部测试或便利构造，但必须从 `meta-tool-definitions` 的固定对外集合中移除；同时它生成的 package manifest 也要切到 `{:type :tool :name ...}` 形状，而不是继续生成 legacy `:tool-name`。

最后把 [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 的 demo prompt 改掉，明确要求 Codex 用 `tool-id "demo.adder/adder"` 来调用 `tool-call`。否则仓库里的交互式演示会继续向外传递旧合同。

### Milestone 4: 用可重复验证的场景证明整个 MVP 闭环，并收紧文档

这个里程碑结束后，一个新接手的人只看这份计划和仓库，就能看到 MVP 真实跑通。用户可见结果是：测试和文档都明确展示 `doc/runtime/grass-runtime-v2-mvp.md` 里的闭环，而且不是只证明 happy path，还证明“失败后覆盖同版本再修复”的循环。完成后先跑完整测试，再跑一个小型本地场景，通过公开 API 完成 create、test、load、call。

把 [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj) 扩成两个明确的 end-to-end 场景。第一个是 happy-path 的 `math.basic`，导出 `math.basic/adder`，证明 create、test、load、read、search、tool-call 全链路。第二个是 repair-loop 场景：先创建一个测试失败的 package，再通过 `package-create!` 覆盖同一版本，重新 `package-test!` 直到通过，然后 `package-load!` 并成功调用。这是“observe result -> package-create again”最直接的证明。

同时扩展 [test/grass/tools_test.clj](/Users/mike/projs/main/grass/test/grass/tools_test.clj)，让 Codex 可见的 dynamic tool layer 也证明同样的合同。新增或改造的测试至少要覆盖 `package-read` 已经进入固定 meta-tool 集、`tool-create` 已经不在固定对外集合里、`tool-call` 的 `tool-id` 参数归一化、通过 meta-tool registry 的成功 dispatch，以及 unknown tool / ambiguous tool 的干净失败响应。

代码与测试通过后，只在必要时回写 [doc/runtime/grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md) 的措辞性澄清，不要借机扩 scope。若 [doc/intro.md](/Users/mike/projs/main/grass/doc/intro.md) 对 implementation plan 的描述已经过时，也要同步改成与本计划一致。

## Concrete Steps

以下命令都在 `/Users/mike/projs/main/grass` 目录执行。

1. 在动代码前先建立基线。

       clojure -M:test

   预期零失败。当前仓库已经处于通过状态，所以后续任何失败都应被视为迁移引入的问题，而不是历史遗留噪音。

2. Milestone 1 落地后，先重跑测试，再跑一个不依赖 REPL 状态的 smoke script，确认 `package-create!` 仍然能落盘并回写 runtime state。

       clojure -M:test
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-smoke\"}) files {\"package.edn\" (pr-str {:name \"math.basic\" :version \"0.1.0\" :description \"Basic math tools\" :entry {:ns 'grass.smoke.basic :files [\"src/grass/smoke/basic.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :tool :name \"adder\" :var 'grass.smoke.basic/adder-tool :description \"Add two numbers\" :input-schema {:type \"object\"}}]}) \"src/grass/smoke/basic.clj\" \"(ns grass.smoke.basic)\\n\\n(defn adder-tool [ctx {:keys [a b]}]\\n  (+ a b))\\n\"}] (println (pr-str (rt/package-create! runtime {:files files}))) (println (pr-str (rt/package-read runtime {:package \"math.basic\"}))))"

   预期第一行输出包含 `:created true`，第二行能看到 `math.basic` 的 package metadata，且 status 为 `:created`。

3. Milestone 2 落地后，重新跑测试，确认 registry rebuild、namespace 清理策略，以及 `package-read` 的 last-test 数据都被覆盖到。

       clojure -M:test

   预期零失败，并且测试断言里已经显式覆盖 `:tool-registry`、`:lens-registry`、`:hook-handler-registry`，以及“覆盖同版本 package 后旧 namespace 不会污染下一次测试”的 repair-loop 场景，包括 namespace 改名或删除后的清理。

4. Milestone 3 落地后，用专门测试或脚本证明新的 identity model。

       clojure -M:test

   预期至少有一个测试证明：

       (rt/tool-call runtime {:tool-id "math.basic/adder" :arguments {:a 1 :b 2}}) => 3
       (rt/tool-call runtime {:tool-name "adder" :arguments {:a 1 :b 2}}) => 3    ;; 仅在全局唯一时允许
       (rt/tool-call runtime {:tool-name "parse" ...}) => ex-info {:kind :grass/ambiguous-tool-name ...}

5. Milestone 4 落地后，跑完整验收序列。

       clojure -M:test

   如果环境里配置了 Codex 所需凭证，再额外执行：

       clojure -M:demo --lhs 3 --rhs 4

   预期 demo 输出中明确出现 `package-create`、`package-test`、`package-load`、`tool-call` 四次调用，最终结果是 `7`，并且 runtime state 中列出了 `"demo.adder/adder"` 这个已导出 tool。若没有 Codex 凭证，则仓库测试仍然是权威验收依据。

## Validation and Acceptance

只有当一个完全不了解内部 atom 结构的人，单靠公开接口就能观察到下面这些行为时，这次实现才算完成。

第一，`package-create!` 能接受完整 files map，其中包含 `package.edn`、源码文件和可选测试文件，把它们写到 `.grass-runtime/packages/<package>/<version>/`，并返回包含 package 名、version 和 file list 的结果。

第二，`package-test!` 返回足够结构化的测试结果，明确指出是否通过、summary、captured output，以及足以帮助 Agent 修复 package 的 failure detail。对同一 package/version 重新 `package-create!` 再 `package-test!` 时，旧文件和旧测试结果会被覆盖，而不是逼迫调用方换新版本号。

第三，`package-load!` 在 package 没测过或者最近一次测试失败时必须拒绝加载。只有测试通过后，它才会把 tool exports 注册到 `:tool-registry`，把 lens exports 注册到 `:lens-registry`，把 hook handlers 注册到 `:hook-handler-registry`，并返回能看出这些注册结果的 summary。

第四，`tool-call` 在传入合法 fully-qualified `tool-id`，例如 `"math.basic/adder"` 时可以成功执行。若某个短名在当前已加载 tools 中全局唯一，则兼容地允许短名调用；若短名对应多个 tool，则 runtime 必须返回 `:grass/ambiguous-tool-name`，并给出所有可用 fully-qualified IDs。

第五，`package-read` 与 `package-search` 对复用足够有用，而且 `package-read` 本身就是固定 Codex 可见 meta-tool 之一。一个只看返回值的人，应该能知道当前有哪些 package，它们是刚创建、测试失败、还是已经加载完，以及下一个应该测试哪个 package、或者该调用哪个 tool-id。

强制性的自动化证明是 `clojure -M:test` 零失败。强制性的行为证明是测试套件里至少包含一个 happy-path lifecycle 场景和一个 repair-loop 场景。强制性的合同证明是至少有一个歧义测试，证明短名不再是 runtime 的稳定身份。

## Idempotence and Recovery

`package-create!` 本来就应该是 overwrite-friendly 的。对同一个 package 和 version 重复调用时，它应覆盖对应 package 目录内容、刷新 runtime state 中的 package metadata、清理该 package 的旧 load data，并且不影响其他 package。这一点正是 Agent 修复循环所依赖的语义。

本计划各阶段最安全的重试策略是：把失败的命令放到一个新的 JVM 进程里重新执行。原因不是 `package-test!` 自己会起新进程，而是 runtime 的实现依赖 `load-file`，因此当前进程中的 namespace 会被保留下来。如果某个 smoke run 留下了 `.grass-runtime-smoke` 或 `.grass-runtime/` 里的半成品目录，只删除这次实验用到的 workspace，再重跑即可，不要清理无关 package。

迁移过程中如果测试开始连锁失败，优先修最早破掉的合同，而不是一次性到处补丁。实践顺序应当是：先改 manifest fixtures、namespace ownership 校验和 parser，再改 loader / test-runner 与 registry rebuild，再改 dispatch，最后再改 `grass.execution.tools` 的 wire schema 和 demo prompt。这样即使中途停下，公开 facade 也仍然有较强的一致性。

## Artifacts and Notes

编写本计划时记录下来的基线测试输出如下：

    Running tests in #{"test"}
    Testing grass.runtime-test
    Testing grass.tools-test
    Ran 16 tests containing 40 assertions.
    0 failures, 0 errors.

本轮实现完成后的权威验收输出如下：

    Running tests in #{"test"}
    Testing grass.runtime-test
    Testing grass.tools-test
    Ran 21 tests containing 61 assertions.
    0 failures, 0 errors.

直接 smoke 运行公开 runtime API 的摘要如下：

    {:package "math.basic", :created true, ...}
    {:package "math.basic", :passed true, :summary {:test 1, :pass 1, :fail 0, :error 0}, ...}
    {:package "math.basic", :loaded true, :exports {:tools ["math.basic/adder"], :lenses [], :hook-handlers []}}
    7
    ("math.basic/adder")

迁移后的 happy-path package fixture 应接近下面这个形状：

    {:name "math.basic"
     :version "0.1.0"
     :description "Basic math tools"
     :entry {:ns math.basic
             :files ["src/math/basic.clj"]}
     :tests {:namespaces [math.basic-test]
             :files ["test/math/basic_test.clj"]}
     :exports [{:type :tool
                :name "adder"
                :var math.basic/adder-tool
                :description "Add two numbers"
                :input-schema {:type "object"
                               :properties {:a {:type "number"}
                                            :b {:type "number"}}
                               :required ["a" "b"]}}]}

短名歧义的目标错误应包含足够的重试信息：

    ex-info message: "Ambiguous tool name: parse"
    ex-data: {:kind :grass/ambiguous-tool-name
              :tool-name "parse"
              :matches ["csv-tools/parse" "json-tools/parse"]}

`package-load!` 的目标返回值应至少能表达三类导出已注册，而不暗示 hook 已经具备执行语义：

    {:package "csv-tools"
     :loaded true
     :exports {:tools ["csv-tools/parse"]
               :lenses ["csv-preview"]
               :hook-handlers [{:hook-point :after-tool-execute
                                :name "csv-tools/log-csv-ops"}]}}

## Interfaces and Dependencies

本次 MVP 不引入新的第三方依赖，继续使用 [deps.edn](/Users/mike/projs/main/grass/deps.edn) 中现有的 Clojure 依赖即可。这里最需要稳定下来的不是外部库，而是仓库内部模块之间的接口名字与职责边界。

在 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 中定义至少等价于下面行为的 helper：

    (create-runtime-state workspace-dir) => initial runtime state map
    (runtime-snapshot runtime) => immutable snapshot of @(:state runtime)
    (append-event! runtime event-type payload) => append event map with timestamp
    (rebuild-derived-registries packages) => {:tool-registry ... :tool-short-name-index ... :lens-registry ... :hook-handler-registry ...}

在 [src/grass/runtime/manifest.clj](/Users/mike/projs/main/grass/src/grass/runtime/manifest.clj) 中定义至少等价于下面行为的 helper：

    (normalize-package-files files) => {"path" "content", ...}
    (parse-package-manifest files) => {:name ... :version ... :description ... :entry ... :tests ... :exports ... :raw ...}
    (declared-package-namespaces manifest) => [ns-symbol ...]
    (normalize-export export) => {:type :tool|:lens|:hook-handler ...}
    (validate-namespace-ownership! snapshot package-name declared-namespaces) => nil or throw conflict

在 [src/grass/runtime/package_store.clj](/Users/mike/projs/main/grass/src/grass/runtime/package_store.clj) 中定义至少等价于下面行为的 helper：

    (package-dir runtime package-name version) => java.io.File
    (write-package-files! runtime package-name version files) => nil
    (package-file runtime package-name version relative-path) => java.io.File

在 [src/grass/runtime/test_runner.clj](/Users/mike/projs/main/grass/src/grass/runtime/test_runner.clj) 中定义至少等价于下面行为的 helper：

    (declared-namespaces-for-files runtime package-name version file-paths) => [ns-symbol ...]
    (package-namespaces-to-reset package-state current-declared-namespaces) => union of previously loaded and currently declared namespaces
    (reset-package-namespaces! ns-symbols) => remove old namespaces before reload
    (run-package-tests! runtime package-name manifest) => {:passed boolean :summary {:test n :pass n :fail n :error n} :output string :failures [...]}

在 [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj) 中定义至少等价于下面行为的 helper：

    (load-package-entry! runtime package-name manifest) => nil
    (resolve-package-exports runtime package-name manifest) => {:tools [...] :lenses [...] :hook-handlers [...]}

在 [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj) 中定义至少等价于下面行为的 helper：

    (resolve-tool-target snapshot {:tool-id ... :tool-name ...}) => tool registry entry or throw
    (runtime-context runtime session) => ctx map
    (invoke-tool runtime {:tool-id ... :tool-name ... :arguments ... :session ...}) => tool result

其中 `runtime-context` 里暴露的 `:call-tool` 必须稳定为：

    (fn [tool-ref arguments] ...)

这里 `tool-ref` 是字符串，主路径传 fully-qualified `tool-id`，兼容路径才传短名。

在 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 中保留下面这些公开函数，确保调用方在内部重构期间不需要改 require 路径：

    (create-runtime)
    (create-runtime {:workspace-dir "..."})
    (runtime-snapshot runtime)
    (package-create! runtime {:files {...}})
    (package-test! runtime {:package "math.basic"})
    (package-load! runtime {:package "math.basic"})
    (package-read runtime {:package "math.basic"})
    (package-search runtime)
    (package-search runtime "math")
    (package-list runtime)
    (tool-call runtime {:tool-id "math.basic/adder" :arguments {:a 1 :b 2} :session {...}})

在 [src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj) 中继续暴露这组固定 meta-tools 给 Codex：

    "package-create"
    "package-test"
    "package-load"
    "tool-call"
    "package-read"
    "package-search"

其中 `tool-call` 的 schema 必须把 `tool-id` 作为主身份字段。`tool-create` 明确保留为 `grass.execution.tools` 中的普通 helper，不进入固定对外 meta-tool 集，但它生成的仍必须是符合新 manifest contract 的单 tool package。

Revision note: 2026-03-29 / Codex. 本次 revision 将 ExecPlan 从“待执行设计”更新为“已实现状态”：补充了 runtime/helper 模块拆分、package-centric state、fully-qualified `tool-id` dispatch、namespace cleanup、meta-tool 合同迁移、测试与 smoke 验证结果，并记录了 overwrite 保留 `:package/loaded-namespaces` 与 `clojure.test` output capture 这两个实现中实际出现的关键决策，原因是后续贡献者需要从文档直接理解当前代码为何这样组织。
