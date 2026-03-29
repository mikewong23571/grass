# Grass Runtime v2 Proposed Architecture

这是一份并行架构稿，不替代 [grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md)；目标是把概念收敛成清晰分层，便于后续继续讨论实现。

它描述的是我建议的 `完整分层架构`，不是当前 `MVP` 的任务边界。当前 MVP 以 package lifecycle 自生长闭环为主，见 [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md)。

## 核心判断

- `Package` 只负责提供可执行扩展能力：`tool / lens / hook-handler`
- `Preset` 和 `Policy` 不属于 package，它们属于 runtime 的控制资源
- `Runtime Kernel` 不负责调度和 prompt 组装，只负责状态和注册表
- `Heartbeat / Notification / Preset / Policy` 归到 `Control Plane`
- `Lens / Prompt Assembly` 归到 `Perception Plane`
- `Tool Dispatch / Stateful Tool Runtime` 归到 `Execution Plane`
- `Hook Point` 属于 runtime，`Hook Handler` 属于 package；二者共同构成 `Extension Plane`

---

## 分层架构

```mermaid
flowchart TB
    Human["Human"]
    Timer["Timer"]
    Event["System Event"]

    subgraph Control["Control Plane"]
        NotificationCenter["Notification Center"]
        HeartbeatScheduler["Heartbeat Scheduler"]
        PresetRegistry["Preset Registry"]
        PolicyStore["Policy Store"]
    end

    subgraph Perception["Perception Plane"]
        LensResolver["Lens Resolver"]
        ContextBudgeter["Context Budgeter"]
        PromptAssembler["Prompt Assembler"]
    end

    subgraph Execution["Execution Plane"]
        ToolDispatcher["Tool Dispatcher"]
        ToolRuntime["Tool Runtime"]
        ToolStateStore["Tool State Adapter"]
        ResultNormalizer["Result Normalizer"]
    end

    subgraph Extension["Extension Plane"]
        HookEngine["Hook Engine"]
    end

    subgraph Kernel["Runtime Kernel"]
        RuntimeState[("Runtime State")]
        PackageStore[("Package Store")]
        CapabilityRegistry[("Capability Registries")]
        HookPointRegistry[("Hook Point Registry")]
        EventLog[("Event Log")]
    end

    subgraph Codex["Codex Substrate"]
        LLM["LLM"]
        NativeTools["Native Tools"]
    end

    Human --> NotificationCenter
    Timer --> NotificationCenter
    Event --> NotificationCenter

    NotificationCenter --> RuntimeState
    HeartbeatScheduler --> RuntimeState
    PresetRegistry --> RuntimeState
    PolicyStore --> RuntimeState

    RuntimeState --> LensResolver
    CapabilityRegistry --> LensResolver
    PresetRegistry --> LensResolver
    PolicyStore --> PromptAssembler
    LensResolver --> ContextBudgeter --> PromptAssembler --> LLM

    LLM --> ToolDispatcher
    ToolDispatcher --> ToolRuntime
    ToolRuntime --> ToolStateStore
    ToolRuntime --> RuntimeState
    ToolRuntime --> NativeTools
    ToolRuntime --> ResultNormalizer --> LLM
    ToolRuntime --> EventLog

    PackageStore --> CapabilityRegistry
    HookPointRegistry --> HookEngine
    CapabilityRegistry --> ToolDispatcher

    HookEngine -. intercepts .-> NotificationCenter
    HookEngine -. intercepts .-> PromptAssembler
    HookEngine -. intercepts .-> ToolDispatcher
    HookEngine -. intercepts .-> ToolRuntime

    style Control fill:#e8f0fe,stroke:#1a73e8
    style Perception fill:#fce8e6,stroke:#d93025
    style Execution fill:#e6f4ea,stroke:#188038
    style Extension fill:#f3e8fd,stroke:#9334e6
    style Kernel fill:#fff8e1,stroke:#f9ab00
    style Codex fill:#e0f7fa,stroke:#00838f
```

---

## 资源模型

```mermaid
flowchart LR
    Package["Package"]
    Tool["Tool Export"]
    Lens["Lens Export"]
    HookHandler["Hook Handler Export"]

    Preset["Preset"]
    Policy["Policy"]
    Notification["Notification"]

    ToolRegistry[("Tool Registry")]
    LensRegistry[("Lens Registry")]
    HookHandlerRegistry[("Hook Handler Registry")]
    HookPointRegistry[("Hook Point Registry")]
    RuntimeState[("Runtime State")]

    Prompt["Prompt"]
    Agent["Agent"]

    Package --> Tool --> ToolRegistry
    Package --> Lens --> LensRegistry
    Package --> HookHandler --> HookHandlerRegistry

    Preset --> ToolRegistry
    Preset --> LensRegistry

    Policy --> Prompt
    Notification --> RuntimeState
    RuntimeState --> Prompt
    LensRegistry --> Prompt
    HookPointRegistry --> HookHandlerRegistry

    Prompt --> Agent
    Agent --> ToolRegistry
```

