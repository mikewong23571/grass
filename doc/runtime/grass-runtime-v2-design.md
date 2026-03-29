# Grass Runtime v2 Design

> Runtime 是唯一的真实，Prompt 是它的投影，Session 是它的心跳，LLM 是它的意识。

## 定位

Grass 是 Agent 层的操作系统，栖居于 JVM 和 OS 之上，不替代它们，而是在 Agent 的抽象层次上提供感知、能力和演化的管理。

```
Hardware     →  管理电子信号
OS           →  管理进程、内存、文件
JVM          →  管理字节码、GC、类加载
Grass        →  管理 Agent 的感知、能力、演化
```

## 设计哲学

Emacs 的核心等式：**Human + Lisp = 可编程环境**

Grass 的等式：**Human + LLM + Lisp = 共栖运行时（Symbiotic Runtime）**

- **Human** 提供意图和判断（policy、steer、approve）
- **LLM** 提供实现和演化（create、test、load、compose）
- **Runtime** 是双方共享的、透明的、持续生长的活系统

系统不是被设计出来的，是被培育出来的。Human 提供选择压力，LLM 提供变异能力，Runtime 是积累适应性的基因组。

### Simple Made Easy

遵循 Clojure 的设计哲学：先做到 simple（概念不纠缠），然后在 simple 之上做 easy（提供便捷的组合方式）。

**Simple 层**：四个正交概念，各自独立，可以独立变化：
- **Package** — 可执行扩展能力的唯一来源（提供 lens / tool / hook-handler）
- **Runtime** — 能力的注册表（所有 package 注册进来的东西）
- **Preset** — 能力的选择器（当前激活哪些 lens / tool）
- **Policy** — 行为的约束（runtime 级别，跨 preset 生效）

**Easy 层**：预定义 preset 让日常使用不繁琐，一键切换整个感知和行动上下文。

### 当前实现状态

当前仓库已经完成了三层能力，顺序如下：

```text
package-search / package-read
-> package-create
-> package-test
-> package-load
-> tool-call
-> observe result
-> package-create again

package lifecycle
-> builtin grass.core
-> preset / lens / prompt assembly
-> single manual heartbeat

durable state
-> notification lifecycle
-> minimal heartbeat loop
```

也就是说，`preset / heartbeat / notification / durable state` 这几条原本属于完整 v2 的能力，现在已经有了一个最小可运行版本；仍未实现的是 policy enforcement、stateful tool runtime、完整 hook engine 和更丰富的 scheduler / governance 机制。package-first MVP 仍然是基础，详见 [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md)；落地顺序详见 [mvp-next-v1.md](/Users/mike/projs/main/grass/doc/runtime/mvp-next-v1.md) 和 [mvp-next-v2.md](/Users/mike/projs/main/grass/doc/runtime/mvp-next-v2.md)。

---

## 术语表

### Agent

唯一的主体。一个持续运行的 LLM 实体，通过 heartbeat 保持活跃。

Agent 不是被动等待指令的工具，而是一个有自主性的实体。它自己决定当前使用哪个 preset、何时切换、是否响应 notification、下一步做什么。

Agent 的"记忆"不在 LLM 内部（LLM 是无状态的），而在 Runtime 中。每次 heartbeat，Agent 通过 lens 感知 runtime 状态，做出决策，改变 runtime，然后断开。下一次 heartbeat 再次接入，看到变化后的 runtime，继续。

**类比**：栖居在操作系统中的用户。

### Runtime

持续存在的有状态系统。Agent 的外化记忆，所有其他概念的容器。

Runtime 跨 session 存活。它维护着所有已注册的能力（lens、tool、hook-handler，全部来自 package），以及 runtime 自己定义的 hook points 和运行时状态（events、notifications、tool-state、policies）。

Runtime 的状态就是 Agent 的记忆。不需要额外的 goal 系统或 memory 工具——runtime 状态流入 lens，lens 流入 prompt，Agent 从中感知一切。

**类比**：操作系统的内核 + 文件系统。

