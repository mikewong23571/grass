# mvp-next-v3-hook

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds.

This document must be maintained in accordance with [.agent/PLANS.md](/Users/mike/projs/main/grass/.agent/PLANS.md).

## Purpose / Big Picture

`mvp-next-v2` 已经把 Grass 推到“能持续活着”的最小运行时：runtime 会恢复 durable state，notifications 有了显式 lifecycle，heartbeat loop 也可以重复运行。下一步最值得实现的不是继续堆更多控制面细节，而是把 runtime 的生命周期接缝真正开放出来，让 package 导出的 hook-handler 不再只是“能注册但永远不会被调用”的静态声明，而是会在 notification 到达、preset 切换、heartbeat 开始或结束、tool 执行前后被实际触发。

这份计划完成后，一个完全不了解仓库的人应该能观察到四个新行为。第一，package 导出的 `:hook-handler` 在 `package-load!` 之后不再只是出现在 registry 里，而会在对应 hook point 发生时真正运行，并留下可见副作用，例如向 outbox 写入一条消息，以及让 runtime 追加自己的 `:hook-fired` / `:hook-failed` 结构化事件。第二，runtime 会拒绝加载声明了未知 hook point 的 package，避免 hook contract 漂移成“manifest 里写什么都算数”；同一个约束也适用于 restore 期间重载 persisted loaded package。第三，tool 执行失败不再是 hook 盲区：runtime 会新增 `:tool-failed` 这个独立 hook point，让 package 能观察失败而不必把失败场景硬塞进 `:after-tool-execute`。第四，hook failure 不会把主流程偷偷弄坏：失败会被结构化记录为 hook 事件，主 tool 调用、notification 流转和 heartbeat 仍按既定合同继续，尤其 `heartbeat-failed` hook 绝不能掩盖原始 heartbeat 异常，直到未来的 policy/governance 阶段再引入真正的阻断语义。

这一步的目标是把“Extension Plane 的骨架”做成真实能力，而不是一次性实现完整治理层。Hook 在本计划中的含义是：runtime 定义一组稳定的生命周期点，package 可以声明自己订阅哪个点；当该点发生时，runtime 用一个受限的 hook context 调用 handler，并把成功或失败写回 event log。这里的 hook 不是中间件、不是 AOP 框架，也不是 daemon。它只是本仓库里一条可测试的“运行时回调”路径。

## Progress

- [x] (2026-03-29 14:05Z) 重读 `.agent/PLANS.md`、`doc/runtime/mvp-next-v2.md`、`doc/runtime/grass-runtime-v2-design.md`，确认下一阶段应聚焦为 Hook MVP，而不是继续扩展 scheduler、policy 或 tool-state。
- [x] (2026-03-29 14:05Z) 对照当前代码确认现状：`hook-handler` 已进入 manifest contract、package load result 和 `:hook-handler-registry`，但仓库里还没有 hook point registry、hook engine 或任何执行路径。
- [x] (2026-03-29 14:05Z) 新建 `doc/runtime/mvp-next-v3-hook.md` ExecPlan，明确写死最小 hook scope、触发点、失败语义、验证方式与暂不实现的部分。
- [x] (2026-03-29 14:22Z) 基于 review 修正计划缺口：补上 `:tool-failed` hook point、明确 restore 期间的 unknown hook point 硬失败语义，并要求 `heartbeat-failed` hook 绝不能覆盖原始异常。
- [x] (2026-03-29 14:33Z) 再次基于 review 修正文档验证缺口：把 restore smoke 改成修改 package store 中的真实 `package.edn`，收回 hook handler 可直接追加任意结构化 event 的过度承诺，并补一个手工可观察的多 handler 顺序 smoke。
- [x] (2026-03-29 14:54Z) 实现 `src/grass/runtime/lifecycle/hooks.clj`，把 runtime-owned hook point registry 接入 `state/create-runtime-state` 与 `create-runtime`，并在 `loader/resolve-package-exports` 中对 hook point 做 load-time validation。
- [x] (2026-03-29 14:54Z) 把 hook engine 接到 `dispatch`、`notification`、`preset`、`heartbeat`，新增 `:hook-fired` / `:hook-failed` 事件，确保 `:tool-failed` 与 `:heartbeat-failed` hooks 不覆盖原始异常。
- [x] (2026-03-29 14:54Z) 补齐 `test/grass/runtime/hook_test.clj`、扩展 runtime/persistence/heartbeat 测试与设计文档，并以 `clojure -M:test` 跑通 55 个测试、217 条断言。

## Surprises & Discoveries

