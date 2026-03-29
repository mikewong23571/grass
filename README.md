# grass

Minimal Clojure runtime demo for Codex dynamic tools.

This app:

- starts `codex app-server` through the Clojure `codex-sdk`
- exposes fixed meta-tools for package lifecycle and tool invocation
- stores created packages inside the Clojure runtime workspace
- runs one prompt that makes Codex create, test, load, and call a package export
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

The current POC is package-first, not function-first. Codex can drive:

- `package-create`
- `package-test`
- `package-load`
- `tool-call`
- `package-search`

`tool-create` still exists as compatibility sugar, but it creates a single-tool
package internally.

Runtime-created tools are invoked through `tool-call`, not re-registered as new
top-level Codex tools. This keeps the Codex-visible surface fixed while letting
the runtime evolve packages freely.

Each loaded tool still receives a runtime context, so package exports can call
other loaded tools or package lifecycle functions from inside Clojure.

## Security / Trust Boundary

Package entry files and package tests are executed with `load-file` inside the
same local JVM process as the runtime. There is no sandboxing, privilege
separation, or capability filter around that code.

Treat runtime-created packages as trusted local code. A package can read and
write files, spawn processes, access the network, and otherwise act with the
same permissions as the user account running this demo.

Persisted runtime files under the workspace directory should also be treated as
trusted local state. The runtime now rejects unknown EDN tagged literals when
reading persisted state, but that hardening does not make the workspace safe to
share with untrusted writers.

## Run The Demo

```bash
clojure -M:demo
```

Expected output shape:

```text
Tool package-create {...} -> {...}
Tool package-test {:package "demo.adder"} -> {...}
Tool package-load {:package "demo.adder"} -> {...}
Tool tool-call {:tool-name "adder", :arguments {:a 1, :b 2}} -> 3
Loaded packages: ("demo.adder")
Exported tools: ("adder")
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

## Lint And Format

```bash
clojure -M:lint
clojure -M:lint-kondo
clojure -X:fmt check
clojure -X:fmt fix
```

- `clojure -M:lint` runs `grass.lint-runner`, which wraps `clj-kondo` output and prints a suggested fix under each reported issue.
- `clojure -M:lint` also enforces two project-level structural rules:
  - namespace files in `src/` and `test/` must stay at or below `400` lines
  - directories under `src/`, `test/`, and `doc/` must stay at or below `8` direct entries
- `clojure -M:lint-kondo` runs raw `clj-kondo` without the extra guidance layer.

If you use Babashka, the same commands are available as:

```bash
bb install-hooks
bb lint
bb format:check
bb format
bb check
```

To enable the repo-managed pre-commit hook, run:

```bash
git config core.hooksPath .githooks
```

The hook runs `clojure -X:fmt fix`, `clojure -M:lint`, and `clojure -M:test` before each commit. If formatting rewrites any tracked Clojure or EDN files, the hook stops the commit so you can review and stage the rewritten files first.

The automated tests cover:

- meta-tool registry shape
- duplicate top-level tool-name rejection
- dynamic-tool request normalization
- package create -> test -> load -> call -> search behavior
- package-load requiring a successful package-test
- nested tool calls between loaded package exports
- successful and failed dynamic-tool dispatch
- SDK compatibility handling for the current `item/tool/call` request shape
- initialize response backfill behavior

## Code Shape

- [src/grass/grass.clj](/Users/mike/projs/main/grass/src/grass/grass.clj) contains the CLI entrypoint and the real Codex demo flow
- [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj) contains the package-first runtime, package registry, test/load flow, and exported tool invocation
- [src/grass/execution/tools.clj](/Users/mike/projs/main/grass/src/grass/execution/tools.clj) contains the Codex-visible meta-tools and request normalization layer
- [src/grass/execution/codex.clj](/Users/mike/projs/main/grass/src/grass/execution/codex.clj) contains the SDK compatibility wrapper

## Design Doc

- [doc/llm-tool-runtime-design.md](/Users/mike/projs/main/grass/doc/llm-tool-runtime-design.md) describes the package-first runtime direction for LLM-created tools
- [doc/llm-tool-runtime-architecture.md](/Users/mike/projs/main/grass/doc/llm-tool-runtime-architecture.md) expands that direction into an implementation-guiding architecture
