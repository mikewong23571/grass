# Grass Runtime v2 MVP

这份文档只记录当前的 `MVP` 目标：先实现一个最小但真实可运行的自生长闭环，让 Agent 能创建、测试、加载并调用自己生成的 package。

## 目标

MVP 的核心不是完整的 heartbeat runtime，也不是治理层，而是下面这条闭环：

```text
package-search / package-read
-> package-create
-> package-test
-> package-load
-> tool-call
-> observe result
-> package-create again
```

一句话说：

> MVP 要先证明 Agent 可以通过 package lifecycle 让能力自己长出来。

---

## MVP 范围

MVP 只包含这 6 个对外 meta-tools：

| Tool | 作用 |
|------|------|
| `package-create` | 创建或覆盖一个 package 版本 |
| `package-test` | 运行 package 测试，返回结构化结果 |
| `package-load` | 加载 package 并注册 exports |
| `tool-call` | 通过 `tool-id` 调用已加载 package 导出的 tool |
| `package-read` | 读取 package 详情、状态、exports、测试结果 |
| `package-search` | 搜索 package |

MVP 里，Agent 的“自生长”能力完全依赖这 6 个接口。

---

## MVP 不做什么

以下内容不属于当前 MVP 的必需项：

- 自动 heartbeat 调度
- notification queue 的完整行为
- preset 切换与多 preset 工作流
- policy 治理层
- stateful tool 持久化
- hook engine 的完整执行语义
- 安全隔离与权限模型

这些能力仍然属于后续 v2/v3/v4 路线，但不阻塞 MVP。

---

## Package 创建模型

`package-create` 的语义是：

> 提交一个完整 package spec，由 runtime 校验并 materialize 到 package store。

也就是说，MVP 里的 package 创建不是“开一个空工程，再增量编辑”，而是“一次提交一个完整版本”。

最小输入模型：

```clojure
{:package "csv-tools"
 :version "0.1.0"
 :files
 {"package.edn" "{:name \"csv-tools\" ...}"
  "src/csv_tools.clj" "(ns csv-tools) ..."
  "test/csv_tools_test.clj" "(ns csv-tools-test) ..."}}
```

`package-create` 只负责：

1. 校验输入结构
2. 解析并校验 `package.edn`
3. 将 files 写入 `.grass-runtime/packages/<name>/<version>/`
4. 在 runtime state 中登记 package 元数据
5. 将 package 状态标记为 `:created`

它不负责测试，也不负责加载。

---

## Package Export Contract

MVP 中 package 可以导出三类东西：

- `tool`
- `lens`
- `hook-handler`

但 MVP 的主闭环只依赖 `tool`；`lens` 和 `hook-handler` 可以先存在于 manifest contract 中，不要求完整跑通。

示例：

```clojure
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
   :description "显示最近处理的 CSV 数据概览"}
  {:type :hook-handler
   :hook-point :after-tool-execute
   :var csv-tools/log-csv-ops
   :description "在工具执行后记录 CSV 操作"}]}
```

约束：

- `Tool` 通过 `tool-registry -> tool-call` 暴露
- `tool-call` 的主接口使用 fully-qualified `tool-id`，格式为 `"<package>/<tool>"`
- 裸 `tool-name` 只作为兼容语法存在，且仅在全局唯一匹配时允许
- `Lens` 通过 `lens-registry -> prompt assembly` 暴露
- `Hook Point` 由 runtime 定义
- `Hook Handler` 由 package 导出并订阅某个 `hook-point`

---

## MVP 数据模型

```clojure
{:runtime/id "rt_..."
 :runtime/workspace-dir ".grass-runtime"

 :packages {}                  ;; package store metadata
 :tool-registry {}             ;; tool-id -> export entry
 :lens-registry {}             ;; lens name -> export entry
 :hook-handler-registry {}     ;; hook-point -> handlers

 :events []                    ;; package-created/tested/loaded/tool-called
 :current-package nil}         ;; 可选：用于帮助 Agent 聚焦当前正在修的 package
```

这里最重要的是：

- `packages` 是 source of truth
- `tool-registry / lens-registry / hook-handler-registry` 都是派生索引

---

## MVP 主循环

```mermaid
sequenceDiagram
    participant A as Agent
    participant RT as Runtime
    participant PS as Package Store
    participant TR as Test Runner
    participant LR as Loader
    participant TI as Tool Registry

    A->>RT: package-search / package-read
    RT-->>A: current package context

    A->>RT: package-create(files)
    RT->>PS: write package files
    RT-->>A: package created

    A->>RT: package-test(package)
    RT->>TR: run tests
    TR-->>RT: structured test result
    RT-->>A: pass/fail + diagnostics

    A->>RT: package-load(package)
    RT->>LR: load entry files
    LR->>TI: register tool/lens/hook-handler exports
    RT-->>A: exports registered

    A->>RT: tool-call(tool-id, args)
    RT->>TI: resolve export
    TI-->>RT: callable tool
    RT-->>A: tool result
```

---

## MVP 成功标准

满足下面 4 条，就算 MVP 跑通：

1. Agent 能创建一个新 package
2. Agent 能根据测试失败反复覆盖同一 package 版本
3. Agent 能在测试通过后加载该 package
4. Agent 能通过 `tool-call` 调用自己刚刚生成并加载的 tool

如果这 4 条成立，Grass 就已经具备“能力可自生长”的最小闭环。

---

## 与完整 v2 的关系

- 这份文档定义的是 `当前 MVP`
- [grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md) 描述的是 `完整 v2 设计目标`
- [grass-runtime-v2-architecture-proposed.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-architecture-proposed.md) 描述的是 `建议的分层架构`

三者关系是：

```text
MVP = 先打通 package lifecycle 自生长闭环
v2 design = 完整目标模型
proposed architecture = 我们当前倾向的分层收敛方式
```