- Observation: 当前仓库已经接受 `:type :hook-handler` export，并在 load 后把它们登记到 `:hook-handler-registry`，但这份 registry 目前完全是“死数据”。
  Evidence:
    [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj) 会把 hook export 解析成 `{:hook-handler/name ... :hook-handler/hook-point ... :hook-handler/var ...}`；[src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 会重建 `:hook-handler-registry`；但仓库里没有任何 `run-hooks!`、`invoke-hook` 或 hook point dispatch。

- Observation: 测试已经证明 package load 会注册 hook-handler，因此下一阶段不是“先定义 manifest 形状”，而是“补执行语义”。
  Evidence:
    [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj) 的 `package-load-registers-lens-and-hook-handler-exports` 已断言 `:after-tool-execute` 下会出现 `"csv.tools/log-csv-ops"`。

- Observation: 当前 runtime 的主要生命周期 seam 已经以公开函数形式存在，hook engine 可以接在这些稳定入口上，而不需要先做大规模模块重写。
  Evidence:
    [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj) 负责 notification enqueue/mark；[src/grass/control/preset.clj](/Users/mike/projs/main/grass/src/grass/control/preset.clj) 负责 preset switch；[src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj) 负责 heartbeat；[src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj) 负责 tool call dispatch。

- Observation: hook 如果直接复用完整 tool context，会立刻引入嵌套 tool dispatch 和无限递归风险，尤其是在 `:after-tool-execute` handler 再次调用 `:call-tool` 时。
  Evidence:
    当前 `dispatch/runtime-context` 在 [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj) 中暴露了 `:call-tool`、package lifecycle、notification mutation 等完整能力面；若 hook handler 无限制继承这套 surface，`after-tool-execute -> call-tool -> after-tool-execute` 会自然形成递归。

- Observation: restore 会对 persisted `:loaded` package 重新执行 export resolve，因此 hook point 合同变化不仅影响新的 `package-load!`，也直接影响已有 workspace 的重新启动。
  Evidence:
    [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj) 在 `restore-runtime-state` 中会调用 `reload-loaded-packages`，而后者又会重新执行 `loader/resolve-package-exports`。

- Observation: 如果直接按 fully-qualified `:hook-handler/name` 排序，多 package 场景会把 package 前缀误带进执行顺序，和 smoke 中“`a-first` 应先于 `z-last`”的预期不一致。
  Evidence:
    首次实现后 `test/grass/runtime/hook_test.clj` 的多 handler 顺序测试得到 `["z-last" "a-first"]`；将排序键改成 manifest 中声明的短名，再用 fully-qualified name 做 tie-break 后，`clojure -M:test` 全量通过。

## Decision Log

- Decision: `mvp-next-v3-hook` 只实现“runtime-owned hook points + package hook-handler execution”，不同时实现 policy enforcement、stateful tool runtime 或 scheduler 再设计。
  Rationale: 当前最大的结构缺口是“hook contract 只有注册没有执行”；先把这一层变成真实能力，后续 policy 和 tool-state 才有稳定 seam 可以挂接。
  Date/Author: 2026-03-29 / Codex

- Decision: 本阶段不实现 generic `around` hook，也不实现 hook 修改 tool arguments、短路执行或改写结果的能力。
  Rationale: 这些能力会把 hook 从“可观察 sidecar”升级成“控制流重写器”，复杂度会立刻跳到 policy/governance 级别。最小 MVP 只做 concrete hook points 和 side-effect-only handlers。
  Date/Author: 2026-03-29 / Codex

- Decision: hook handler failure 在本阶段一律是 non-fatal，记录为结构化 event，但不阻断触发它的主流程。
  Rationale: 这一步的目标是开放 seam，而不是让 hook 变成新的失败放大器。真正的阻断和审批语义属于未来 policy/governance 阶段。
  Date/Author: 2026-03-29 / Codex

- Decision: hook handler 使用受限的 hook context，而不是完整 tool context；至少不暴露 `:call-tool`、`package-create`、`package-test`、`package-load`。
  Rationale: 这样可以直接切断最危险的递归路径，把 MVP 的 hook 行为限定为“观察 runtime、写出 outbox、做轻量运行时标记”，而不是再次驱动完整自生长闭环。
  Date/Author: 2026-03-29 / Codex

- Decision: runtime 定义的 hook points 在本阶段固定为 `:notification-arrive`、`:preset-switched`、`:heartbeat-start`、`:heartbeat-finished`、`:heartbeat-failed`、`:before-tool-execute`、`:after-tool-execute`、`:tool-failed`。
  Rationale: 这组点恰好覆盖当前仓库里已经存在的主要 lifecycle seam，而且都能用当前公开函数和假 `run-turn` 做离线测试。命名上优先贴近现有 event/type，减少心智转换。额外补上的 `:tool-failed` 让 tool lifecycle 在成功和失败场景下都可观察，而不必把失败语义塞进 success-only 的 `:after-tool-execute`。
  Date/Author: 2026-03-29 / Codex

- Decision: package load 时如果 hook handler 声明了未知 hook point，`package-load!` 必须失败并返回结构化异常。
  Rationale: hook point 属于 runtime contract，不属于 package 自定义资源。若不在 load 时校验，hook handler 会退化成“manifest 里写了个永远不会触发的字符串”，这会让扩展面 silently fail。
  Date/Author: 2026-03-29 / Codex

- Decision: hook 执行顺序在本阶段按 manifest 中声明的 handler 短名排序；若短名相同，再以 fully-qualified `:hook-handler/name` 做稳定 tie-break。
  Rationale: 直接按 fully-qualified name 排序会把 package 前缀混入语义，导致跨 package 的 `a-first` / `z-last` 这类直观顺序被反转。以短名为主、全名为辅既保留了确定性，也更贴近 package 作者声明的 handler 名称。
  Date/Author: 2026-03-29 / Codex

- Decision: restore 遇到 persisted loaded package 使用未知 hook point 时必须硬失败，并返回 restore-aware 的结构化异常，而不是悄悄跳过该 package 或把它降级成未加载状态。
  Rationale: `mvp-next-v2` 已经把 restore 语义定为“数据恢复 + 必要 package reload”；若 hook contract 失配时偷偷降级，runtime 会以不完整能力启动，状态丢失还不可见。最安全的合同是启动失败并指出哪个 package、哪个 hook point 出问题。
  Date/Author: 2026-03-29 / Codex

- Decision: `heartbeat-failed` hook 绝不能覆盖原始 heartbeat throwable；若失败 hook 自己再失败，runtime 只能把该次 hook failure 记成附属事件，然后继续 rethrow 原异常。
  Rationale: failure seam 的最大风险不是“又多一个错误”，而是“真正的根因被次生 hook 错误覆盖”。把原异常保真写成硬合同，后续实现和测试才能避免这个陷阱。
  Date/Author: 2026-03-29 / Codex

## Outcomes & Retrospective

这次实现完成后，Grass 已经第一次拥有可证明存在的 Hook MVP。runtime 现在内建了固定 hook point registry，会在 package load 和 restore 时拒绝未知 hook point；notification、preset、heartbeat、tool dispatch 这四条 lifecycle seam 都会实际 fire 对应 handler；hook success / failure 也会以 `:hook-fired` / `:hook-failed` 进入事件流。用户已经可以通过 outbox 副作用和全量测试看到 hook 真正执行，而不是只停留在 registry 里。

这次落地也验证了最关键的约束是合理的。受限 hook context 足够支撑“观察 + 发消息”的 sidecar 用法，同时避免 `:call-tool` 递归；`tool-failed` 与 `heartbeat-failed` hooks 都能看到失败，但不会覆盖原始异常；restore path 也和 load path 保持了一致的硬失败合同。多 handler 顺序最后采用“短名优先、全名兜底”的排序键，既满足 determinism，也符合 smoke 中对跨 package 顺序的直觉。

后续仍然明确留在下一阶段的内容没有变化：around / short-circuit hooks、policy blocking、tool-state 读写、approval gate，以及更细的 payload budget 控制。这些都不应回流到本阶段已经完成的 Hook MVP 里。

## Context and Orientation

这是一个 Clojure 仓库。当前公开 runtime facade 位于 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)。runtime state 由 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 管理，package manifest 由 [src/grass/runtime/manifest.clj](/Users/mike/projs/main/grass/src/grass/runtime/manifest.clj) 解析，package load 与 export resolve 分别在 [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj) 和 [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj) 中完成。