这个模型里有两类资源：

- `Capability Resources`：`Package -> tool/lens/hook-handler`
- `Control Resources`：`Preset / Policy / Notification`
- `Extension Resources`：`Runtime -> hook-point` 与 `Package -> hook-handler`

也就是说，package 不再被定义成“所有概念的唯一来源”，而是“所有可执行扩展能力与扩展处理器的唯一来源”；生命周期扩展点本身仍由 runtime 定义。

---

## Heartbeat 主循环

```mermaid
sequenceDiagram
    participant S as Signal Sources
    participant C as Control Plane
    participant K as Runtime Kernel
    participant P as Perception Plane
    participant X as Extension Plane
    participant L as LLM
    participant E as Execution Plane

    S->>C: human message / timer / system event
    C->>K: append notification

    C->>K: read runtime snapshot
    C->>P: start heartbeat with preset + policy
    P->>K: resolve runtime state + registries
    X-->>P: before/around prompt hooks
    P->>L: assembled prompt

    loop tool-call loop
        L->>E: tool call
        X-->>E: before/around execution hooks
        E->>K: read/write runtime state
        E->>L: normalized result
        X-->>E: after execution hooks
    end

    L-->>C: heartbeat complete
    C->>K: record events and scheduling decision
```

---

## 设计要点

### 1. Runtime Kernel 只做宿主，不做上层编排

Kernel 只保留四类职责：

- 状态持有
- package 存储
- capability registry
- event log

这样 `Runtime` 这个词不会同时指代内核、调度器、prompt builder 和执行器。

### 2. Control Plane 是 Agent 行为的治理层

Control Plane 统一承载：

- notification ingestion
- heartbeat scheduling
- preset selection
- policy application

它负责决定“什么时候进入一次呼吸，以及这次呼吸在什么治理上下文里发生”。

### 3. Perception Plane 专门解决“看到什么”

Perception Plane 只做三件事：

- 根据 preset 解析 lens
- 从 runtime snapshot 中提取信息
- 在 context budget 内组装 prompt

这样 lens 不直接等于 prompt，二者之间还有一个明确的 budget/control 层。

### 4. Execution Plane 专门解决“做什么”

Execution Plane 统一承载：

- tool dispatch
- tool execution
- stateful tool state adapter
- result normalization

这里才是 action surface，不和 runtime state 宿主混在一起。

### 5. Hook 是横切扩展层，不是默认主结构

Hook 在这里拆成两部分：

- `Hook Point`：由 runtime 定义的生命周期扩展点
- `Hook Handler`：由 package 导出的处理器，声明订阅哪个 hook point

整体仍然允许横切：

- notification ingress
- prompt assembly
- tool dispatch
- tool execution

但控制权在 runtime，不在 package。文档上将其明确为 `Extension Plane`，避免它在概念上吞并其他层。

---

## 建议的模块边界

```mermaid
flowchart LR
    subgraph KernelModule["grass.kernel"]
        K0["kernel api"]
        K1["state"]
        K2["package-store"]
        K3["registries"]
        K4["event-log"]
    end

    subgraph ControlModule["grass.control"]
        C0["control api"]
        C1["notification"]
        C2["heartbeat"]
        C3["preset"]
        C4["policy"]
    end

    subgraph PerceptionModule["grass.perception"]
        P0["perception api"]
        P1["lens"]
        P2["context-budget"]
        P3["prompt"]
    end

    subgraph ExecutionModule["grass.execution"]
        E0["execution api"]
        E1["dispatch"]
        E2["tool-runtime"]
        E3["tool-state"]
        E4["result"]
    end

    subgraph ExtensionModule["grass.extension"]
        X0["extension api"]
        X1["hooks"]
    end

    C0 --> K0
    P0 --> K0
    E0 --> K0
    P0 --> C0
    E0 --> C0
    X0 -.-> C0
    X0 -.-> P0
    X0 -.-> E0
```

---

## 一句话总结

Grass 更适合被定义为：

> 一个构建在 Codex 之上的 Agent Runtime，内部由 `Kernel + Control + Perception + Execution + Extension` 五层组成；`Package` 提供可执行能力，`Preset/Policy` 提供治理上下文。
