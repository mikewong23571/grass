# LLM Tool Runtime Design

这是一份更早阶段的 `package-first runtime` 设计稿，主要对应 v1/POC 思路。

如果你要看当前结论，优先读：

- [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md)
- [grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md)
- [grass-runtime-v2-architecture-proposed.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-architecture-proposed.md)

## Summary

目标不是继续做一个“把函数塞进 map 里再 dispatch”的工具表，而是把 `grass` 设计成一个面向 LLM 的可编程运行时。

这个运行时的核心能力是：

- LLM 可以创建工具
- LLM 可以调用工具
- 工具可以组合工具
- 工具不只是单个函数，也可以是一个包
- 包可以在当前 Clojure runtime 内完成加载、测试、再加载

这份设计明确参考 Emacs 的插件体系，但不照搬 Emacs 的所有历史包袱。借鉴的是它的几个正确抽象：

- 运行时先于工具存在
- 工具应当按包组织，而不是按零散函数组织
- 包有 manifest、源码、测试、导出项、生命周期
- 加载和重新加载是 runtime 的一等能力
- “可扩展”是系统默认状态，不是补丁式附加能力

在这个设计里，Codex 不直接面对“任意宿主函数集合”，而是面对一个插件化 runtime。LLM 通过少量 meta-tool 操作这个 runtime，自由创建和使用包及工具。

## Design Goals

1. 让 LLM 在单个 Clojure runtime 内完成 create -> test -> load -> call 的闭环。
2. 工具的基本单位是 package，不是 function。
3. package 可以导出多个 tools，也可以包含共享实现代码和测试代码。
4. 当前 runtime 就是开发环境、测试环境、POC 环境，不额外引入另一层执行沙盒。
5. 初期优先给 LLM 足够的自由度，安全边界后置。

## Non-Goals

1. 当前阶段不处理强安全隔离。
2. 当前阶段不处理多租户。
3. 当前阶段不追求跨 runtime 的发布和分发协议稳定性。
4. 当前阶段不追求与 Codex 原生 dynamic tool 列表的实时双向同步。

## Core Position

应该参考 Emacs 的插件体系，而且要参考到“包是第一等对象”这一层，而不是只参考“可以动态加载代码”这一层。

如果继续沿着当前 `tool-create` 直接产出一个函数的路线走，短期能做 demo，但很快会遇到这些问题：

- 一个工具无法自然承载多个导出项
- 共享实现只能复制粘贴
- 测试和实现分离不清
- 更新工具时没有版本边界
- 很难表达依赖关系
- 工具搜索只能搜索名字，不能搜索包能力

所以 runtime 应该从 “tool registry” 演进为 “package runtime + exported tool registry”。

## Mental Model

运行时中有 4 个核心对象：

1. `package`
一个可加载单元，包含 manifest、源码、测试、导出定义。

2. `tool`
package 导出的可调用能力。tool 是 package 的导出项，不是独立存在的根对象。

3. `runtime`
当前 Clojure 进程内的状态容器，负责 package 存储、加载、卸载、测试、调用、缓存。

4. `session`
一次 LLM 对话期间对 runtime 的使用上下文。session 负责记录哪些 package 被创建、加载、更新、调用。

## Runtime Architecture

建议拆成下面几个子系统。

### 1. Package Store

负责保存 package 的定义和状态。

最小状态模型：

```clojure
{:packages
 {"math.basic"
  {:name "math.basic"
   :version "0.1.0"
   :manifest {...}
   :files {"src/math/basic.clj" "...source..."
           "test/math/basic_test.clj" "...test..."}
   :status :loaded
   :loaded-namespaces ['math.basic]
   :exports {"adder" {...}
             "multiplier" {...}}
   :test-results {...}
   :created-at "..."}}
 :tool-index
 {"adder" {:package "math.basic" :var 'math.basic/adder-tool}
  "multiplier" {:package "math.basic" :var 'math.basic/multiplier-tool}}}
```

这里要刻意区分：

- `packages` 是事实源
- `tool-index` 是导出索引

工具不是根对象，工具来自 package export。

### 2. Package Loader