当前 `grass.core` 已经是 builtin package，提供 lens 和 runtime meta-tools。heartbeat 在 [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj) 中实现；notification lifecycle 在 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj) 中实现；preset switch 在 [src/grass/control/preset.clj](/Users/mike/projs/main/grass/src/grass/control/preset.clj) 中实现。`mvp-next-v2` 已经让这些入口具备 durable state 和最小 scheduler，因此现在最合适的 Hook MVP 做法，是把 hook engine 插到这些现成 seam 上，而不是先重做 runtime 架构。

本计划会反复用到几个词。`Hook point` 指 runtime 明确定义的一种生命周期触发点，例如“某个 tool 马上要执行”或“heartbeat 刚刚失败”。它不是 package 定义的，而是 runtime 定义的稳定合同。`Hook handler` 指 package 导出的一个普通函数，它声明自己订阅哪个 hook point；当该 point 被触发时，runtime 会调用这个函数。`Hook engine` 指一段负责“找到当前 point 下有哪些 handler、按固定顺序调用它们、记录成功或失败”的代码。`Hook payload` 指 runtime 传给 handler 的结构化数据，例如 `{:tool-id "math.basic/adder" :arguments {:a 1 :b 2}}` 或 `{:notification ...}`。`Hook context` 指 runtime 给 handler 的受限操作面，它和 tool context 不同，不允许再次通过 `:call-tool` 递归进入 tool dispatch。

当前代码里和 hook 最接近的现有事实有三个。第一，manifest contract 已经接受 `{:type :hook-handler :name ... :hook-point ... :var ...}` 这样的 export 形状。第二，`package-load!` 已经会把这些 export 登记进 package metadata 和 `:hook-handler-registry`。第三，运行时还没有 `:hook-point-registry`，也没有任何地方会在 notification、preset、heartbeat 或 tool dispatch 时读取 `:hook-handler-registry` 并调用 handler。换句话说，hook 的“数据结构”已经存在，但“行为”还没有。

这一步还要把边界说死。Hook MVP 不是 policy 系统。它不会阻止 tool 执行，不会审批 heartbeat，不会改写结果，也不会自动重试失败流程。它只负责让 package 观察和响应运行时生命周期，并把这些响应变成可见副作用与事件。真正的 blocking、approval、tool-state 和 around advice 都留给后续阶段。

## Plan of Work

### Milestone 1: 定义 runtime-owned hook contract，让 hook point 成为真实资源

这个里程碑结束后，runtime 将第一次显式拥有“有哪些 hook point 是合法的”这份合同。用户可见结果是：一个 package 如果导出了未知 `:hook-point`，`package-load!` 会直接失败并指出问题；一个合法的 hook export 则会继续按原样加载。完成后运行测试，预期至少有一条新测试断言未知 hook point 会抛出 `:grass/unknown-hook-point`。

先新增一个专门承载 hook 合同和执行逻辑的 namespace，推荐路径为 [src/grass/runtime/lifecycle/hooks.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/hooks.clj)。在这里定义 `default-hook-points`，它返回一个 map，至少包含以下 key：

    :notification-arrive
    :preset-switched
    :heartbeat-start
    :heartbeat-finished
    :heartbeat-failed
    :before-tool-execute
    :after-tool-execute
    :tool-failed

每个 entry 至少包含 `:hook-point/id` 和简洁 description。不要在这一阶段引入动态注册 hook point 的 public API；这些 point 全部由 runtime 内建，和 preset registry 的默认值一样在启动时可得。

随后更新 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 和 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)。runtime state 需要新增 `:hook-point-registry`，并在 `create-runtime` bootstrap builtin state 时填入 `default-hook-points`。这份 registry 不需要持久化到 `.edn` 文件里，因为它是 runtime 自带合同，不是用户数据；restore 时应继续沿用 blank-state 中的内建值。若 persisted state 缺少该字段，不算错误。这里还要同步更新 [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj) 的 restore 路径说明：persisted loaded package 在 restore 期间重新 resolve exports 时，同样要应用 hook point validation。

再更新 [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj)。当前 `resolve-hook-handler-export` 只检查 `:hook-point` 是 keyword；现在必须进一步校验它是否存在于 runtime 的 `:hook-point-registry`。推荐把 `resolve-package-exports` 从 `[_runtime package-name manifest]` 改成真正使用 `runtime` 参数，从 snapshot 里读取合法 hook points。未知 point 时抛出结构化异常：

    {:kind :grass/unknown-hook-point
     :package "csv.tools"
     :hook-point :after-llm-response
     :known-hook-points [...]}

这样 package 作者在 load 阶段就能知道自己写错了 point 名，而不是等到运行时 silently no-op。对 restore 路径也要写死同样的合同：若已有 workspace 中某个 persisted loaded package 的 hook point 现在不再合法，`create-runtime` 必须失败，并抛出 restore-aware 的结构化异常，例如：

    {:kind :grass/package-restore-failed
     :cause-kind :grass/unknown-hook-point
     :package "csv.tools"
     :hook-point :after-llm-response
     :known-hook-points [...]}

