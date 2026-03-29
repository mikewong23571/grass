# mvp-next-v2

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds.

This document must be maintained in accordance with [.agent/PLANS.md](/Users/mike/projs/main/grass/.agent/PLANS.md).

## Purpose / Big Picture

`mvp-next-v1` 已经把 Grass 推进到“运行时感知闭环”：runtime 会自动带上 `grass.core`、preset、notifications，手动 heartbeat 也能按 `preset -> lenses -> prompt -> dynamic tools` 跑完一轮。`mvp-next-v2` 要把这个“一次呼吸”推进成“可以持续活着的最小运行时”：runtime 的控制状态会落盘，JVM 重启后仍能恢复当前 preset 与未处理 notifications；Agent 可以显式标记 notification 已读/已处理；宿主可以启动一个最小 heartbeat loop，让 runtime 自己连续触发下一轮 heartbeat，而不是每次都靠人手动执行一次。

这份计划完成后，一个完全不了解仓库的人应该能观察到三个新行为。第一，使用同一个 `workspace-dir` 再次 `create-runtime` 时，新的 runtime 实例能恢复上一次保存的 preset、notifications、outbox、recent events，以及用户 package 的 package metadata 与已加载状态。第二，notifications 不再只是“不断重复出现在 lens 里”的只读消息：Agent 或测试可以通过 `grass.core/notification-mark` 显式把某条消息标为 `:read`、`:handled` 或 `:dismissed`，之后下一次 heartbeat 的 notifications lens 会反映这一变化。第三，显式启动一个最小 heartbeat loop 后，runtime 会按固定间隔反复调用 `run-heartbeat!`，把每一轮的开始、结束、错误、下一次计划时间写回 runtime state；停止 loop 后，不会留下悬挂线程或重复调度器。

## Progress

- [x] (2026-03-29 12:28Z) 复读 `.agent/PLANS.md`、`doc/runtime/mvp-next-v1.md`、`doc/runtime/grass-runtime-v2-design.md`、`doc/runtime/grass-runtime-v2-mvp.md`，并对照当前 `src/grass/{runtime,control,perception,execution,grass}.clj` 代码确认 `mvp-next-v2` 的合理边界是“持久化 control state + notification lifecycle + 最小 scheduler”，而不是直接进入 hook engine 或 stateful tool。
- [x] (2026-03-29 12:28Z) 新建 `doc/runtime/mvp-next-v2.md` ExecPlan，明确下一阶段的范围、模块边界、恢复语义、验收方式和暂不实现的部分。
- [x] (2026-03-29 12:37Z) 基于计划评审补充恢复边界：明确 package source files 仍以 `packages/` 目录为唯一 source of truth，restore 时必须重建 file index、保留同一个 `:runtime/id`，并把 heartbeat metadata / event retention 的持久化时机写成可测试合同。
- [x] (2026-03-29 13:10Z) 实现 runtime 持久化与恢复：新增 `src/grass/runtime/persistence.clj`，把 control state / notifications / recent events 写入 `.grass-runtime/{state,notifications,events}.edn`，并在同一 `workspace-dir` 上恢复 `:runtime/id`、preset、outbox、heartbeat metadata、recent events，以及 user package file index 与 loaded registries。
- [x] (2026-03-29 13:10Z) 实现 notification lifecycle 闭环：`notifications` lens 现在显示 `id status type source: content`，新增 `grass.core/notification-mark` tool，并把该 tool 暴露到所有 heartbeat preset；`mark-notification!` 支持 `:read` / `:handled` / `:dismissed`，且状态变化会进入 event log 并持久化。
- [x] (2026-03-29 13:10Z) 实现最小 heartbeat scheduler：新增 `src/grass/control/scheduler.clj`，提供同步 `run-heartbeat-loop!` 与异步 `start-heartbeat-loop!` / `stop-heartbeat-loop!` / `heartbeat-loop-running?`，heartbeat metadata 会在 loop start / per-run update / failure / stop 时写回 durable state。
- [x] (2026-03-29 13:10Z) 补齐自动化测试和宿主入口：新增 persistence / notification / scheduler 测试，扩展 builtin 与 heartbeat metadata 断言，新增 `--mode heartbeat-loop` CLI；`clojure -M:test` 与 `clojure -M:lint` 已通过。真实 Codex CLI smoke 未执行，本阶段仍以自动化测试为主验收。

## Surprises & Discoveries

- Observation: 当前 `create-runtime` 只会 bootstrap builtin package 和 preset registry，不会从 `workspace-dir` 读取任何先前 state。
  Evidence:
    [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 在 `create-runtime` 中只调用 `builtin/bootstrap-builtins` 和 `state/create-runtime-state`；当前仓库没有 `load-state!`、`state.edn` 读取或 package metadata restore 路径。

- Observation: package source 文件已经写进 `.grass-runtime/packages/<name>/<version>/`，但 package metadata 仍只存在内存里。
  Evidence:
    [src/grass/runtime/package_store.clj](/Users/mike/projs/main/grass/src/grass/runtime/package_store.clj) 只负责 `write-package-files!` / `package-file`；当前代码没有把 `:package/status`、`:package/last-test`、`:package/loaded-exports` 等 metadata 落盘到任何 EDN 文件。

- Observation: 当前 notifications 已经有 `mark-notification!` helper，但 Agent 没有办法从 heartbeat tool surface 调用它，也无法在 notifications lens 中看到 notification id。
  Evidence:
    [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj) 已实现 `mark-notification!`；但 [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj) 只导出 `notify`，没有 `notification-mark` tool，而 `notifications-lens` 也只渲染 `source: content`，没有 `:notification/id`。

- Observation: 当前 `run-heartbeat!` 已经接受 fake `:run-turn`，这让 scheduler 的自动化测试可以完全离线运行，不必依赖真实 Codex。
  Evidence:
    [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj) 的 `run-heartbeat!` 会优先调用注入的 `:run-turn`，并已在 [test/grass/control/heartbeat_test.clj](/Users/mike/projs/main/grass/test/grass/control/heartbeat_test.clj) 中证明这条路径可用。

- Observation: 当前 heartbeat demo 已经暴露出“runtime 长期运行后输出会越来越长”的迹象，因此 v2 必须把 heartbeat metadata 和 event retention 明确下来。
  Evidence:
    当前 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) 的 `runtime-inspect-summary` 已把 recent events 限制到最后 5 条；若 scheduler 持续写入 heartbeat-start/finished/failed 事件，却没有明确 retention/summary 合同，demo 和 prompt 都会继续膨胀。