负责把 package files 写入 runtime 可加载位置，load namespace，并建立 export index。

最小职责：

- 解析 manifest
- 把源码 materialize 到工作目录或内存映射目录
- `load-file` 或 `require` package namespace
- 读取 package exports
- 更新 `tool-index`

POC 阶段可以接受把 package 写到一个 runtime workspace 目录，例如：

```text
.grass-runtime/packages/<package-name>/
```

因为当前目标是最大自由度，不是纯内存极简实现。

### 3. Tool Invocation Layer

负责把 Codex 的 meta-tool 请求映射到宿主 runtime 行为。

工具调用不是直接执行任意 var，而是统一走：

```clojure
(call-tool runtime {:tool-name "adder"
                    :arguments {:a 1 :b 2}
                    :session session})
```

解析流程：

1. 从 `tool-index` 找到所属 package
2. 取出 export 定义
3. 构造调用上下文 `ctx`
4. 执行导出函数
5. 归一化结果

### 4. Test Runner

这是当前 runtime 相比外部 plugin 系统最大的优势之一。

因为我们运行在 Clojure runtime 里，LLM 创建 package 后，可以立刻：

- 加载包
- 运行包测试
- 查看失败信息
- 修改包
- 再次测试
- 最后再对外调用

这意味着 “test-first tool creation loop” 应该是内建能力，不是附属功能。

## Package Model

### Package Layout

POC 期建议 package 采用最小但完整的结构：

```text
package.edn
src/...
test/...
README.md
```

### Manifest

建议 `package.edn` 至少包含：

```clojure
{:name "math.basic"
 :version "0.1.0"
 :description "Basic math tools"
 :entry-ns math.basic
 :exports
 [{:tool-name "adder"
   :var math.basic/adder-tool
   :description "Add two numbers"
   :input-schema {:type "object"
                  :properties {:a {:type "number"}
                               :b {:type "number"}}
                  :required ["a" "b"]}}
  {:tool-name "multiplier"
   :var math.basic/multiplier-tool
   :description "Multiply two numbers"
   :input-schema {:type "object"
                  :properties {:a {:type "number"}
                               :b {:type "number"}}
                  :required ["a" "b"]}}]
 :dependencies []}
```

### Export Convention

导出项的 var 应统一满足：

```clojure
(fn [ctx args] ...)
```

这样 runtime 可以保证所有工具调用模型一致。

`ctx` 最小应包含：

```clojure
{:runtime runtime
 :session session
 :call-tool call-tool-fn
 :load-package load-package-fn
 :test-package test-package-fn
 :search-packages search-packages-fn}
```

这让 package 内部的工具可以组合其他工具，也可以触发测试和加载流程。

## Codex-Visible Meta-Tools

对 Codex 暴露的顶层 dynamic tools 不应是无限增长的真实工具列表，而应是固定的 runtime 管理接口。

POC 阶段建议固定暴露这些。

### Required

1. `package-create`
创建或覆盖一个 package。

输入：

```clojure
{:name "math.basic"
 :version "0.1.0"
 :description "Basic math tools"
 :files
 {"package.edn" "...edn..."
  "src/math/basic.clj" "...source..."
  "test/math/basic_test.clj" "...test..."}}
```

输出：

```clojure
{:package "math.basic"
 :version "0.1.0"
 :created true}
```

2. `package-test`
运行一个 package 的测试。

输入：

```clojure
{:package "math.basic"}
```

输出：

```clojure
{:package "math.basic"
 :passed false
 :summary {:test 3 :pass 2 :fail 1}
 :failures [...]} 
```

3. `package-load`
加载 package，并刷新 export index。

输入：

```clojure
{:package "math.basic"}
```

输出：

```clojure
{:package "math.basic"
 :loaded true
 :exports ["adder" "multiplier"]}
```

4. `tool-call`
调用已导出的工具。

输入：

```clojure
{:tool-name "adder"
 :arguments {:a 1 :b 2}}
```

输出：

```clojure
{:value 3}
```

### Optional But Useful

5. `package-search`
搜索 package 和导出工具。这是附带能力，不是闭环核心。