不要在 restore 时默默跳过该 package，也不要自动把它降级成 `:tested` 或 `:created`。

### Milestone 2: 实现 hook engine，并把 tool dispatch 接成第一条真实执行路径

这个里程碑结束后，hook 将第一次真的被调用。用户可见结果是：加载一个订阅 `:before-tool-execute`、`:after-tool-execute` 或 `:tool-failed` 的 package 后，执行任意已注册 tool 时，hook handler 会按固定顺序运行，并留下可见副作用。完成后运行测试，预期至少有一条测试证明 `after-tool-execute` handler 可以通过 `:notify` 往 outbox 写入一条消息，同时主 tool 结果保持不变；也至少有一条测试证明 tool 抛错时 `:tool-failed` 会被 fire。

在 [src/grass/runtime/lifecycle/hooks.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/hooks.clj) 中定义 hook engine 的核心 helper。至少要有下面这些等价职责：

    (hook-point-known? snapshot hook-point) => boolean
    (hook-handlers-for snapshot hook-point) => sorted vector
    (hook-context runtime session hook-point) => restricted ctx
    (run-hooks! runtime {:hook-point ... :session ... :payload ...}) => {:hook-point ... :invoked [...] :failures [...]}

这里的 `hook-context` 必须是受限的。它至少可以包含：

    :runtime
    :session
    :hook-point
    :runtime-inspect
    :notify

必要时也可以包含一个只读的 snapshot helper，但不要暴露 `:call-tool`、`package-create`、`package-test`、`package-load` 或任何会再次进入 tool dispatch 的入口。这样本阶段的 hook 能做“记录、观察、发消息”，但不会自然演化成递归执行器。

`run-hooks!` 的执行合同也要在这里固定。对某个 hook point，先从 `:hook-handler-registry` 取出全部 handler，再按 manifest 中声明的 handler 短名排序，并用 fully-qualified `:hook-handler/name` 做稳定 tie-break，然后逐个 `requiring-resolve` 它们的 `:hook-handler/var` 并调用 `(handler ctx payload)`。每次成功调用都追加 `:hook-fired` event，payload 至少包含 `:hook-point`、`:hook-handler/name` 和一个简洁 summary；每次失败都追加 `:hook-failed` event，携带 point、handler name 和错误消息。注意：本阶段的 hook return value 不参与主流程，也不需要聚合进 runtime state；它只用于测试或临时调试，真正稳定的观测手段是 event 和副作用。

然后把这条 engine 接进 [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj)。`invoke-tool` 在 resolve 到 `tool-entry` 之后、真正调用 tool var 之前先 fire `:before-tool-execute`；在 handler 成功返回结果之后 fire `:after-tool-execute`；若 tool var 抛错，则在 rethrow 前 fire `:tool-failed`。这些 point 的 payload 应至少包含：

    {:tool-id ...
     :tool-name ...
     :package ...
     :arguments ...
     :session ...}

`after-tool-execute` 还应额外包含 `:result`；`:tool-failed` 还应额外包含 `:error` 或简洁错误消息。这里要明确：hook 自身失败不阻断 tool；只有 tool 自己抛错时，主调用才按原来的异常语义失败。也就是说，`dispatch` 必须保证 `:tool-failed` hook 只观察错误，不覆盖错误。

这个里程碑还要补一个小的 introspection 改动。更新 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 里的 `runtime-inspect-summary`，至少让它返回 hook point 数量和已注册 hook handler 数量，方便 smoke 场景确认 runtime 已经进入“hook-aware”状态。

### Milestone 3: 把 hook engine 接入 control lifecycle：notification、preset、heartbeat

这个里程碑结束后，hook 不再只是一条 tool-dispatch 附件，而会贯穿当前 runtime 最主要的 control seam。用户可见结果是：notification 到达、preset 切换、heartbeat 开始和 heartbeat 结束或失败时，订阅对应 point 的 handler 都会运行。完成后运行测试，预期至少有一条 heartbeat 测试用 fake `run-turn` 证明 `:heartbeat-start` 与 `:heartbeat-finished` handler 都被 fire，且顺序稳定。

先更新 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj)。在 `enqueue-notification!` 成功写入 state 并追加 `:notification-enqueued` event 之后，fire `:notification-arrive` hook。payload 直接带上完整 notification map 即可，因为它本身已经是结构化数据。不要让 `mark-notification!` 触发这个 point；这个 hook point 只代表“新消息到达”，不是任意 notification state change。

再更新 [src/grass/control/preset.clj](/Users/mike/projs/main/grass/src/grass/control/preset.clj)。`switch-preset!` 在状态变更成功后 fire `:preset-switched` hook。payload 至少包含 `:from`、`:to` 和当前时间戳。这里不要引入“before preset switch” point，本阶段只需要 after semantics。

然后更新 [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj)。在 append `:heartbeat-start` event 后 fire `:heartbeat-start` hook，payload 至少包含 `:preset`、`:user-message`、`:interval-ms`。成功路径里，在 append `:heartbeat-finished` event 后 fire `:heartbeat-finished` hook，payload 至少包含 `:preset`、`:tool-call-count` 和 `:final-response`。失败路径里，在 append `:heartbeat-failed` event 后 fire `:heartbeat-failed` hook，payload 至少包含 `:preset` 和错误消息。这里依然沿用本计划的 non-fatal hook semantics：hook failure 不得掩盖 heartbeat 自己的成功或失败。这个点必须被写成实现硬约束：`run-heartbeat!` 在 `catch` 分支里必须保留并最终 rethrow 原始 throwable；若 `:heartbeat-failed` hook 自己再抛错，只能把该 hook failure 记成附属事件，绝不能让新异常替换原异常。

如果在这一阶段发现 heartbeat payload 直接放完整 `final-response` 太重，可以把它裁剪为前若干字符的摘要，但必须在本计划里把裁剪规则写死，并更新测试。不要把“payload 多大合适”留成未来实现者自己猜的隐含决策。

### Milestone 4: 用测试和文档把 Hook MVP 的合同钉死