```clojure
{:runtime/id "rt_..."
 :runtime/workspace-dir ".grass-runtime"

 ;; 能力注册表（全部来自 package）
 :packages {}            ;; package store
 :lens-registry {}       ;; name → lens fn（来自 package exports）
 :tool-registry {}       ;; tool-id → tool fn（来自 package exports）
 :hook-point-registry {} ;; runtime-defined hook points
 :hook-handler-registry {} ;; hook-point → [handlers]（来自 package exports）

 ;; 运行时状态
 :tool-state {}          ;; per-tool persistent state
 :events []              ;; append-only event log
 :notifications []       ;; pending notifications
 :preset :home           ;; current active preset
 :policies []
 :outbox []
 :heartbeat {:status :idle
             :interval-ms nil
             :last-started-at nil
             :last-finished-at nil
             :next-run-at nil
             :failure-count 0
             :last-error nil}} ;; human-set constraints + loop metadata
```

### Package

可执行扩展能力的唯一来源。所有 lens、tool、hook-handler 都从 package 中来。

一个 package 包含 manifest、source、test、exports。Exports 声明这个 package 向 runtime 提供什么——可以是 tool、lens、hook-handler，或它们的任意组合。

Hook point 本身不由 package 定义，而由 runtime 定义；package 只能导出 hook-handler 并声明自己订阅哪个 hook point。

内建能力也是 package（如 `grass.core`），和 Agent 创建的 package 没有特权区分——就像 Emacs 的 `simple.el` 和用户安装的 package 用的是同一套机制。

Package 继承 v1 设计，详见 [llm-tool-runtime-architecture.md](llm-tool-runtime-architecture.md)。

**类比**：操作系统中的应用程序 / Emacs 的 package。

```clojure
;; package manifest: 声明自己提供什么
{:name "csv-tools"
 :version "0.1.0"
 :description "CSV 文件处理工具集"
 :entry {:ns csv-tools
         :files ["src/csv_tools.clj"]}
 :tests {:namespaces [csv-tools-test]
         :files ["test/csv_tools_test.clj"]}
 :exports
 [{:type :tool
   :name "csv-parse"
   :var csv-tools/parse
   :description "解析 CSV 文件"
   :input-schema {:type "object"
                  :properties {:file {:type "string"}}
                  :required ["file"]}}
  {:type :lens
   :name "csv-preview"
   :var csv-tools/preview-lens
   :description "展示最近处理的 CSV 数据概览"}
  {:type :hook-handler
   :hook-point :after-tool-execute
   :var csv-tools/log-csv-ops
   :description "记录 CSV 工具调用"}]}

;; 内建 package: 和用户 package 没有区别
{:name "grass.core"
 :version "0.1.0"
 :description "Grass 核心能力"
 :exports
 [{:type :lens  :name "notifications"    :var grass.core/notifications-lens}
  {:type :lens  :name "runtime-health"   :var grass.core/runtime-health-lens}
  {:type :lens  :name "recent-activity"  :var grass.core/recent-activity-lens}
  {:type :lens  :name "package-index"    :var grass.core/package-index-lens}
  {:type :lens  :name "focus-package"    :var grass.core/focus-package-lens}
  {:type :lens  :name "test-results"     :var grass.core/test-results-lens}
  {:type :lens  :name "runtime-overview" :var grass.core/runtime-overview-lens}
  {:type :lens  :name "pending-tasks"    :var grass.core/pending-tasks-lens}
  {:type :lens  :name "task-context"     :var grass.core/task-context-lens}
  {:type :lens  :name "findings"         :var grass.core/findings-lens}
  {:type :tool  :name "switch-preset"    :var grass.core/switch-preset}
  {:type :tool  :name "runtime-inspect"  :var grass.core/runtime-inspect}
  {:type :tool  :name "notify"           :var grass.core/notify-human}
  {:type :tool  :name "package-create"   :var grass.core/package-create}
  {:type :tool  :name "package-test"     :var grass.core/package-test}
  {:type :tool  :name "package-load"     :var grass.core/package-load}
  {:type :tool  :name "package-search"   :var grass.core/package-search}
  {:type :tool  :name "package-read"     :var grass.core/package-read}
  {:type :tool  :name "tool-call"        :var grass.core/tool-call}
  {:type :tool  :name "hook-add"         :var grass.core/hook-add}]}
```