6. `package-read`
读取 package manifest、files、exports、最近测试结果。

7. `package-list`
列出当前 runtime 中的所有 package。

## Why This Is Better Than `tool-create`

`tool-create` 把 LLM 的输出单位压扁成了单个函数。

`package-create` 的好处是：

- 可以一次创建多个工具
- 可以把共享逻辑放进普通函数
- 可以写测试
- 可以升级和重载
- 可以做更接近真实插件系统的演化

如果还想兼容早期 POC，可以把 `tool-create` 保留成语法糖：

- `tool-create` 内部自动生成一个单文件 package
- 然后走 `package-create -> package-load`

也就是说：

- runtime 的第一性抽象是 package
- `tool-create` 只是 package-create 的简写

## Suggested Lifecycle

一次理想的 LLM 工作流：

1. LLM 判断当前没有合适工具。
2. LLM 调 `package-create` 创建新 package。
3. LLM 调 `package-test` 运行包测试。
4. 如果测试失败，LLM 再次 `package-create` 覆盖修改后的版本。
5. 测试通过后，LLM 调 `package-load`。
6. LLM 调 `tool-call` 使用导出工具。
7. 如有必要，LLM 调 `package-search` 或 `package-read` 复用已有 package。

这条链路和 Emacs 的真实工作体验很像：

- 写包
- 评估或加载
- 跑行为
- 修包
- 再加载

只是这里的操作者从人变成了 LLM。

## Runtime Execution Strategy

### POC Phase

直接在当前 JVM runtime 内执行：

- 写 package files 到 workspace
- `load-file` / `require`
- `clojure.test` 跑包测试
- 在同一 runtime 内更新 package 状态

这是最快能得到自由度和反馈循环的方式。

### Later Phase

如果之后要收紧边界，再逐步引入：

- package classloader 隔离
- namespace unload 策略
- package process isolation
- capability-scoped execution

但这些不是当前设计的前置条件。

## Package Reloading

必须把 reload 当成第一等能力。

建议最小行为：

1. 覆盖 package files
2. 对 package manifest 中声明的 namespaces 执行 reload
3. 重新读取 exports
4. 重建 `tool-index`
5. 保留上一轮 test result 历史

POC 阶段即使只是 `require :reload` 也比没有 reload 强很多。

## Testing Strategy

这个项目不应该只测试 runtime 自己的代码，还要把 “LLM 创建的包在当前 runtime 中跑测试” 当成一等能力。

建议有三层测试。

### 1. Runtime Unit Tests

测试 package store、loader、tool index、meta-tool 参数归一化。

### 2. Runtime Integration Tests

测试 `package-create -> package-test -> package-load -> tool-call` 的闭环，不经过真实 Codex。

### 3. Real Codex POC Tests

测试真实 Codex 通过 meta-tool 完成：

- 创建 package
- 跑测试
- 加载 package
- 调用导出工具

当前 runtime 就是这三层的共同宿主环境，这正是 Clojure runtime 的优势。

## Concrete Recommendation For `grass`

当前仓库建议从现有 `tool-create` POC 演进到下面的结构。

### Namespaces

```text
grass.runtime
grass.package-store
grass.package-loader
grass.package-test
grass.tool-index
grass.tool-api
grass.execution.codex
grass.demo
```

### Immediate Refactor Path

第一步：

- 把当前 `tool-create` 改成 `package-create` 语义
- `tool-create` 保留为兼容 alias

第二步：

- 增加 `package-test`
- 增加 `package-load`

第三步：

- `tool-call` 从函数表查找切换到 package export index 查找

第四步：

- demo 改成真实的 `package-create -> package-test -> package-load -> tool-call`

## Decision

结论很明确：

- 应该参考 Emacs 的插件设计体系
- runtime 的核心抽象应该是 package，不是单个函数工具
- LLM 面向的是“可编程 runtime”，不是“静态工具表”
- 当前阶段要优先给 LLM 足够自由度
- 安全边界和能力收缩放到下一阶段做

对这个仓库来说，下一步不应该继续加强 `tool-create` 这条土法路线，而应该把它升级为 package-first runtime。