这个里程碑结束后，任何后续贡献者都能从测试和文档直接看出 Hook MVP 的真实边界。用户可见结果是：`clojure -M:test` 会明确覆盖 unknown hook point、tool hooks、control hooks、hook failure non-fatal 语义，以及 hook registry introspection。完成后，设计文档中的“v2.2 Hook 系统”也应从纯未来目标变成“已具备最小实现”的状态描述。

新增 [test/grass/runtime/hook_test.clj](/Users/mike/projs/main/grass/test/grass/runtime/hook_test.clj) 作为主测试文件。至少覆盖七类场景。第一，unknown hook point package 在 `package-load!` 时失败，并返回 `:grass/unknown-hook-point`。第二，已有 workspace 中含未知 hook point 的 persisted loaded package 时，新的 `create-runtime` 会以 restore-aware 异常失败，而不是静默降级。第三，`after-tool-execute` handler 会在 tool 调用后运行，且能通过 `:notify` 产生可见 outbox 副作用。第四，tool 抛错时 `:tool-failed` handler 会运行，且原始 tool 异常仍被调用方收到。第五，hook handler 抛错时，runtime 会追加 `:hook-failed` event，但主 tool result 仍然成功返回。第六，两个 package 同时订阅同一 hook point 时，runtime 会按 handler 短名的字典序执行它们，并用 fully-qualified name 做稳定 tie-break。第七，`notification-arrive`、`preset-switched`、`heartbeat-start`、`heartbeat-finished` 这些 control seam 都会 fire 对应 hook。

同时更新已有测试。扩展 [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj)，让现有的 hook registration 断言再加上一条“同一 package 的 hook handler 真能执行”的场景。扩展 [test/grass/control/heartbeat_test.clj](/Users/mike/projs/main/grass/test/grass/control/heartbeat_test.clj)，验证 fake `run-turn` 下 heartbeat hook 的事件顺序，并明确断言 `heartbeat-failed` hook 失败时，抛给调用方的仍是原始 heartbeat 异常。扩展 [test/grass/persistence_test.clj](/Users/mike/projs/main/grass/test/grass/persistence_test.clj)，覆盖 persisted loaded package 的 unknown hook point restore failure。若 [test/grass/tools_test.clj](/Users/mike/projs/main/grass/test/grass/tools_test.clj) 里有 runtime summary 或 builtin surface 的断言，也要同步补上 hook-aware summary 字段。

文档方面，按需更新 [doc/runtime/grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md)，把“v2.2 Hook 系统”从纯目标改成“已有最小执行语义：runtime-defined hook points + package hook-handler execution，尚未实现 around / policy blocking”。如果 [doc/intro.md](/Users/mike/projs/main/grass/doc/intro.md) 已经描述 runtime 的当前能力，也要同步补一句“hook-handler 现在会在 runtime lifecycle seam 上执行”。

## Concrete Steps

以下命令都在 `/Users/mike/projs/main/grass` 目录执行。

1. 在实现 hook point registry 后，先跑测试，再验证未知 hook point 会在 load 阶段失败。

       clojure -M:test
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-smoke-unknown\"}) files {\"package.edn\" (pr-str {:name \"bad.hook\" :version \"0.1.0\" :description \"Bad hook\" :entry {:ns 'grass.bad.hook :files [\"src/grass/bad/hook.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :hook-handler :name \"bad\" :hook-point :after-llm-response :var 'grass.bad.hook/bad-hook :description \"bad\"}]}) \"src/grass/bad/hook.clj\" \"(ns grass.bad.hook)\\n\\n(defn bad-hook [ctx payload] :ok)\\n\"}] (rt/package-create! runtime {:files files}) (rt/package-test! runtime {:package \"bad.hook\"}) (try (rt/package-load! runtime {:package \"bad.hook\"}) (catch clojure.lang.ExceptionInfo ex (println (pr-str (ex-data ex))))))"

   预期打印出的 `ex-data` 至少包含 `:kind :grass/unknown-hook-point`，并列出 `:hook-point :after-llm-response`。

2. 实现 tool hooks 后，用一个最小 package 验证 `after-tool-execute` 会真的跑起来。

       rm -rf .grass-runtime-hook-smoke
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-smoke\"}) files {\"package.edn\" (pr-str {:name \"hook.demo\" :version \"0.1.0\" :description \"Hook demo\" :entry {:ns 'grass.hook.demo :files [\"src/grass/hook/demo.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :tool :name \"echo\" :var 'grass.hook.demo/echo-tool :description \"echo\" :input-schema {:type \"object\"}} {:type :hook-handler :name \"after-echo\" :hook-point :after-tool-execute :var 'grass.hook.demo/after-hook :description \"after\"}]}) \"src/grass/hook/demo.clj\" \"(ns grass.hook.demo)\\n\\n(defn echo-tool [ctx {:keys [value]}] value)\\n\\n(defn after-hook [ctx payload]\\n  ((:notify ctx) {:message (str \\\"hook saw \\\" (:tool-id payload))})\\n  :ok)\\n\"}] (rt/package-create! runtime {:files files}) (rt/package-test! runtime {:package \"hook.demo\"}) (rt/package-load! runtime {:package \"hook.demo\"}) (println (pr-str (rt/tool-call runtime {:tool-id \"hook.demo/echo\" :arguments {:value \"hello\"}}))) (println (pr-str (:outbox (rt/runtime-snapshot runtime)))) (println (pr-str (map :event/type (:events (rt/runtime-snapshot runtime))))))"

   预期第一行输出 `"hello"`，第二行里至少有一条 `:outbox/message "hook saw hook.demo/echo"`，最后一行里能看到 `:hook-fired`。