Package 的创建方式是：Agent 或 Human 生成一个完整 package spec，调用 `package-create`，由 runtime 负责校验、落盘并登记为 `:created`；后续再通过 `package-test` 和 `package-load` 推进生命周期。当前 MVP 中，真正的自生长闭环依赖的正是 `package-create / package-test / package-load / tool-call`。

其中 `tool-call` 的主接口建议使用 fully-qualified `tool-id`，格式为 `"<package>/<tool>"`；裸 `tool-name` 只作为兼容语法保留，并且仅在唯一匹配时允许。

### Lens

Runtime 状态到 prompt 片段的投影函数。Agent 的感官。

Runtime 是高维的（packages、events、notifications、tool-state...），prompt 是低维的（有限的 context window）。Lens 负责从高维状态中提取 Agent 当前需要的信息，压缩成 prompt 中的一段文本。

不同的 lens 让 Agent 从不同角度感知同一个 runtime。当前 preset 决定激活哪些 lens。

Lens 从 package 中来。内建 lens 来自 `grass.core` package，Agent 也可以通过创建 package 来提供新的 lens。

Lens 的暴露路径是：`package-load -> lens-registry -> preset -> prompt assembly`。Lens 不作为顶层可调用工具暴露，而是作为 prompt 的感知片段进入 Agent 上下文。

**类比**：操作系统的显示系统——把内存中的数据投影到屏幕上。

```clojure
;; lens 签名：runtime state → prompt fragment
(fn [runtime] -> string)

;; 例：notifications lens
(defn notifications-lens [runtime]
  (let [unread (filter #(= :unread (:notification/status %))
                       (:notifications runtime))]
    (if (empty? unread)
      "[notifications] 无新消息"
      (str "[notifications]\n"
           (str/join "\n" (map format-notification unread))))))
```

### Preset

能力的选择器。从 runtime 已注册的 lens 和 tool 中选择一个子集，构成当前的感知和行动上下文。

Preset 不提供任何能力——它只是引用。Preset 做的事是：**在当前时刻，Agent 应该看到哪些 lens、使用哪些 tool。**

切换 preset = 切换一组 lens + 切换一组 tool。两个独立的选择，打包成一个便捷操作。

**类比**：操作系统的虚拟桌面 / IDE 的 perspective。

```clojure
;; preset 只包含引用，不包含定义
{:name        :coding
 :description "构建和维护 package"
 :lenses      [:notifications :package-index :focus-package :test-results]
 :tools       [:package-create :package-test :package-load
               :tool-call :runtime-inspect :switch-preset]}
```

如果需要更细粒度的控制，四个旋钮可以独立操作：

```clojure
;; 只换 lens，不换 tool
(switch-lenses [:notifications :package-index :csv-preview])

;; 只换 tool，不换 lens
(switch-tools [:tool-call :csv-tools/csv-parse :runtime-inspect])

;; 用 preset 一键切换（日常使用的 easy 层）
(switch-preset :coding)
```

### Notification

所有外部输入的统一抽象。

人类消息、定时器触发、测试失败、系统事件——对 Agent 来说都是 notification。没有"人类指令"和"系统事件"的区分，只有 notification 的优先级和类型不同。

Agent 自己决定如何处理每条 notification：立即处理、延后处理、或忽略。人类消息不会强制中断 Agent——Agent 像一个真正的同事，看到消息，自己判断优先级。

**类比**：操作系统的中断 / IPC 信号。

```clojure
{:notification/id "n_..."
 :notification/type :human-message  ;; | :timer | :test-failure | :event
 :notification/source "human"       ;; | "runtime" | "package:csv-parser"
 :notification/content "帮我查一下明天的天气"
 :notification/ts "2025-01-15T14:01:00Z"
 :notification/status :unread}      ;; | :read | :dismissed | :handled

当前实现里，`grass.core/notification-mark` 已经提供显式状态变更入口；`notifications` lens 也会直接展示 notification id 与 status，方便 Agent 在 heartbeat 中关闭消息循环。
```

