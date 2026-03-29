# Grass Runtime v2 MVP Implementation Plan

这份文档只回答一个问题：

> 如何把 `package-create / package-test / package-load / tool-call` 这条最小自生长闭环落成代码。

它是 [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/grass-runtime-v2-mvp.md) 的实现计划，不讨论完整 v2 的 heartbeat、preset、policy、hook engine。

## 目标

MVP 的实现目标是：

1. 可以提交一个完整 package spec
2. 可以把 package materialize 到 `.grass-runtime/packages/...`
3. 可以运行该 package 的测试并拿到结构化结果
4. 可以加载该 package 并注册 exports
5. 可以通过 `tool-call` 使用 fully-qualified `tool-id` 调用刚刚加载出来的 tool

---

## 模块划分

建议先收成 6 个命名空间。

```text
grass.runtime.state
grass.runtime.package-store
grass.runtime.manifest
grass.runtime.test-runner
grass.runtime.loader
grass.runtime.dispatch
```

如果想更少，也可以先把它们压回 `grass.runtime`，但内部逻辑仍按这 6 块组织。

---

## 运行时状态

最小状态建议：

```clojure
{:runtime/id "rt_..."
 :runtime/workspace-dir ".grass-runtime"

 :packages
 {"csv-tools"
  {:package/name "csv-tools"
   :package/version "0.1.0"
   :package/manifest {...}
   :package/files {...}
   :package/status :created
   :package/exports {}
   :package/last-test nil
   :package/loaded-namespaces []
   :package/created-at "..."
   :package/updated-at "..."}}

 :tool-registry {}             ;; "csv-tools/csv-parse" -> export entry
 :lens-registry {}
 :hook-handler-registry {}

 :events []}
```

原则：

- `packages` 是 source of truth
- `tool-registry / lens-registry / hook-handler-registry` 都是派生索引
- `tool-registry` 的主键是 `tool-id = "<package>/<tool>"`

---

## 命名空间职责

### `grass.runtime.state`

负责：

- 创建 runtime
- 读取 snapshot
- 更新 runtime state
- 追加 event

建议函数：

```clojure
(create-runtime {:workspace-dir ".grass-runtime"})
(runtime-snapshot runtime)
(append-event! runtime event-type payload)
```

### `grass.runtime.package-store`

负责：

- 计算 package 目录
- 写入 package files
- 读取 package files
- 将 package metadata 写回 runtime state

建议函数：

```clojure
(package-dir runtime package-name version)
(write-package-files! runtime package-name version files)
(package-create! runtime {:package "csv-tools"
                          :version "0.1.0"
                          :files {...}})
```

### `grass.runtime.manifest`

负责：

- 解析 `package.edn`
- 校验 manifest 必填字段
- 校验 exports 结构
- 归一化 `files` map

建议函数：

```clojure
(normalize-package-files files)
(parse-package-manifest files)
(validate-export export manifest)
```

### `grass.runtime.test-runner`

负责：

- 加载 entry files
- 加载 test files
- 调用 `clojure.test`
- 返回结构化测试结果

建议函数：

```clojure
(package-test! runtime {:package "csv-tools"})
```

返回值建议：

```clojure
{:package "csv-tools"
 :passed false
 :summary {:test 3 :pass 2 :fail 1 :error 0}
 :output "...raw clojure.test output..."}
```

### `grass.runtime.loader`

负责：

- 加载 package entry files
- 解析 exports
- 按 export type 建立 registry
- 更新 package 状态为 `:loaded`

建议函数：

```clojure
(package-load! runtime {:package "csv-tools"})
```

注意：

- `tool` 进 `tool-registry`
- `lens` 进 `lens-registry`
- `hook-handler` 进 `hook-handler-registry`

### `grass.runtime.dispatch`

负责：

- 根据 `tool-id` 从 `tool-registry` 找到 export
- 构造 `ctx`
- 调用真实导出函数
- 记录 `:tool-called` event

建议函数：

```clojure
(tool-call runtime {:tool-id "csv-tools/csv-parse"
                    :arguments {:file "a.csv"}
                    :session {...}})
```

---

## Export Contract

MVP 中 package manifest 的 `:exports` 支持三类：

```clojure
{:type :tool ...}
{:type :lens ...}
{:type :hook-handler ...}
```

### Tool

```clojure
{:type :tool
 :name "csv-parse"
 :var csv-tools/parse
 :description "解析 CSV 文件"
 :input-schema {...}}
```

函数签名：

```clojure
(fn [ctx args] ...)
```

### Lens

```clojure
{:type :lens
 :name "csv-preview"
 :var csv-tools/preview-lens
 :description "展示最近处理的 CSV 数据概览"}
```

函数签名：

```clojure
(fn [runtime] -> string)
```

### Hook Handler