3. 实现 restore-path validation 后，用一个两阶段 smoke 验证 persisted loaded package 的 invalid hook 会让新的 `create-runtime` 硬失败。这里一定要修改 package store 里的真实 `package.edn`，而不是去改 `state.edn`，因为 restore 时 package manifest 的 source of truth 仍然是 `.grass-runtime/packages/<package>/<version>/package.edn`。

       rm -rf .grass-runtime-hook-restore
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-restore\"}) files {\"package.edn\" (pr-str {:name \"restore.hook\" :version \"0.1.0\" :description \"Restore hook\" :entry {:ns 'grass.restore.hook :files [\"src/grass/restore/hook.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :hook-handler :name \"ok\" :hook-point :heartbeat-start :var 'grass.restore.hook/ok-hook :description \"ok\"}]}) \"src/grass/restore/hook.clj\" \"(ns grass.restore.hook)\\n\\n(defn ok-hook [ctx payload] :ok)\\n\"}] (rt/package-create! runtime {:files files}) (rt/package-test! runtime {:package \"restore.hook\"}) (rt/package-load! runtime {:package \"restore.hook\"}) (println :loaded))"
       perl -0pi -e 's/:heartbeat-start/:after-llm-response/' .grass-runtime-hook-restore/packages/restore.hook/0.1.0/package.edn
       clojure -M -e "(require '[grass.runtime :as rt]) (try (rt/create-runtime {:workspace-dir \".grass-runtime-hook-restore\"}) (catch clojure.lang.ExceptionInfo ex (println (pr-str (ex-data ex))))))"

   预期最后一条命令打印出的 `ex-data` 至少包含 `:kind :grass/package-restore-failed`、`:cause-kind :grass/unknown-hook-point`、`:package \"restore.hook\"`。

4. 实现 `:tool-failed` 后，用一个故意抛错的 tool 验证失败 hook 会被触发，但原始异常仍保留给调用方。

       rm -rf .grass-runtime-hook-tool-failed
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-tool-failed\"}) files {\"package.edn\" (pr-str {:name \"hook.fail\" :version \"0.1.0\" :description \"Tool failed hook\" :entry {:ns 'grass.hook.fail :files [\"src/grass/hook/fail.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :tool :name \"boom\" :var 'grass.hook.fail/boom-tool :description \"boom\" :input-schema {:type \"object\"}} {:type :hook-handler :name \"observe-failure\" :hook-point :tool-failed :var 'grass.hook.fail/on-failed :description \"observe\"}]}) \"src/grass/hook/fail.clj\" \"(ns grass.hook.fail)\\n\\n(defn boom-tool [ctx args] (throw (ex-info \\\"boom\\\" {:kind :demo/boom})))\\n\\n(defn on-failed [ctx payload] ((:notify ctx) {:message (str \\\"tool failed \\\" (:tool-id payload))}))\\n\"}] (rt/package-create! runtime {:files files}) (rt/package-test! runtime {:package \"hook.fail\"}) (rt/package-load! runtime {:package \"hook.fail\"}) (try (rt/tool-call runtime {:tool-id \"hook.fail/boom\" :arguments {}}) (catch clojure.lang.ExceptionInfo ex (println (pr-str {:kind (:kind (ex-data ex)) :message (.getMessage ex)})))) (println (pr-str (map :outbox/message (:outbox (rt/runtime-snapshot runtime))))) (println (pr-str (map :event/type (:events (rt/runtime-snapshot runtime))))))"

   预期第一行仍打印原始 tool 异常，例如 `{:kind :demo/boom :message "boom"}`；outbox 里同时出现 `"tool failed hook.fail/boom"`；事件里出现 `:hook-fired` 而不是新的顶层失败替换原异常。

5. 加一个多 handler 顺序 smoke，证明同一 hook point 下的执行顺序真的是按 handler 短名字典序（并以 fully-qualified name 做 tie-break），而不是 map iteration 巧合。

       rm -rf .grass-runtime-hook-order
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-order\"}) files-a {\"package.edn\" (pr-str {:name \"hook.alpha\" :version \"0.1.0\" :description \"alpha\" :entry {:ns 'grass.hook.alpha :files [\"src/grass/hook/alpha.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :hook-handler :name \"z-last\" :hook-point :after-tool-execute :var 'grass.hook.alpha/z-last :description \"z\"}]}) \"src/grass/hook/alpha.clj\" \"(ns grass.hook.alpha)\\n\\n(defn z-last [ctx payload] ((:notify ctx) {:message \\\"z-last\\\"}))\\n\"} files-b {\"package.edn\" (pr-str {:name \"hook.beta\" :version \"0.1.0\" :description \"beta\" :entry {:ns 'grass.hook.beta :files [\"src/grass/hook/beta.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :tool :name \"echo\" :var 'grass.hook.beta/echo-tool :description \"echo\" :input-schema {:type \"object\"}} {:type :hook-handler :name \"a-first\" :hook-point :after-tool-execute :var 'grass.hook.beta/a-first :description \"a\"}]}) \"src/grass/hook/beta.clj\" \"(ns grass.hook.beta)\\n\\n(defn echo-tool [ctx {:keys [value]}] value)\\n(defn a-first [ctx payload] ((:notify ctx) {:message \\\"a-first\\\"}))\\n\"}] (rt/package-create! runtime {:files files-a}) (rt/package-test! runtime {:package \"hook.alpha\"}) (rt/package-load! runtime {:package \"hook.alpha\"}) (rt/package-create! runtime {:files files-b}) (rt/package-test! runtime {:package \"hook.beta\"}) (rt/package-load! runtime {:package \"hook.beta\"}) (rt/tool-call runtime {:tool-id \"hook.beta/echo\" :arguments {:value \"ok\"}}) (println (pr-str (map :outbox/message (:outbox (rt/runtime-snapshot runtime))))))"

   预期 outbox 末尾两条消息顺序是 `"a-first"` 然后 `"z-last"`，即使这两个 handler 来自不同 package。