### Heartbeat

Agent 的生命节律。Runtime 定期触发 heartbeat，唤醒 Agent。

每次 heartbeat，Agent 接入 runtime → 通过 lens 感知状态 → 做出决策 → 通过 tools 改变状态 → 断开。这是 Agent 的"一次呼吸"。

Heartbeat 的间隔可以动态调整——有事时密集，无事时稀疏。

**类比**：操作系统的调度器（scheduler）。

当前实现里已经有最小 heartbeat loop：runtime 可以按固定 `interval-ms` 重复调用一次 `run-heartbeat!`，并把每轮的 `last-started-at / last-finished-at / next-run-at / failure-count / last-error` 写入 durable state。JVM 重启后不会自动恢复后台线程，但会恢复这些结构化 metadata，并在同一个 `workspace-dir` 上继续运行。

### Hook

生命周期中每个 seam 的可编程扩展点。

当前已经落地的 Hook MVP 只提供 runtime-defined hook points 和 package hook-handler 的实际执行语义。它允许 package 在 notification 到达、preset 切换、heartbeat 开始/结束/失败，以及 tool 执行前后这些节点观察 runtime，并通过受限 hook context 做 side effect。当前阶段还不支持 around、short-circuit、参数改写或结果改写。

Hook 在架构上拆成两部分：

- `Hook Point`：由 runtime 定义的生命周期扩展点
- `Hook Handler`：由 package 导出的处理器，声明自己挂载到哪个 hook point

加载 package 时，runtime 会校验 hook point 是否属于 runtime contract；未知 point 直接失败。合法 handler 会注册到对应 `hook-point` 下，并在该 point 发生时按确定性顺序运行。handler failure 会被记成 `:hook-failed` event，但不会阻断主 tool、notification 或 heartbeat 流程。

**类比**：操作系统的系统调用 / Emacs 的 hook + advice。

Hook 点：
```
heartbeat-start → prompt-assemble → llm-request → llm-response
→ tool-dispatch → tool-execute → tool-result → heartbeat-end
```

额外结构性 hook：
- **preset-switch** — preset 切换时触发
- **notification-arrive** — 新 notification 到达时触发

### Meta-Tool

Grass 暴露给 Agent 的工具。Agent 通过 meta-tools 操作 runtime。

Meta-tools 和 package 导出的 tool 没有本质区别——它们都来自 package（meta-tools 来自 `grass.core` package）。区别仅在于：meta-tools 操作 runtime 本身，而 package tool 操作具体的领域能力。

对于 package tool，runtime 内部应以 `tool-id = "<package>/<tool>"` 作为稳定标识注册到 `tool-registry`；`tool-call` 优先接受 `tool-id`，而不是裸 `tool-name`。

对当前 MVP 而言，最关键的 meta-tools 是：

- `package-create`
- `package-test`
- `package-load`
- `tool-call`
- `package-read`
- `package-search`

这是 Agent 自生长闭环的最小操作面。

与 Codex 原生工具（bash / fs / network）互补：Codex 工具让 Agent 能操作外部世界，Grass tools 让 Agent 能操作自己的运行时。

| Tool | 作用 | 来源 |
|------|------|------|
| package-create | 创建/覆盖 package | grass.core |
| package-test | 运行 package 测试 | grass.core |
| package-load | 加载 package 到 runtime | grass.core |
| tool-call | 调用已加载的 tool | grass.core |
| package-search | 搜索 package | grass.core |
| package-read | 读取 package 详情 | grass.core |
| switch-preset | 切换 preset | grass.core |
| runtime-inspect | 查看 runtime 完整状态 | grass.core |
| hook-add | 注册 hook | grass.core |
| notify | 向人类发送消息 | grass.core |

### Stateful Tool

携带持久状态的工具。在调用间积累经验。

普通 tool 是纯函数：输入 → 输出。Stateful tool 带有状态，每次调用可以读取和更新状态。状态由 runtime 在调用间保持，持久化到 `.grass-runtime/tool-state/`。