- Observation: restore 时不能把 builtin `grass.core` 当普通 loaded package 重新走 `load-package-entry!`，否则会先 `remove-ns 'grass.core` 再因为没有 entry files 无法恢复，连带破坏后续 tool/lens 解析。
  Evidence:
    首轮实现里 `reload-loaded-packages` 没有排除 builtin package，`clojure -M:test` 在 persistence / scheduler 测试中稳定报出 `Unable to resolve export var grass.core/notifications-lens`；修正为“只 reload persisted user packages，builtin 直接沿用 blank-state”后恢复正常。

- Observation: `find-ns` / `ns-resolve` 对 builtin tool/lens 的解析在长测试进程里不够鲁棒，统一改成 `requiring-resolve` 更符合 runtime restore 与 CLI 场景。
  Evidence:
    [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj)、[src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj) 和 [src/grass/perception/lens.clj](/Users/mike/projs/main/grass/src/grass/perception/lens.clj) 在切换为 `requiring-resolve` 后，builtin wrapper 调用、restore 后的 export rebuild、以及 heartbeat prompt 中的 lens 渲染都恢复稳定。

## Decision Log

- Decision: `mvp-next-v2` 的主题是“persistent scheduled heartbeat”，不扩 scope 到 hook engine、stateful tool runtime、普通 package tools 直接暴露到 preset dynamic tools。
  Rationale: `mvp-next-v1` 已经证明一次 heartbeat 可以跑通；当前最大的结构缺口是 runtime 跨实例恢复与连续运行，而不是更多能力面。若现在同时引入 hook engine 或 tool-state，会把“runtime 是否真的活起来了”这个问题继续推迟。
  Date/Author: 2026-03-29 / Codex

- Decision: v2 的持久化文件采用多文件 EDN，而不是把所有内容塞进一个单独大对象。
  Rationale: 设计文档已经把 `state.edn` 与 `notifications.edn` 分开表达；本阶段继续沿着这个边界实现更容易推理。推荐至少使用 `.grass-runtime/state.edn`、`.grass-runtime/notifications.edn`、`.grass-runtime/events.edn` 三个文件，其中 `state.edn` 负责当前 preset、policies、outbox、heartbeat metadata 与 package metadata，`notifications.edn` 负责 notification 列表，`events.edn` 负责最近事件。
  Date/Author: 2026-03-29 / Codex

- Decision: 运行时恢复不尝试持久化 JVM 类加载器或 Codex thread；恢复语义是“数据恢复 + 必要的 package reload”，不是“进程镜像恢复”。
  Rationale: 当前 loaded package 的真正可调用能力来自 namespaces 被重新 `load-file` 之后的 live vars。EDN 只适合保存 package metadata 与 manifest，不适合保存 JVM live object。本阶段的恢复语义应明确定义为：新的 runtime 实例读取磁盘数据，重建 packages map，对标记为 `:loaded` 的 package 重新走 `loader/load-package-entry!` 与 `resolve-package-exports`，然后 rebuild registries。
  Date/Author: 2026-03-29 / Codex

- Decision: notification lifecycle 采用显式工具操作，而不是 heartbeat 自动把“看过的 notification”标为 handled。
  Rationale: 自动标记会把“Agent 看见了”与“Agent 真的处理完了”混为一谈，也会让测试很难推断为什么某条 notification 消失。显式 `grass.core/notification-mark` 更符合运行时治理语义：状态变化必须由工具调用或宿主操作触发，并进入 event log。
  Date/Author: 2026-03-29 / Codex

- Decision: scheduler 的核心实现采用固定间隔、单工作线程、同步执行 heartbeat；测试以可限制迭代次数的同步 loop 为主，异步 wrapper 只作为宿主与 CLI 辅助。
  Rationale: 这一步的目标是证明 runtime 能连续呼吸，而不是优化调度算法。单工作线程可以直接避免 heartbeat 重叠执行；同步 loop 更适合离线测试和 deterministic 验证；异步 `start/stop` wrapper 只是把同一条逻辑包一层后台壳。
  Date/Author: 2026-03-29 / Codex

- Decision: `notifications` lens 在 v2 必须展示 notification id 和当前 status，至少保证 Agent 可以从 prompt 中直接知道要操作哪一条消息。
  Rationale: 如果 heartbeat prompt 里没有可操作标识，新增 `notification-mark` tool 仍然难以被 Agent 正确使用。让 lens 输出 id/status 是 notification lifecycle 闭环的必要条件，不是可选美化。
  Date/Author: 2026-03-29 / Codex

- Decision: events 持久化在本阶段只要求“最近事件可恢复”，不要求无限增长的 append-only 永久日志。
  Rationale: 真实 runtime 当然可能需要完整审计日志，但 v2 的当前目标是让 restart 后 prompt 和 demo 还能看到最近发生了什么，而不是立刻实现无界历史归档。本阶段把 retention 固定为最近 200 条事件；事件在每次 append 后就裁剪，再写入 `events.edn`，这样测试、restore 和 CLI 摘要都能得到稳定行为。
  Date/Author: 2026-03-29 / Codex