6. 接完 control hooks 后，重跑测试，并用离线 heartbeat smoke 验证 `:heartbeat-start` 和 `:heartbeat-finished`。

       clojure -M:test
       clojure -M -e "(require '[grass.runtime :as rt] '[grass.control.heartbeat :as hb]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-heartbeat\"}) files {\"package.edn\" (pr-str {:name \"hook.heartbeat\" :version \"0.1.0\" :description \"Heartbeat hook\" :entry {:ns 'grass.hook.heartbeat :files [\"src/grass/hook/heartbeat.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :hook-handler :name \"on-start\" :hook-point :heartbeat-start :var 'grass.hook.heartbeat/on-start :description \"start\"} {:type :hook-handler :name \"on-finish\" :hook-point :heartbeat-finished :var 'grass.hook.heartbeat/on-finish :description \"finish\"}]}) \"src/grass/hook/heartbeat.clj\" \"(ns grass.hook.heartbeat)\\n\\n(defn on-start [ctx payload] ((:notify ctx) {:message \\\"heartbeat start\\\"}))\\n(defn on-finish [ctx payload] ((:notify ctx) {:message \\\"heartbeat finish\\\"}))\\n\"}] (rt/package-create! runtime {:files files}) (rt/package-test! runtime {:package \"hook.heartbeat\"}) (rt/package-load! runtime {:package \"hook.heartbeat\"}) (hb/run-heartbeat! runtime {:run-turn (fn [_] {:final-response \"ok\" :tool-calls []})}) (println (pr-str (map :outbox/message (:outbox (rt/runtime-snapshot runtime))))) (println (pr-str (map :event/type (:events (rt/runtime-snapshot runtime))))))"

   预期 outbox 里依次出现 `"heartbeat start"` 和 `"heartbeat finish"`，事件里出现 `:heartbeat-start`、`:hook-fired`、`:heartbeat-finished`。

7. 最后补一个 heartbeat failure smoke，证明 `:heartbeat-failed` hook 即使自己再失败，也不会覆盖原始 heartbeat 异常。

       rm -rf .grass-runtime-hook-heartbeat-failed
       clojure -M -e "(require '[grass.runtime :as rt] '[grass.control.heartbeat :as hb]) (let [runtime (rt/create-runtime {:workspace-dir \".grass-runtime-hook-heartbeat-failed\"}) files {\"package.edn\" (pr-str {:name \"hook.heartbeat.fail\" :version \"0.1.0\" :description \"Heartbeat failed hook\" :entry {:ns 'grass.hook.heartbeat.fail :files [\"src/grass/hook/heartbeat/fail.clj\"]} :tests {:namespaces [] :files []} :exports [{:type :hook-handler :name \"explode-on-failed\" :hook-point :heartbeat-failed :var 'grass.hook.heartbeat.fail/explode-on-failed :description \"explode\"}]}) \"src/grass/hook/heartbeat/fail.clj\" \"(ns grass.hook.heartbeat.fail)\\n\\n(defn explode-on-failed [ctx payload] (throw (ex-info \\\"hook boom\\\" {:kind :demo/hook-boom})))\\n\"}] (rt/package-create! runtime {:files files}) (rt/package-test! runtime {:package \"hook.heartbeat.fail\"}) (rt/package-load! runtime {:package \"hook.heartbeat.fail\"}) (try (hb/run-heartbeat! runtime {:run-turn (fn [_] (throw (ex-info \\\"runner boom\\\" {:kind :demo/runner-boom})))}) (catch clojure.lang.ExceptionInfo ex (println (pr-str {:kind (:kind (ex-data ex)) :message (.getMessage ex)})))) (println (pr-str (map :event/type (:events (rt/runtime-snapshot runtime))))))"

   预期打印出的异常仍是原始 heartbeat 异常，例如 `{:kind :demo/runner-boom :message "runner boom"}`；事件里还应出现 `:heartbeat-failed` 和 `:hook-failed`，证明 failure hook 被观察到但没有替换原错误。

## Validation and Acceptance

只有当下面这些行为都能被观察到时，这份 Hook MVP 才算完成。

第一，hook point 必须是 runtime 合同，而不是 package 自说自话。一个 package 若声明未知 hook point，`package-load!` 必须失败，并给出结构化异常，指出哪个 package、哪个 hook point、有哪些已知 point。

第二，hook handler 必须真正执行。加载一个声明 `:after-tool-execute` 的 package 后，再执行某个 tool，用户应能从 outbox、event log 或其他可见 side effect 里观察到 handler 运行过，而不是只在 registry 里看见它的名字。

第三，hook 失败必须可见但 non-fatal。若某个 handler 抛异常，runtime state 里应留下 `:hook-failed` event 和错误消息；与此同时，触发它的 tool 调用、notification enqueue 或 heartbeat 流程仍按原合同继续。测试必须至少覆盖一次这种失败路径。

第四，tool hooks 和 control hooks 都必须存在。至少 `:before-tool-execute`、`:after-tool-execute`、`:tool-failed`、`:notification-arrive`、`:preset-switched`、`:heartbeat-start`、`:heartbeat-finished`、`:heartbeat-failed` 这些 point 都要能被 package 订阅并触发。

第五，执行顺序必须是确定性的。多个 package 同时订阅同一个 point 时，测试应能证明 runtime 按 handler 短名的顺序依次执行，并在同名时用 fully-qualified name 做稳定 tie-break，而不是依赖 map iteration 或 JVM 巧合。

第六，restore 语义必须和 load-time contract 一致。若 persisted loaded package 的 hook point 已不合法，新的 `create-runtime` 必须失败并指出问题；runtime 不得静默跳过该 package，也不得自动把它降级成未加载状态。

第七，`heartbeat-failed` hook 不得掩盖原始异常。测试必须证明：即使 failure hook 自己再抛错，调用 `run-heartbeat!` 的一方收到的仍然是最初的 heartbeat throwable。

强制性的自动化验收仍然是 `clojure -M:test`。强制性的行为验收是至少一个本地 smoke 场景能展示“调用 tool 后 hook 向 outbox 写消息”、至少一个 restore smoke 场景能展示 invalid persisted hook 会阻止新的 runtime 启动、至少一个多 handler smoke 能展示字典序执行、以及至少一个离线 heartbeat smoke 能展示 heartbeat hooks 会被 fire，外加一个 heartbeat failure smoke 证明原始异常不会被 failure hook 覆盖。若这些测试或 smoke 缺任何一项，这个阶段都不算完成。

