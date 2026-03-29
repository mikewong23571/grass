# Grass Docs

当前文档分成 4 组，分别解决不同问题。

## 当前优先阅读

- [mvp-next-v2.md](/Users/mike/projs/main/grass/doc/runtime/mvp-next-v2.md)
  当前最新的执行计划与实现记录。覆盖 durable state、notification lifecycle、heartbeat loop、真实 smoke 和当前验收边界。

- [mvp-next-v1.md](/Users/mike/projs/main/grass/doc/runtime/mvp-next-v1.md)
  `mvp-next-v2` 的直接前置阶段。描述 builtin `grass.core`、preset/lens/prompt assembly 和单次 manual heartbeat 的引入过程。

- [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md)
  当前 `MVP` 目标。定义最小自生长闭环：`package-create -> package-test -> package-load -> tool-call`。

- [grass-runtime-v2-mvp-implementation-plan.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp-implementation-plan.md)
  `MVP` 的实现计划。按模块、函数签名和落地顺序拆解 `package-create / package-test / package-load / tool-call`。

- [grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md)
  完整 `v2` 设计目标。包含 package、preset、lens、policy、heartbeat、hook 等完整概念模型。

- [grass-runtime-v2-architecture-proposed.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-architecture-proposed.md)
  当前建议的分层架构收敛稿。重点是 `Kernel / Control / Perception / Execution / Extension` 五层划分。

- [grass-runtime-v2-architecture.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-architecture.md)
  完整 `v2` 目标架构图稿。偏图示，不是当前 MVP 的任务边界。

## 历史文档

- [llm-tool-runtime-design.md](/Users/mike/projs/main/grass/doc/llm-tool-runtime-design.md)
  更早的 package-first runtime 设计稿，主要服务于 v1/POC 思路。

- [llm-tool-runtime-architecture.md](/Users/mike/projs/main/grass/doc/llm-tool-runtime-architecture.md)
  对应的实现导向架构稿，同样属于更早阶段。

## 当前共识

```text
MVP = 先打通 package lifecycle 自生长闭环
MVP next v1 = 加入 builtin runtime context + manual heartbeat
MVP next v2 = 加入 durable state + notification lifecycle + minimal heartbeat loop
v2 design = 完整目标模型
proposed architecture = 当前建议的分层收敛方式
historical docs = 早期 package-first 设计背景
```