- Decision: user package 的源码真实来源始终是 `.grass-runtime/packages/<package>/<version>/`；`state.edn` 只保存恢复所需 metadata，不保存源码内容副本。
  Rationale: 当前 package store 已经把源码文件写进磁盘目录，若再把完整源码内容复制进 `state.edn`，就会出现两份 source of truth。v2 的恢复机制应明确为：`state.edn` 保存 package manifest、status、timestamps，以及足以重建文件索引的最小信息；restore 时再从 package store 递归枚举实际文件，重建 `:package/files` 的相对路径索引，保证 `package-read`、`package-test!`、`package-load!` 对 `:created`、`:tested`、`:loaded` package 都仍然可用。
  Date/Author: 2026-03-29 / Codex

- Decision: 使用同一个 `workspace-dir` restore 时，`:runtime/id` 保持不变；只有全新 workspace 才生成新的 runtime id。
  Rationale: 这份计划把 restore 定义成“同一逻辑 runtime 的数据延续”，而不是“新 session 继承部分状态”。保留 `:runtime/id` 能让 events、调试输出和 smoke transcript 在重启前后保持同一身份；若未来需要区分进程实例，再单独引入新的非持久化 session 字段，而不是在 v2 模糊 `:runtime/id` 的语义。
  Date/Author: 2026-03-29 / Codex

- Decision: heartbeat metadata 的每次结构化变化都必须立即持久化，包括 loop start、每轮 start/finish/failure、next-run-at 更新和 loop stop。
  Rationale: 验收要求 restore 后能看见真实的 heartbeat metadata；若只在部分 public facade 或事件追加时保存，crash/stop 后会恢复出过期状态。把保存触发点绑定到每次 `:heartbeat` 结构变化，才能让 scheduler 的成功路径、失败路径和停止路径都具备一致的 durability 语义。
  Date/Author: 2026-03-29 / Codex

- Decision: restore 时 builtin `grass.core` 保持 blank-state 中已加载好的记录，不进入 persisted package reload 阶段。
  Rationale: builtin package 没有磁盘 entry files；若像 user package 一样先 reset namespaces 再 reload，会把 `grass.core` namespace 从当前 JVM 删除并导致后续 `tool-call` / lens 渲染失效。用户 package 仍按原计划从 `packages/` 目录重建 file index 并按需 reload。
  Date/Author: 2026-03-29 / Codex

- Decision: runtime 对 tool / lens / export var 的解析从 `find-ns` + `ns-resolve` 统一改为 `requiring-resolve`。
  Rationale: 这条路径更贴近“按符号解析可调用入口”的真实需求，也减少了 restore、测试进程长时间运行或 namespace 尚未显式 require 时的脆弱性。
  Date/Author: 2026-03-29 / Codex

## Outcomes & Retrospective

截至 2026-03-29 13:10Z，`mvp-next-v2` 的三条主线已经落地：runtime durable state、notification lifecycle、最小 heartbeat scheduler 都有代码、测试和 CLI 入口。现在用同一个 `workspace-dir` 重建 runtime 时，control state、recent events、notifications、outbox、heartbeat metadata 与 user package metadata 都会恢复；已是 `:loaded` 的 user package 会重新建立 registries；heartbeat loop 也已经可以同步测试或异步启动/停止。

本轮实现也验证了两个先前在计划里写下的边界是正确的。第一，restore 必须是“数据恢复 + user package reload”，不是把所有 loaded package 一视同仁重放；builtin `grass.core` 需要作为 blank-state 的稳定基座保留。第二，最小 scheduler 的确不需要复杂并发模型：单 future 包一层同步 loop，就足以证明 runtime 可以连续呼吸，同时把 stop / failure 语义保持可测试。

尚未执行的只剩“依赖真实 Codex 凭证的 CLI smoke”。这不阻塞当前阶段验收，因为本阶段的核心合同已经由 `clojure -M:test` 与 `clojure -M:lint` 固定下来。

## Context and Orientation

这是一个 Clojure 仓库。当前公开 runtime facade 在 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)。`mvp-next-v1` 已经让 runtime 具备最小控制状态：`create-runtime` 会自动带上 builtin `grass.core` package、默认 preset、preset registry、notifications、policies、outbox；`run-heartbeat!` 会按当前 preset 组装 prompt，创建一个新的 Codex thread，执行一轮工具循环，并把结果写回 runtime。相关代码主要在 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)、[src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj)、[src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj)、[src/grass/perception/prompt.clj](/Users/mike/projs/main/grass/src/grass/perception/prompt.clj) 和 [src/grass/execution/tool_defs.clj](/Users/mike/projs/main/grass/src/grass/execution/tool_defs.clj)。

当前 package store 已经会把 package 文件写到磁盘。路径规则由 [src/grass/runtime/package_store.clj](/Users/mike/projs/main/grass/src/grass/runtime/package_store.clj) 定义，实际目录形如 `.grass-runtime/packages/<package>/<version>/...`。但是 package metadata、notifications、preset、policies、outbox、events 和 heartbeat metadata 现在都还只存在内存里的 atom 中；重启 JVM 后，新的 runtime 实例不会读取任何旧状态。