## Idempotence and Recovery

这份计划的实现步骤应当是幂等的。重复调用 `create-runtime` 不应制造多份 hook point registry；重复调用 `save-runtime!` 不应持久化任何 live hook invocation state；重复执行同一个 smoke 场景时，只要先删除对应的临时 workspace 目录，就应得到同样结果。

实现过程中最安全的顺序是：先加 hook point registry 和 load-time validation，再加 tool hooks，再加 control hooks，最后补文档和 smoke。不要先把全部 point 一起接进去再统一调试，否则很难分辨是 contract 错、dispatch 错、还是某条具体 lifecycle seam 的 payload 错。

如果中途出现“hook 执行后主流程也失败”的连锁问题，优先确认是否错误复用了完整 tool context，或让 hook exception 冒泡回了主流程。最安全的回退方式是先保留 registry 和 validation，只临时移除某个具体 point 的 `run-hooks!` 接线，而不是回滚整个 hook engine。

## Artifacts and Notes

当前工作树里，hook 的现状可以用下面三句概括：

    manifest 已支持 :type :hook-handler
    package-load! 已把 hook-handler 注册到 :hook-handler-registry
    runtime 还没有任何 hook execution path

实现完成后，本计划期望看到的最小事件序列之一应接近下面这样：

    :hook-fired {:hook-point :before-tool-execute ...}
    :tool-called {...}
    :hook-fired {:hook-point :after-tool-execute ...}

实际字段名不必完全照抄这段示意，但必须能让读者一眼分辨：hook point 发生了，handler 被触发了，主流程也继续了。不要把 hook point 名本身和 event type 混成一回事；本计划的默认事件模型仍然是 `:hook-fired` / `:hook-failed` 加 payload 中的 `:hook-point`。如果实现者想让 hook handler 自己再发消息，本阶段唯一保证存在的公开副作用入口是 `:notify`，不是“任意自定义 runtime event API”。

## Interfaces and Dependencies

在 [src/grass/runtime/lifecycle/hooks.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/hooks.clj) 中定义至少等价于下面职责的接口：

    (defn default-hook-points [] => {:notification-arrive {...} :tool-failed {...} ...})
    (defn hook-point-known? [snapshot hook-point] => boolean)
    (defn hook-handlers-for [snapshot hook-point] => sorted-vector)
    (defn run-hooks! [runtime {:keys [hook-point session payload]}] => {:hook-point ... :invoked [...] :failures [...]})

在 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 中，runtime state 最终必须包含：

    :hook-point-registry
    :hook-handler-registry

其中 `:hook-point-registry` 是 runtime-owned contract，不持久化；`:hook-handler-registry` 继续从 loaded packages 派生。

在 [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj) 中，`resolve-package-exports` 必须在处理 `:hook-handler` export 时校验 `:hook-point` 是否存在；未知 point 抛出 `:grass/unknown-hook-point`。在 [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj) 中，restore 对 persisted loaded package 做相同校验；若失败，必须抛出 `:grass/package-restore-failed`，并在 ex-data 中保留 `:cause-kind :grass/unknown-hook-point`、`:package`、`:hook-point` 和 `:known-hook-points`。

在 [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj) 中，`invoke-tool` 的执行路径最终必须满足：

    resolve tool
    fire :before-tool-execute hooks
    call tool var
    on success: append :tool-called event -> fire :after-tool-execute hooks -> return original tool result
    on failure: fire :tool-failed hooks -> rethrow original tool throwable

在 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj)、[src/grass/control/preset.clj](/Users/mike/projs/main/grass/src/grass/control/preset.clj)、[src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj) 中，成功接线后的触发点至少应为：

    enqueue-notification! -> :notification-arrive
    switch-preset! -> :preset-switched
    run-heartbeat! start -> :heartbeat-start
    run-heartbeat! success -> :heartbeat-finished
    run-heartbeat! failure -> :heartbeat-failed

hook handler 的稳定函数签名固定为：

    (fn [ctx payload] ...)

这里的 `ctx` 是受限 hook context，不等同于 tool context。MVP 中它至少提供 `:runtime`、`:session`、`:hook-point`、`:runtime-inspect`、`:notify`。不要在本阶段扩大到 `:call-tool` 或 package lifecycle API。

Revision note: 2026-03-29 / Codex. 初始创建 `mvp-next-v3-hook` ExecPlan。基于当前代码与 `mvp-next-v2` 已完成的 durable runtime，明确把下一阶段收敛为“让 hook-handler 真正执行”的最小 Hook MVP，并提前写死 unknown hook point、restricted hook context、non-fatal failure 和 deterministic ordering 这些边界，避免实现时再次在 hook 是 sidecar 还是 gatekeeper 上发散。

Revision note: 2026-03-29 / Codex. 根据 review 修补计划缺口：补上 `:tool-failed` 这条缺失的 tool lifecycle seam；明确 restore 期间遇到 invalid persisted hook 必须硬失败；并把 `heartbeat-failed` hook 不能覆盖原始异常写成硬合同和测试要求。

Revision note: 2026-03-29 / Codex. 根据第二轮 review 修补验证与表述问题：restore smoke 现在修改 package store 中真实的 `package.edn`，与 v2 的 source-of-truth 合同保持一致；手工验收新增了多 handler 顺序 smoke；同时把 hook handler 能做的副作用表述收紧为 `:notify` 和 runtime-owned hook events，避免暗示存在未定义的自定义 event API。

Revision note: 2026-03-29 / Codex. 完成 Hook MVP 实现并同步文档：新增 `src/grass/runtime/lifecycle/hooks.clj`、把 hook contract 接入 loader/restore/runtime bootstrap、把 execution seam 接入 tool/notification/preset/heartbeat，并补齐自动化测试与设计文档。实现中发现 fully-qualified handler name 会污染跨 package 顺序，于是把排序修正为“导出短名优先、全名 tie-break”，与 smoke 期望保持一致。