```clojure
{:type :hook-handler
 :hook-point :after-tool-execute
 :var csv-tools/log-csv-ops
 :description "记录 CSV 操作"}
```

MVP 里只要求能注册，不要求完整执行。

## Tool Identity

MVP 中 `tool` 的稳定标识使用：

```text
tool-id = "<package>/<tool>"
```

例如：

```text
csv-tools/csv-parse
math.basic/adder
```

约定：

- `tool-registry` 以 `tool-id` 为 key
- `tool-call` 以 `tool-id` 为主接口
- 裸 `tool-name` 只作为兼容语法存在
- 如果短名匹配多个 tool，runtime 必须返回歧义错误

---

## Meta-Tool API

MVP 只需要这 6 个接口。

### `package-create`

输入：

```clojure
{:package "csv-tools"
 :version "0.1.0"
 :files {...}}
```

输出：

```clojure
{:package "csv-tools"
 :version "0.1.0"
 :created true
 :files ["package.edn" "src/csv_tools.clj" "test/csv_tools_test.clj"]}
```

### `package-test`

输入：

```clojure
{:package "csv-tools"}
```

输出：

```clojure
{:package "csv-tools"
 :passed true
 :summary {:test 2 :pass 2 :fail 0 :error 0}
 :output "..."}
```

### `package-load`

输入：

```clojure
{:package "csv-tools"}
```

输出：

```clojure
{:package "csv-tools"
 :loaded true
 :exports {:tools ["csv-tools/csv-parse"]
           :lenses ["csv-preview"]
           :hook-handlers [{:hook-point :after-tool-execute
                            :name "csv-tools/log-csv-ops"}]}}
```

### `tool-call`

输入：

```clojure
{:tool-id "csv-tools/csv-parse"
 :arguments {:file "a.csv"}
 :session {:thread-id "..."
           :turn-id "..."
           :tool-call-id "..."}}
```

输出：

```clojure
{:value ...}
```

兼容输入语法：

```clojure
{:tool-name "csv-parse"
 :arguments {...}}
```

但仅在 `csv-parse` 全局唯一匹配时允许。

### `package-read`

输出至少包含：

```clojure
{:package "csv-tools"
 :version "0.1.0"
 :status :created|:tested|:test-failed|:loaded
 :exports {...}
 :last-test {...}
 :files [...]}
```

### `package-search`

输出至少包含：

```clojure
{:packages
 [{:package "csv-tools"
   :version "0.1.0"
   :status :loaded
   :exports {...}}]}
```

---

## 最小调用链

```mermaid
flowchart LR
    A["Agent"]
    PC["package-create"]
    PT["package-test"]
    PL["package-load"]
    TC["tool-call"]
    RT[("Runtime State")]
    FS[(".grass-runtime/packages")]

    A --> PC --> FS
    PC --> RT
    A --> PT --> RT
    A --> PL --> RT
    PL --> TC
    A --> TC --> RT
```

---

## 实现顺序

建议严格按下面顺序做。

### Phase 1: Package Store

先完成：

- `create-runtime`
- `package-create!`
- `package-read`
- `package-search`

完成标准：

- 能把 package 文件写入磁盘
- 能在 runtime 里查到 package metadata

### Phase 2: Test Runner

再完成：

- `package-test!`

完成标准：

- 能加载 entry files
- 能加载 test files
- 能返回结构化结果
- 能把结果回写到 `:package/last-test`

### Phase 3: Loader

再完成：

- `package-load!`

完成标准：

- 能解析 exports
- 能建立 `tool-registry`
- 能把 package 状态改为 `:loaded`

### Phase 4: Dispatch

最后完成：

- `tool-call`

完成标准：

- 能调用已加载 tool
- 能把返回值原样返回
- 能记录调用事件

---

## 第一个验收用例

MVP 第一个 end-to-end 用例建议固定成一个最小数学包：

```text
math.basic
  - export tool: `math.basic/adder`
  - tests: (adder 1 2) == 3
```

验收步骤：

1. `package-create(math.basic)`
2. `package-test(math.basic)` 返回通过
3. `package-load(math.basic)` 注册 `math.basic/adder`
4. `tool-call(math.basic/adder {:a 1 :b 2})` 返回 `3`

这个用例通过后，再做一个失败修复用例：

1. 创建一个带失败测试的 package
2. 覆盖同版本 package
3. 重新测试直到通过
4. 加载并调用

---

## 非目标提醒

下面这些实现不要混进 MVP：

- prompt assembly
- preset 切换
- 自动 heartbeat
- notification loop
- policy enforcement
- hook engine execution
- 状态迁移和版本升级协议

这些都属于下一阶段，不属于当前最小自生长闭环。

---

## 一句话结论

MVP 的代码实现顺序应该是：

> `package-store -> test-runner -> loader -> dispatch`

只要这条链跑通，Grass 就已经具备最关键的“Agent 可以长出新能力并立刻使用”的基础。