本计划里会用到几个词。`Durable state` 指“写进磁盘、在新的 runtime 实例里还能恢复出来的数据”，本仓库里建议以 `.edn` 文件的形式放进 `.grass-runtime/`。`Restore` 指“新的 runtime 实例读取 durable state，重新得到与上一次兼容的 runtime snapshot”；这里的 restore 不等于保存整个 JVM 进程，它只恢复数据，并在必要时重新加载 package namespaces。`Scheduler` 指一个会等待一段时间，然后再次调用 `run-heartbeat!` 的最小控制循环；它不是复杂任务编排器，也不是 OS daemon，只是本仓库里重复触发 heartbeat 的一层控制逻辑。`Notification lifecycle` 指一条 notification 从 `:unread` 进入 `:read`、`:handled` 或 `:dismissed` 的状态变化过程；v2 要求这种变化是可见、可测试、可通过工具显式触发的。

`mvp-next-v2` 以 [doc/runtime/mvp-next-v1.md](/Users/mike/projs/main/grass/doc/runtime/mvp-next-v1.md) 为前置阶段，但这份文档本身必须自洽。对于实现者来说，当前代码最关键的事实是：`run-heartbeat!` 已经存在且可离线 fake；notification helper 已经存在但还没有 Agent 可用的闭环；scheduler 还完全不存在；恢复路径也完全不存在。下一阶段不是要重写 v1，而是要给它加上“跨实例延续”和“连续运行”的骨架。

这里再把 restore 的边界说死。`package store` 指 `.grass-runtime/packages/<package>/<version>/` 这棵目录树，它保存 package 的实际源码文件，是 user package source files 的唯一 source of truth。`package metadata` 指 `state.edn` 里用于恢复 runtime 行为的结构化字段，例如 manifest、status、timestamps 和 loaded namespace 信息。v2 的恢复必须同时满足两件事：第一，`state.edn` 不保存第二份源码内容；第二，restore 后 `:created`、`:tested`、`:loaded` 三种 user package 都仍然能被 `package-read`、`package-test!` 和 `package-load!` 使用，因此 restore 过程必须从 package store 重新枚举文件并重建内存中的 file index，而不是只恢复 `:loaded` package 的 registry 可见性。

下一阶段预计会涉及这些文件与模块：

- [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)：扩展 `create-runtime` 的 restore 逻辑，并在 mutating facade 后触发持久化。
- [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj)：增加 heartbeat metadata，并提供适合 persistence 的序列化/裁剪边界。
- [src/grass/runtime/package_store.clj](/Users/mike/projs/main/grass/src/grass/runtime/package_store.clj)：如需从磁盘恢复 package file list 或 manifest，这里是 package workspace helper 的宿主。
- [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj)：扩展 notification status helper，并作为 persistence 读写与 lifecycle 的控制层入口之一。
- [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj)：更新 notifications lens 的输出，并新增 `notification-mark` tool。
- [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj)：给 heartbeat 返回值与 event 流加入 scheduler 可消费的 metadata。
- 新增 [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj)：负责把 runtime 的 durable 部分写到 `.edn` 文件，并在启动时读回。
- 新增 [src/grass/control/scheduler.clj](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj)：负责 heartbeat loop 的同步 driver 与异步 wrapper。
- [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj)：新增 heartbeat loop demo / CLI mode，例如 `--mode heartbeat-loop`，并允许显式传入 `workspace-dir`、`interval-ms`、`iterations`。

## Plan of Work

### Milestone 1: 让 runtime state 真正可恢复

这个里程碑结束后，runtime 不再只是“进程内存里的活对象”，而是开始具备最小 durability。用户可见结果是：在同一个 `workspace-dir` 中先创建 runtime、切换 preset、写入 notification、创建并加载 package，然后在新的 JVM 进程里再次调用 `create-runtime`，新的 runtime snapshot 会恢复这些控制状态和 package metadata。完成后运行测试，预期能看到“新的 runtime 实例”恢复出与上一次兼容的 `:preset`、notifications、outbox、events 与 loaded package registries。

首先新增 [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj)。这个 namespace 负责 durable file layout 和 EDN 序列化/反序列化。推荐使用三份文件：

    .grass-runtime/state.edn
    .grass-runtime/notifications.edn
    .grass-runtime/events.edn

`state.edn` 至少保存 `:runtime/id`、`:current-package`、`:preset`、`:preset-registry`、`:policies`、`:outbox`、`:heartbeat` 与 user package metadata。这里的 package metadata 应包含足以重建 runtime 行为的字段，例如 `:package/name`、`:package/version`、`:package/description`、`:package/manifest`、`:package/declared-namespaces`、`:package/loaded-namespaces`、`:package/status`、`:package/last-test`、`:package/created-at`、`:package/updated-at`，以及一个只含相对路径的 file index，例如 `:package/file-paths`。不要把源码内容本身或派生 registries 持久化进去，因为源码真实内容已经在 `packages/` 目录里，registries 也本来就是派生的；恢复时应重新 rebuild。`notifications.edn` 保存 notifications 列表；`events.edn` 固定保存最近 200 条事件。内建 `grass.core` 不需要作为独立磁盘 package 写入 package store；restore 过程仍然先 bootstrap builtin package，再 merge persisted user packages。

随后更新 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)。`create-runtime` 需要先检查 `workspace-dir` 下是否已存在 persisted files。若不存在，行为保持为“创建一个全新 runtime”；若存在，则读取 durable state、保留 persisted `:runtime/id`、合并 builtin package、恢复 notifications/outbox/policies/preset/current-package/heartbeat metadata，并按下面顺序恢复 user packages。先根据 `state.edn` 中的 package metadata 与 `packages/<name>/<version>/` 目录重建每个 package 的 file index；这里必须验证磁盘上的 manifest 与 persisted metadata 指向同一个 package/version，若目录或关键文件缺失则直接抛出结构化异常，而不是悄悄降级状态。完成 file index 重建后，再仅对标记为 `:loaded` 的 user package 重新执行 package load 路径，具体包括 `loader/load-package-entry!` 与 `loader/resolve-package-exports`，最后 rebuild registries。这里必须明确：restore 的目标是“新的 runtime instance 看到与之前兼容的逻辑状态”，不是“把旧 JVM 的 live namespace 直接搬过来”。

