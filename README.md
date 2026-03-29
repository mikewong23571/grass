# grass

Minimal Clojure runtime demo for Codex dynamic tools.

This app:

- starts `codex app-server` through the Clojure `codex-sdk`
- exposes three fixed meta-tools: `tool-create`, `tool-call`, and `tool-search`
- stores created tools inside the Clojure runtime
- runs one prompt that makes Codex create a tool and then call it
- prints the tool-call trace and the final assistant response

## Prerequisites

- Clojure CLI
- local `codex` CLI on `PATH`
- a working Codex authentication state on this machine

The demo currently includes a small compatibility shim because the checked-in
`codex-sdk` commit lags the current app-server on:

- `initialize` response shape
- `item/tool/call` request field names

The transport, thread lifecycle, and turn lifecycle still go through the SDK.

## Runtime Model

Codex only sees the fixed meta-tools.

Created tools are stored in the host Clojure runtime and are invoked through
`tool-call`, not as newly registered top-level Codex tools. That keeps the POC
simple while still proving the full create -> call loop.

The current `tool-create` accepts source strings that evaluate to:

```clojure
(fn [ctx args] ...)
```

`ctx` includes host callbacks for nested tool usage, so created tools can call
other created tools.

## Run The Demo

```bash
clojure -M:demo
```

Expected output shape:

```text
Tool tool-create {...} -> {...}
Tool tool-call {:name "adder", :arguments {:a 1, :b 2}} -> 3
Stored tools: ["adder"]
3
```

You can also override the operands and model:

```bash
clojure -M:demo --lhs 7 --rhs 8 --model gpt-5.4
```

## Test

```bash
clojure -M:test
```

The automated tests cover:

- meta-tool registry shape
- duplicate top-level tool-name rejection
- dynamic-tool request normalization
- create -> call -> search behavior for runtime tools
- nested tool calls between created tools
- successful and failed dynamic-tool dispatch
- SDK compatibility handling for the current `item/tool/call` request shape
- initialize response backfill behavior

## Code Shape

- [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) contains the CLI entrypoint and the create -> call demo flow
- [src/grass/tools.clj](/Users/mike/projs/main/grass/src/grass/tools.clj) contains the host-side tool store, compiler, service layer, and Codex-visible meta-tools
- [src/grass/codex.clj](/Users/mike/projs/main/grass/src/grass/codex.clj) contains the SDK compatibility wrapper

## Design Doc

- [doc/llm-tool-runtime-design.md](/Users/mike/projs/main/grass/doc/llm-tool-runtime-design.md) describes the package-first runtime direction for LLM-created tools
- [doc/llm-tool-runtime-architecture.md](/Users/mike/projs/main/grass/doc/llm-tool-runtime-architecture.md) expands that direction into an implementation-guiding architecture