**类比**：有配置文件和缓存的应用程序（vs 无状态的命令行工具）。

```clojure
;; stateful tool 签名
(fn [ctx state args] -> [result new-state])
```

Package manifest 声明状态需求：

```clojure
{:name "csv-parser"
 :state {:type :persistent
         :schema {:known-files {}
                  :inferred-options {}}}}
```

### Policy

人类设定的约束。持久化在 runtime 中，通过 prompt 流入 Agent 的感知。

Policy 是 runtime 级别的，跨 preset 生效。无论 Agent 在哪个 preset 下工作，policy 始终可见。

Policy 是人类行使判断权的方式——不是每次都盯着 Agent，而是提前设定规则。Agent 在每次 heartbeat 中通过 prompt 感知到 policy，自觉遵守。

**类比**：操作系统的权限和安全策略。

---

## 概念关系总览

```
Human
  │
  ├── chat / 指令 ──→ Notification ──→ notifications lens
  ├── policy ──────→ Runtime.policies ──→ prompt（跨 preset 生效）
  └── approve / reject（未来）

Package（可执行扩展能力的唯一来源）
  │
  ├── exports :tool ──→ Runtime.tool-registry
  ├── exports :lens ──→ Runtime.lens-registry
  └── exports :hook-handler ──→ Runtime.hook-handler-registry

Runtime（定义 hook point）
  │
  └── hook-point definitions ──→ Runtime.hook-point-registry

Preset（能力的选择器，只包含引用）
  │
  ├── :lenses → 从 lens-registry 中选择子集 → prompt fragments
  └── :tools  → 从 tool-registry 中选择子集 → available tools

Agent（唯一主体，通过 heartbeat 持续运行）
  │
  ├── 感知 ← 当前 preset 的 lenses（runtime state → prompt）
  ├── 行动 → 当前 preset 的 tools（操作 runtime）
  ├── 行动 → Codex native tools（操作外部世界，始终可用）
  └── 积累 → Package（能力沉淀在 runtime 中）

Runtime（持续存在，Agent 的外化记忆）
  ├── lens-registry（所有已注册 lens）
  ├── tool-registry（所有已注册 tool）
  ├── hook-point-registry（runtime 定义的 hook points）
  ├── hook-handler-registry（所有已注册 hook handlers）
  ├── tool-state（工具的经验）
  ├── events（历史）
  ├── notifications（待处理输入）
  ├── preset（当前选择器）
  └── policies（人类约束）
```

---

## 预定义 Preset

Phase 1 提供四个预定义 preset，防止 Agent 初始阶段过于发散。

每个 preset 都包含 `:notifications` lens（Agent 始终能看到外部消息）和 `:switch-preset` tool（Agent 始终能切换环境）。

```clojure
(defpreset :home
  {:description "默认 preset，日常待命"
   :lenses     [:notifications
                :runtime-health
                :recent-activity]
   :tools      [:tool-call :package-search :runtime-inspect :switch-preset]})

(defpreset :coding
  {:description "构建和维护 package"
   :lenses     [:notifications
                :package-index
                :focus-package
                :test-results]
   :tools      [:package-create :package-test :package-load
                :tool-call :runtime-inspect :switch-preset]})

(defpreset :research
  {:description "调研、分析、整理信息"
   :lenses     [:notifications
                :task-context
                :findings]
   :tools      [:tool-call :runtime-inspect :switch-preset]})

(defpreset :planning
  {:description "规划、拆解、排期"
   :lenses     [:notifications
                :runtime-overview
                :pending-tasks]
   :tools      [:tool-call :runtime-inspect :switch-preset]})
```

Agent 后续可通过 package 系统创建新的 preset。

---

## Prompt 组装

Prompt 不是固定模板，是 runtime 对自身的一次快照。