为了让持久化真正发生，而不是只在测试里手动触发，更新 mutating public facade 的调用路径。至少这些函数完成状态变化后必须触发保存：`package-create!`、`package-test!`、`package-load!`、`switch-preset!`、`enqueue-notification!`、`mark-notification!`、`notify!`，以及 heartbeat 期间追加的事件。除此之外，任何 `:heartbeat` metadata 的结构化变化也必须立刻触发保存，包括 loop start、heartbeat start、heartbeat finish、heartbeat failure、`next-run-at` 更新和 loop stop。可以选择在各函数尾部显式调用 `persistence/save-runtime!`，也可以在 `state` helper 中引入统一的“更新后持久化”入口，但最终效果必须一致：一次成功的 public mutation 或 heartbeat metadata 变更完成后，对应的 durable file 也处于可恢复状态。

这个里程碑还要引入最小 heartbeat metadata。更新 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj)，给 runtime state 加入：

    :heartbeat {:status :idle
                :interval-ms nil
                :last-started-at nil
                :last-finished-at nil
                :next-run-at nil
                :failure-count 0
                :last-error nil}

这份 metadata 需要进入 `state.edn`，并在 restore 时重新读回。注意：后台 scheduler handle 不属于 durable state；它是 JVM live object，不得直接写进 EDN。`state.edn` 中若看到 `:status :running`，restore 过程不能自动恢复后台线程；应把它规范化为“最近一次 loop 在运行态退出”，例如恢复成 `:status :stopped` 或 `:idle`，同时保留 `last-started-at`、`last-finished-at`、`last-error` 和 `failure-count`，这样持久化状态既真实反映历史，又不会谎称新进程里已经自动重启 loop。

### Milestone 2: 补齐 notification lifecycle，让消息能真正“被处理完”

这个里程碑结束后，notifications 不再只是被动显示给 Agent 的只读文本，而是具备最小闭环。用户可见结果是：notifications lens 会展示 notification id 与 status；heartbeat prompt 中可以直接看到“哪一条消息还没处理”；`grass.core/notification-mark` 可以把某条 notification 标为 `:read`、`:handled` 或 `:dismissed`；下一次 heartbeat 时，notifications lens 会反映这个变化。完成后运行测试，预期至少有一条测试明确断言：一条被标记为 `:handled` 的 notification 不再出现在 unread notifications lens 中。

先更新 [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj)。`notifications-lens` 必须从“只显示 source 和 content”升级到“显示 id、type、source、status、content 的简洁摘要”，例如：

    [notifications]
    - n_123 unread human-message human: Inspect csv parser

不要在这一步引入复杂优先级排序；只要保证 unread notifications 稳定、可操作即可。同时为 `grass.core` 新增一个 tool export，例如 `notification-mark`，它的 wrapper 直接转发到 runtime facade：

    (notification-mark-tool ctx {:keys [notification status]})
    => delegates to grass.runtime/mark-notification!

对应的 `input-schema` 至少要求 `notification` 和 `status` 两个字段，`status` 本阶段只允许 `read`、`handled`、`dismissed` 这三个用户可理解的字符串，再由 runtime facade 规范化为关键字。

随后扩展 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj) 与 [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj)。`mark-notification!` 除了已有的状态更新，还必须进入 event log 并触发持久化。新增或补充 helper，至少让下列路径稳定：

    (unread-notifications snapshot) => unread-only vector
    (active-notifications snapshot) => non-terminal statuses
    (mark-notification! runtime notification-id :handled) => updated notification

同时更新 preset 默认配置。每个 preset 已经都带 `notifications` lens 和 `switch-preset`；在 v2 中，至少 `:home`、`:coding`、`:planning` 应直接暴露 `grass.core/notification-mark`，因为这些场景都需要让 Agent 关闭消息循环。`research` 是否暴露该 tool 也可以一并统一；建议四个 preset 全部暴露，避免“看得见消息但关不掉”的奇怪状态。

这个里程碑还要约束 notification restore 语义。恢复后的 notifications 列表必须保持原有 `:notification/id`、`:notification/status` 与时间戳，不允许重启时重新分配 id。否则 Agent 在上一次 heartbeat 中学到的 notification id，在新的 runtime 实例里就会失效。

### Milestone 3: 加上最小 scheduler，让 heartbeat 可以连续运行

这个里程碑结束后，runtime 将首次具备“不是只呼吸一次，而是能按节奏持续呼吸”的能力。用户可见结果是：宿主可以启动 heartbeat loop，runtime 会按固定间隔重复调用 `run-heartbeat!`，把每一轮的开始、结束、失败与下一次计划时间写回 state；宿主也可以安全地停止 loop。完成后运行测试，预期至少有一条测试明确断言：一个带 `:max-iterations 2` 的同步 loop 会触发两次 heartbeat，并在 state 中留下正确的 heartbeat metadata。

新增 [src/grass/control/scheduler.clj](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj)。这里建议把 scheduler 分成两层。第一层是测试友好的同步 driver，例如：

    (run-heartbeat-loop! runtime {:interval-ms 50
                                  :max-iterations 2
                                  :run-turn fake-run-turn
                                  :sleep-fn custom-sleep})

它在当前线程中执行，适合自动化测试和 deterministic 验证。第二层是宿主用的异步 wrapper，例如：

    (start-heartbeat-loop! runtime {:interval-ms 30000 ...}) => {:started true ...}
    (stop-heartbeat-loop! runtime) => {:stopped true ...}
    (heartbeat-loop-running? runtime) => boolean

