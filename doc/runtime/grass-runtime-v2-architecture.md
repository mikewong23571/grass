# Grass Runtime v2 Architecture Diagram

这份图稿描述的是 `完整 v2 目标架构`，不是当前 `MVP` 范围。当前 MVP 以 package lifecycle 自生长闭环为主，见 [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md)。

## 系统全景

```mermaid
graph TB
    subgraph External["External Input"]
        Human["Human Chat"]
        Timer["Timer"]
        SysEvent["System Event"]
    end

    subgraph NotificationLayer["Notification Layer"]
        NQ["Notification Queue"]
    end

    subgraph AgentLoop["Agent (Heartbeat Loop)"]
        HB["Heartbeat Trigger"]
        PA["Prompt Assembly"]
        LLM["LLM Call"]
        TD["Tool Dispatch"]
    end

    subgraph PresetLayer["Current Preset"]
        subgraph LensSet["Lenses (what Agent sees)"]
            NL["notifications"]
            L1["preset-specific lens A"]
            L2["preset-specific lens B"]
            L3["preset-specific lens C"]
        end
        subgraph ToolSet["Tools (what Agent can do)"]
            T1["meta-tools"]
            T2["switch-preset"]
            T3["notify"]
        end
    end

    subgraph Presets["Preset Definitions"]
        WHome[":home"]
        WCoding[":coding"]
        WResearch[":research"]
        WPlanning[":planning"]
        WCustom["... (custom)"]
    end

    subgraph GrassRuntime["Grass Runtime (persistent state)"]
        Packages[("packages")]
        ToolIndex[("tool-index")]
        ToolState[("tool-state")]
        Events[("events")]
        Policies[("policies")]
        HookPoints[("hook points")]
        HookHandlers[("hook handlers")]
        CurPreset[("current preset")]
    end

    subgraph HookPipeline["Extension Pipeline"]
        BH["before handlers"]
        AH["after handlers"]
    end

    subgraph Persistence[".grass-runtime/"]
        PF["packages/"]
        SF["state.edn"]
        TSF["tool-state/"]
        EF["events.edn"]
        NF["notifications.edn"]
    end

    subgraph Codex["Codex Native Tools"]
        Bash["bash"]
        FS["fs"]
        Exec["exec"]
        Net["network"]
    end

    %% External → Notifications
    Human --> NQ
    Timer --> NQ
    SysEvent --> NQ

    %% Heartbeat loop
    HB --> PA
    CurPreset --> Presets
    Presets --> LensSet
    Presets --> ToolSet
    GrassRuntime --> LensSet
    NQ --> NL
    LensSet --> PA
    ToolSet --> PA
    PA --> LLM

    %% LLM actions
    LLM --> TD
    LLM --> Codex
    TD --> BH
    BH --> T1
    T1 --> AH
    AH --> LLM

    %% Meta-tools mutate runtime
    T1 --> GrassRuntime
    T2 --> CurPreset

    %% Persistence
    GrassRuntime --> Persistence

    %% Loop back
    AH --> Events

    %% Styling
    style AgentLoop fill:#e3f2fd,stroke:#1565c0
    style PresetLayer fill:#f3e5f5,stroke:#6a1b9a
    style GrassRuntime fill:#e8f5e9,stroke:#2e7d32
    style External fill:#fff3e0,stroke:#e65100
    style HookPipeline fill:#fce4ec,stroke:#b71c1c
    style Persistence fill:#eceff1,stroke:#455a64
    style Codex fill:#e0f2f1,stroke:#00695c
```

## Agent Heartbeat 循环

```mermaid
sequenceDiagram
    participant HB as Heartbeat
    participant RT as Runtime State
    participant WS as Preset
    participant L as Lenses
    participant PA as Prompt Assembly
    participant LLM as LLM
    participant H as Hooks
    participant MT as Meta-Tools
    participant NQ as Notifications

    HB->>RT: read state
    RT-->>HB: current preset + state

    HB->>WS: get preset config
    WS-->>HB: lenses + tools + policy

    HB->>PA: assemble prompt
    PA->>L: apply lenses
    L->>RT: read state
    L->>NQ: read notifications
    NQ-->>L: pending notifications
    RT-->>L: state data
    L-->>PA: prompt fragments
    PA-->>LLM: complete prompt

    loop Tool Call Loop
        LLM-->>H: tool call
        H->>MT: dispatch (after before-handlers)
        MT->>RT: mutate state
        RT-->>MT: result
        MT->>H: after-handlers
        H-->>LLM: result
    end

    LLM-->>HB: done
    HB->>RT: persist state
    HB->>HB: schedule next heartbeat
```

## Notification 流转

```mermaid
flowchart LR
    subgraph Sources["Notification Sources"]
        HC["Human Chat"]
        TM["Timer Trigger"]
        TF["Test Failure"]
        PL["Package Loaded"]
        HK["Hook Fired"]
    end

    subgraph Queue["Notification Queue"]
        N1["notification 1 (unread)"]
        N2["notification 2 (unread)"]
        N3["notification 3 (read)"]
    end

    subgraph NLens["notifications lens"]
        Render["render unread notifications<br/>into prompt fragment"]
    end

    subgraph AgentDecision["Agent Decision"]
        Handle["handle now<br/>switch preset + act"]
        Defer["defer<br/>continue current work"]
        Dismiss["dismiss<br/>mark as not needed"]
    end

    HC --> Queue
    TM --> Queue
    TF --> Queue
    PL --> Queue
    HK --> Queue

    Queue --> NLens
    NLens --> AgentDecision

    Handle --> |"status: handled"| Queue
    Defer --> |"status: unread"| Queue
    Dismiss --> |"status: dismissed"| Queue
```

## Preset 切换

```mermaid
stateDiagram-v2
    [*] --> home

    home --> coding: need to build capability
    home --> research: need to investigate
    home --> planning: need to plan

    coding --> home: task complete
    coding --> research: need more info
    coding --> coding: test fail - keep fixing

    research --> home: research done
    research --> coding: ready to build
    research --> planning: need to plan approach

    planning --> home: plan complete
    planning --> coding: ready to execute
    planning --> research: need more info

    state home {
        [*] --> home_lenses
        home_lenses: notifications + runtime_health + recent_activity
    }
    state coding {
        [*] --> coding_lenses
        coding_lenses: notifications + package_index + focus_package + test_results
    }
    state research {
        [*] --> research_lenses
        research_lenses: notifications + task_context + findings
    }
    state planning {
        [*] --> planning_lenses
        planning_lenses: notifications + runtime_overview + pending_tasks
    }
```

## Lens 投影模型

```mermaid
flowchart LR
    subgraph RuntimeState["Runtime State"]
        P["packages"]
        TI["tool-index"]
        TS["tool-state"]
        EV["events"]
        NQ2["notifications"]
        PO["policies"]
    end

    subgraph ActiveLenses["Active Lenses (from preset)"]
        NL2["notifications lens"]
        SL["preset-specific lens A"]
        SL2["preset-specific lens B"]
    end

    subgraph PromptOutput["Prompt Fragment"]
        S1["[notifications]<br/>Human: help me with CSV<br/>System: csv-parser test FAIL"]
        S2["[lens A output]<br/>..."]
        S3["[lens B output]<br/>..."]
    end

    NQ2 --> NL2
    P --> SL
    TI --> SL
    TS --> SL
    EV --> SL2
    PO --> SL2

    NL2 --> S1
    SL --> S2
    SL2 --> S3
```