```clojure
(defn assemble-prompt [runtime]
  (let [preset   (current-preset runtime)
        lenses   (resolve-lenses runtime (:lenses preset))
        tools    (resolve-tools runtime (:tools preset))
        policies (:policies runtime)]
    {:system   (str/join "\n\n"
                 [(apply-lenses runtime lenses)
                  (format-available-tools tools)
                  (format-policies policies)])
     :tools    (tool-schemas tools)
     :messages [{:role "user"
                 :content (agent-directive runtime)}]}))

(defn resolve-lenses [runtime lens-names]
  (map #(get (:lens-registry runtime) %) lens-names))

(defn resolve-tools [runtime tool-names]
  (map #(get (:tool-registry runtime) %) tool-names))

(defn agent-directive [runtime]
  (str "你当前在 " (name (:preset runtime)) " preset。\n"
       "请根据你看到的信息决定下一步行动。"))
```

注意：policy 在 prompt 组装时始终被包含，不受 preset 影响。

---

## 核心循环

```
1. Heartbeat 触发
   │
2. 读取 runtime 状态，确定当前 preset
   │
3. 组装 prompt
   │  ├── resolve preset lenses → 从 lens-registry 取出 lens fns
   │  ├── apply lenses（runtime state → prompt fragments）
   │  ├── resolve preset tools → 从 tool-registry 取出 tool schemas
   │  ├── format policies（runtime 级别，始终包含）
   │  └── generate agent directive
   │
4. 调用 LLM
   │
5. LLM 返回 tool calls（或纯文本响应）
   │
6. 对每个 tool call:
   │  ├── run before-hooks（从 hook-registry）
   │  ├── dispatch to handler
   │  ├── execute（可能改变 runtime state）
   │  ├── run after-hooks（从 hook-registry）
   │  └── 记录 event
   │
7. 结果送回 LLM（loop to 5，或结束）
   │
8. Heartbeat 结束
   │  ├── 持久化 runtime state
   │  ├── run heartbeat-end hooks
   │  └── 决定下一次 heartbeat 时间
```

Human 消息在任意时刻到达，写入 notifications，在下一次 heartbeat 时通过 notifications lens 被 Agent 感知。

---

## 持久化边界

| 数据 | 持久化 | 存储位置 |
|------|--------|---------|
| packages (files) | 持久 | `.grass-runtime/packages/` |
| package state | 持久 | `.grass-runtime/state.edn` |
| tool-state | 持久 | `.grass-runtime/tool-state/` |
| events | 持久，可截断 | `.grass-runtime/events.edn` |
| notifications | 持久（未处理的） | `.grass-runtime/notifications.edn` |
| policies | 持久 | `.grass-runtime/policies.edn` |
| registries (lens/tool/hook-handler) | 从 package 重建 | 内存，启动时加载 |
| hook-point definitions | runtime 内建 | 内存，启动时加载 |
| current preset | 持久 | `.grass-runtime/state.edn` |

原则：**能从 package 重建的不单独存；不能重建的必须存。**

---

## Codex 集成边界

Grass 运行在 Codex 之上，不替代 Codex。

- **Codex 提供**：LLM + 原生工具（bash / fs / exec / network）
- **Grass 提供**：结构化运行时层（package / preset / lens / hook-point / hook-handler）

Grass 通过 Codex 的 tool 协议暴露 tools，通过控制 prompt 组装实现 preset / lens 机制。

Codex 原生工具始终可用，不受 preset 限制——它们是 Agent 操作外部世界的基础能力。Preset 只管理 Grass 层面的 tools。

---

## 演化路径

| 阶段 | 目标 | 交付物 |
|------|------|--------|
| **MVP**（当前目标） | 打通自生长闭环 | package-create/test/load/call + package-read/search |
| **v2.0** | Preset + Lens | 4 个预定义 preset，prompt 动态组装，lens/tool registry |
| **v2.1** | Agent Heartbeat | heartbeat 循环，notification 机制 |
| **v2.2** | Hook 系统 | runtime-defined hook points + package hook-handlers，已具备最小执行语义 |
| **v2.3** | Stateful Tools | tool state 持久化 |
| **v3** | Human 治理层 | policy 系统，approval gate |
| **v4** | 隔离与安全 | 沙箱执行，权限模型 |