异步实现推荐使用 JDK 自带的单线程 `ScheduledExecutorService` 或者一个单 `future` + sleep loop，但必须保证同一个 runtime 内不会并发重叠执行两个 heartbeat。最简单的实现方式是“单工作线程 + scheduleWithFixedDelay”或“单 future 串行循环”，不要在本阶段引入多 worker 或并发 heartbeat。

随后更新 [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj)。每次 `run-heartbeat!` 除了原有返回值，还应更新 `:heartbeat` metadata，例如：

    {:status :idle
     :interval-ms 30000
     :last-started-at "..."
     :last-finished-at "..."
     :next-run-at "..."
     :failure-count 0
     :last-error nil}

若 heartbeat 失败，`failure-count` 递增，`last-error` 保存简洁错误消息，并追加 `:heartbeat-failed` event；若成功，则清空 `last-error` 并写入新的 `next-run-at`。这里的“下一次计划时间”暂时只由 scheduler 决定，不要求让 Agent 自己返回调度建议；固定间隔已经足够证明 runtime loop 存在。无论成功路径还是失败路径，只要 `:heartbeat` 发生结构化变化，就必须在本轮结束前写盘，不能等下一次 public mutation 顺带保存。

为了让 CLI 和 smoke 验证更直接，更新 [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj)。新增一个新 mode，例如 `--mode heartbeat-loop`，支持这些基础参数：

    --workspace-dir <path>
    --preset <preset>
    --message <message>
    --interval-ms <n>
    --iterations <n>

`--iterations` 在 smoke 和测试场景中尤其重要，因为它允许 loop 在跑完固定轮数后自动退出，而不是永远挂在前台。CLI 输出至少要包含：loop 启动信息、每一轮 heartbeat 的 preset 与 final response 摘要、loop 停止信息，以及最终 heartbeat metadata。

### Milestone 4: 用测试和文档锁死“可恢复、可关闭、可连续运行”的合同

这个里程碑结束后，任何后续贡献者都可以从测试直接读出 v2 第二阶段的硬约束。用户可见结果是：`clojure -M:test` 不仅继续覆盖 v1 的 builtin/prompt/heartbeat 合同，还会覆盖 restart restore、notification lifecycle 和 heartbeat loop。完成后，仓库文档中的当前状态也会从“只有手动 heartbeat”更新为“已经有 durable state 与最小 scheduler”。

新增至少以下测试文件：

- [test/grass/persistence_test.clj](/Users/mike/projs/main/grass/test/grass/persistence_test.clj)：验证同一个 `workspace-dir` 上新建第二个 runtime 实例时，`preset`、notifications、outbox、最近 200 条 events、原有 `:runtime/id`、以及 `:created` / `:tested` / `:loaded` package 的 file index 与 loaded package registries 可以恢复。
- [test/grass/notification_test.clj](/Users/mike/projs/main/grass/test/grass/notification_test.clj)：验证 `notification-mark` tool 与 runtime helper 会改变 notification status，并让 unread notifications lens 在下一次 prompt 中消失或变化。
- [test/grass/scheduler_test.clj](/Users/mike/projs/main/grass/test/grass/scheduler_test.clj)：通过 fake `:run-turn` 和短 interval，验证同步 loop 的多轮 heartbeat、heartbeat metadata 更新、stop/start 语义，以及无重叠执行。

同时更新已有测试：

- [test/grass/runtime/core_test.clj](/Users/mike/projs/main/grass/test/grass/runtime/core_test.clj)：新增对 `notification-mark` export 的断言，并验证 notifications lens 渲染包含 notification id。
- [test/grass/control/heartbeat_test.clj](/Users/mike/projs/main/grass/test/grass/control/heartbeat_test.clj)：补充 heartbeat metadata、scheduler 交互、failure path 的断言。
- [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj)：新增 `runtime-inspect` / restore 路径对 persisted heartbeat state 的断言。

文档方面，按需更新 [doc/runtime/grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md) 与 [doc/intro.md](/Users/mike/projs/main/grass/doc/intro.md)，明确当前仓库已经具备 v2.1 的一部分，也就是 durable state、notification lifecycle 与最小 heartbeat loop。不要在这个里程碑里扩写 hook engine 或 policy system；文档更新只服务于本阶段已实现行为。

## Concrete Steps

以下命令都在 `/Users/mike/projs/main/grass` 目录执行。

1. 实现 Milestone 1 后，先在一个临时 workspace 中写入状态，再在第二个 JVM 进程中恢复它。

       tmpdir=$(mktemp -d)
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \"$tmpdir\"})] (rt/enqueue-notification! runtime {:content \"persist me\"}) (rt/switch-preset! runtime {:preset :planning}) (println (pr-str (select-keys (rt/runtime-snapshot runtime) [:preset :notifications :heartbeat]))))"
       clojure -M -e "(require '[grass.runtime :as rt]) (let [runtime (rt/create-runtime {:workspace-dir \"$tmpdir\"})] (println (pr-str (select-keys (rt/runtime-snapshot runtime) [:preset :notifications :heartbeat]))) (println (pr-str (keys (:packages (rt/runtime-snapshot runtime))))))"

   预期第二条命令里仍能看到 `:preset :planning`、一条 `persist me` notification、非空 `:heartbeat` metadata，以及 `"grass.core"` 出现在 `:packages` 中。

2. 实现 Milestone 2 后，验证 notification lifecycle 确实闭环。

       clojure -M:test
       clojure -M -e "(require '[grass.runtime :as rt] '[grass.perception.prompt :as prompt]) (let [runtime (rt/create-runtime) n (rt/enqueue-notification! runtime {:content \"handle me\"})] (println (pr-str (prompt/assemble-prompt-model runtime {:max-fragment-chars 4000}))) (rt/tool-call runtime {:tool-id \"grass.core/notification-mark\" :arguments {:notification (:notification/id n) :status \"handled\"}}) (println (pr-str (prompt/assemble-prompt-model runtime {:max-fragment-chars 4000}))))"

   预期第一份 prompt model 的 notifications fragment 包含该 notification id；第二份 prompt model 中，这条消息不再作为 unread notification 出现。

3. 实现 Milestone 3 后，先跑离线 loop 测试，再跑一次 CLI loop smoke。

       clojure -M:test
       clojure -M:demo --mode heartbeat-loop --preset coding --message "Inspect the runtime and decide the next action." --interval-ms 100 --iterations 2

   预期 CLI 至少打印两轮 heartbeat 的摘要，并在退出前打印 loop 已停止或完成 2 轮的信息。

4. 若环境里配置了真实 Codex 凭证，再额外验证“restart 后继续跑 loop”的 smoke。

       tmpdir=$(mktemp -d)
       clojure -M:demo --mode heartbeat-loop --workspace-dir "$tmpdir" --preset coding --message "Establish a concrete package target." --interval-ms 100 --iterations 1
       clojure -M:demo --mode heartbeat-loop --workspace-dir "$tmpdir" --preset coding --message "Continue from the restored runtime." --interval-ms 100 --iterations 1

   预期第二次运行看到的 runtime context 与第一次留下的 preset / notifications / recent events 兼容，而不是一个完全空白的 runtime。

## Validation and Acceptance

只有当下面这些行为都能被观察到时，`mvp-next-v2` 才算完成。

第一，runtime 创建与恢复必须连成闭环。用同一个 `workspace-dir` 创建新的 runtime 实例时，新的 snapshot 应恢复已保存的 `:runtime/id`、preset、notifications、outbox、最近 200 条 events 和 package metadata；对于所有已保存的 user package，新的 snapshot 都必须恢复可用的 file index，使 `package-read`、`package-test!`、`package-load!` 继续可用；对于上一次状态为 `:loaded` 的 user package，新的 snapshot 还应恢复其 registry 可见性，而不是只留下磁盘文件。

第二，notification lifecycle 必须可操作而不是只读。notifications lens 必须显示 Agent 可以操作的 notification id；调用 `grass.core/notification-mark` 或底层 `runtime/mark-notification!` 后，notification status 要变化，event log 要追加对应事件，下一次 heartbeat prompt 也要反映新的 unread/handled 状态。

第三，scheduler 必须是最小但真实存在的连续运行机制。启动 loop 后，runtime 要按固定间隔触发多轮 heartbeat；停止 loop 后，不再继续追加 heartbeat-start/finished 事件；同一个 runtime 内不允许出现重叠 heartbeat 执行。

第四，heartbeat metadata 必须成为 runtime state 的一部分，而不是只存在日志文字中。无论是成功路径还是失败路径，`last-started-at`、`last-finished-at`、`next-run-at`、`failure-count` 和 `last-error` 都要以结构化数据形式进入 snapshot，并在 restore 后可见。

第五，自动化验收的权威标准仍然是 `clojure -M:test` 零失败，并至少覆盖 persistence restore、notification lifecycle、scheduler loop、builtin `grass.core` 扩展和 heartbeat metadata 五类测试。真实 Codex smoke 是推荐项，不是唯一验收依据。

第六，本阶段的恢复边界必须清楚。JVM 重启后，runtime 要恢复的是“逻辑状态”和“已加载 package 的可调用能力”，不是旧进程的 thread、scheduler handle 或 Codex conversation thread。这些 live object 不应进入持久化文件，也不应成为验收前提。

## Idempotence and Recovery

这一阶段的大多数步骤都应该是幂等的。重复调用 `create-runtime` 对于一个已有 persisted files 的 workspace，应表现为“恢复相同状态”，而不是覆写掉旧文件；重复调用 `save-runtime!` 应只更新同一份 `.edn` 文件内容，而不是制造多份冲突副本；重复执行同一条离线 loop test 也不应依赖网络状态。

恢复路径必须能容忍中途失败。如果 `state.edn` 存在但某个 user package 的磁盘文件损坏，restore 不应悄悄忽略；它应抛出结构化异常并指出是哪个 package、哪个 version、缺了哪一个文件或 manifest 无法匹配。最安全的重试方式是修复或重新创建该 package 文件，再次 `create-runtime`。不要在 restore 过程中默默把 package 状态降级成 `:created`，否则状态丢失会变得不可见。

异步 scheduler 的重试和停止语义也必须清楚。如果 loop 因 heartbeat 异常而停止，必须在 runtime state 里留下 `:last-error` 与最后一轮事件；再次启动 loop 时，应复用同一个 runtime snapshot，而不是重新创建一个空 runtime。停止 loop 的实现必须幂等：重复调用 `stop-heartbeat-loop!` 不应抛错，也不应泄漏线程。

如果后续实现中发现 persistence contract 与 package store contract 冲突，优先保持 package store 作为 package source files 的真实磁盘来源，再调整 `state.edn` 里 package metadata 的形状；不要让同一份 package source 同时在 `state.edn` 和 `packages/` 里各自成为 source of truth。实现者允许在恢复时把磁盘文件重新读成内存里的 `{relative-path content}` map，或构造只在调用时按需读取文件内容的等价结构；但无论采用哪种方式，外部可观察合同必须一致：重启后 `package-read` 继续列出正确文件，`package-test!` 和 `package-load!` 继续从 package store 读到真实源码。

## Artifacts and Notes

本阶段结束后，一个恢复后的 runtime snapshot 片段应接近下面的结构：

    {:preset :planning
     :notifications
     [{:notification/id "n_123"
       :notification/type :human-message
       :notification/content "persist me"
       :notification/status :unread}]
     :heartbeat {:status :idle
                 :interval-ms 100
                 :last-started-at "..."
                 :last-finished-at "..."
                 :next-run-at "..."
                 :failure-count 0
                 :last-error nil}
     :packages {"grass.core" {...}
                "math.adder" {:package/status :loaded
                              :package/last-test {:passed true ...}}}}

一次成功的 notifications fragment 应接近下面的形状：

    [notifications]
    - n_123 unread human-message human: persist me
    - n_456 unread event runtime: package-test failed for math.adder

一次成功的 loop 返回值或 CLI 摘要应接近下面的形状：

    {:started true
     :interval-ms 100
     :iterations 2
     :results [{:preset :coding
                :final-response "..."}
               {:preset :coding
                :final-response "..."}]
     :heartbeat {:status :idle
                 :next-run-at nil
                 :failure-count 0}}

## Interfaces and Dependencies

本次实现不引入新的第三方依赖，继续使用 [deps.edn](/Users/mike/projs/main/grass/deps.edn) 中现有的 Clojure 与 codex-sdk 依赖即可。最关键的是把 v2 第二阶段的内部接口稳定下来。

在 [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj) 中定义至少等价于下面行为的 helper：

    (state-file workspace-dir) => java.io.File
    (notifications-file workspace-dir) => java.io.File
    (events-file workspace-dir) => java.io.File
    (load-runtime-data workspace-dir) => {:state ... :notifications ... :events ...} or nil
    (save-runtime! runtime) => {:saved true ...}
    (restore-runtime-state runtime blank-state persisted-data) => restored-state

`restore-runtime-state` 必须保证 builtin `grass.core` 始终存在，保留 persisted `:runtime/id`，固定只恢复最近 200 条 events，并且按如下顺序恢复 user package：先用 package metadata 找到 `packages/<name>/<version>/` 目录，重建 file index，再对 persisted `:loaded` user package 重新加载 entry files 和 exports。若 file index 无法重建或 manifest/version 不匹配，必须抛出结构化异常。

在 [src/grass/runtime/state.clj](/Users/mike/projs/main/grass/src/grass/runtime/state.clj) 中定义或更新至少等价于下面行为的 state contract：

    :heartbeat {:status :idle|:running|:stopped
                :interval-ms integer-or-nil
                :last-started-at string-or-nil
                :last-finished-at string-or-nil
                :next-run-at string-or-nil
                :failure-count integer
                :last-error string-or-nil}

在 [src/grass/control/notification.clj](/Users/mike/projs/main/grass/src/grass/control/notification.clj) 中定义至少等价于下面行为的 helper：

    (active-notifications snapshot) => non-terminal notifications
    (mark-notification! runtime notification-id :handled) => updated-notification
    (notification-status-terminal? status) => boolean

在 [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj) 中新增至少等价于下面行为的 wrapper：

    (notification-mark-tool ctx {:keys [notification status]})
    => delegates to grass.runtime/mark-notification!

对应的 tool identity 必须使用：

    "grass.core/notification-mark"

在 [src/grass/control/scheduler.clj](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj) 中定义至少等价于下面行为的接口：

    (run-heartbeat-loop! runtime {:interval-ms 50 :max-iterations 2 :run-turn fake}) => {:iterations 2 ...}
    (start-heartbeat-loop! runtime {:interval-ms 30000 ...}) => {:started true ...}
    (stop-heartbeat-loop! runtime) => {:stopped true ...}
    (heartbeat-loop-running? runtime) => boolean

`run-heartbeat-loop!` 必须复用 [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj) 的 `run-heartbeat!`，而不是复制一份第二套 heartbeat orchestration。

在 [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) 中，CLI 至少需要支持：

    clojure -M:demo --mode heartbeat-loop --workspace-dir <path> --preset coding --interval-ms 100 --iterations 2 --message "..."

其中 `--iterations` 可以只在 loop mode 下生效；若未提供，可默认一直运行直到显式停止，但测试和 smoke 场景必须能够通过固定迭代次数自动退出。

Revision note: 2026-03-29 / Codex. 初始创建 `mvp-next-v2` ExecPlan，基于 `mvp-next-v1` 已完成的手动 heartbeat 阶段，收敛出下一步的三个核心目标：durable state、notification lifecycle 和最小 scheduler。计划中显式写清了 restore 语义、scheduler 边界与 notification closure 的工具合同，以避免后续实现时在“持久化什么”和“loop 到底由谁控制”上再次发散。

Revision note: 2026-03-29 / Codex. 根据计划评审补充恢复边界和加载机制：明确 package source files 只以 `packages/` 目录为准，restore 时必须重建 file index；明确同一 `workspace-dir` restore 保留 `:runtime/id`；明确 events retention 固定为最近 200 条；明确 heartbeat metadata 的每次结构化变化都必须立即写盘。这样后续实现与验收不会再在 package restore、runtime identity 和 scheduler durability 上出现歧义。

Revision note: 2026-03-29 / Codex. 完成 `mvp-next-v2` 第一轮实现：新增 persistence 与 scheduler namespace，扩展 `grass.core` notification lifecycle surface，补齐 restore / notification / scheduler / heartbeat metadata 测试，并记录 builtin package reload 与 symbol resolution 的实现决策。这样后续贡献者可以直接从本计划和当前工作树继续推进，而不必重新推断 v2 的 durability 与 loop contract。
