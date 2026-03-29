# Grass LLM Tool Runtime Architecture (Package-First)

Version: v0.1 (design doc)

这是一份更早阶段、偏实现导向的 package-first 架构稿，主要对应 v1/POC。

如果你要看当前版本，优先读：

- [grass-runtime-v2-mvp.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-mvp.md)
- [grass-runtime-v2-design.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-design.md)
- [grass-runtime-v2-architecture-proposed.md](/Users/mike/projs/main/grass/doc/runtime/grass-runtime-v2-architecture-proposed.md)

This document expands on `doc/llm-tool-runtime-design.md` and is intended to be implementation-guiding.

## 1. Goals And Non-Goals

### Goals

1. Provide a Clojure runtime that an LLM can use to create packages (plugins), test them, load them, and call exported tools in a closed loop.
2. Make `package` the first-class unit of creation and lifecycle, not a single function.
3. Allow a package to export multiple tools, share implementation code, and ship tests.
4. Keep the development loop inside the current JVM process (fast iteration): create -> test -> load -> call.
5. Keep Codex-visible tools fixed (meta-tools). Runtime-created tools are invoked through `tool-call`, not registered as new top-level Codex tools.
6. Prefer maximal freedom in the POC stage; tighten boundaries later.

### Non-Goals (for now)

1. Strong security isolation (process sandboxing, capability filtering, filesystem/network restrictions).
2. Multi-tenant separation.
3. Stable distribution format / publishing workflow across machines.
4. Hot-swapping code without any state leakage in the JVM (we accept limitations in v0.x).

## 2. Terminology

- `Runtime`: The host Clojure process plus its in-memory state and on-disk workspace.
- `Package`: A plugin unit created by the LLM. Contains manifest, source files, test files, and exports.
- `Tool`: A callable function exported by a package. Tools are not root objects; they are exports.
- `Meta-tools`: Fixed Codex-visible dynamic tools that operate on the runtime (create/load/test/call/search/read/list).
- `Session`: A logical context for one Codex thread/turn flow. Used for trace and correlation.

## 3. High-Level Architecture

The system is composed of these subsystems.

1. **Codex Adapter**
   - Starts `codex app-server` via `codex-sdk`.
   - Registers a fixed set of meta-tools as dynamic tools.
   - Receives `item/tool/call` requests and dispatches to the runtime meta-tool handlers.
   - Normalizes tool outputs to app-server dynamic tool response format.

2. **Runtime Core**
   - Owns in-memory `RuntimeState` (atom).
   - Provides APIs for package lifecycle and tool invocation.
   - Maintains indices for exports and package metadata.

3. **Package Store**
   - Persists package material (manifest + files) to a workspace directory.
   - Stores derived data: load status, loaded namespaces, last test result, export index entries.

4. **Package Loader**
   - Materializes package files to disk under the runtime workspace.
   - Loads package code into the current JVM (via `load-file` / `require` / `:reload`).
   - Extracts exports and updates the tool index.

5. **Test Runner**
   - Loads package test namespaces.
   - Runs `clojure.test` for the package.
   - Collects structured results and attaches them to package state.

6. **Tool Invocation Layer**
   - Resolves a tool name to a package export (via `tool-index`).
   - Builds a `ctx` map for the tool (includes nested calls and runtime ops).
   - Calls the exported function with `(fn [ctx args] ...)`.
   - Normalizes output.

## 4. Data Model (RuntimeState)

The state is intentionally data-oriented. Suggested shape:

```clojure
{:runtime/id "rt_..."
 :runtime/workspace-dir ".grass-runtime"
 :packages
 {"math.basic"
  {:package/name "math.basic"
   :package/version "0.1.0"
   :package/description "Basic math tools"
   :package/manifest {...}
   :package/files {"package.edn" "...edn..."
                   "src/math/basic.clj" "...source..."
                   "test/math/basic_test.clj" "...test..."}
   :package/status :created|:loaded|:load_failed|:tested|:test_failed
   :package/loaded-namespaces ['math.basic 'math.basic_test]
   :package/exports
   {"adder"
    {:tool/name "adder"
     :tool/description "Add two numbers"
     :tool/input-schema {...}
     :tool/var 'math.basic/adder-tool}}
   :package/last-test {...}
   :package/created-at "..."
   :package/updated-at "..."}}
 :tool-index
 {"adder" {:package/name "math.basic"
           :tool/name "adder"
           :tool/var 'math.basic/adder-tool}}
 :events
 [{:event/ts "..."
   :event/type :package-created|:package-loaded|:package-tested|:tool-called
   :event/payload {...}}]}
```

Design choice: keep `packages` as the source of truth, `tool-index` as a derived index.

## 5. Package Format

### 5.1 Workspace Layout

Runtime maintains a writable workspace directory, default:

```text
.grass-runtime/
  packages/
    math.basic/
      0.1.0/
        package.edn
        src/...
        test/...
  logs/
  tmp/
```

Write-on-create: `package-create` materializes under `.grass-runtime/packages/<name>/<version>/...`.

### 5.2 Manifest (`package.edn`)

Manifest should be EDN and must be machine-validated by the runtime. Minimal required fields:

```clojure
{:name "math.basic"
 :version "0.1.0"
 :description "Basic math tools"
 :entry {:ns math.basic
         :files ["src/math/basic.clj"]}
 :tests {:namespaces [math.basic-test]
         :files ["test/math/basic_test.clj"]}
 :exports
 [{:tool-name "adder"
   :var math.basic/adder-tool
   :description "Add two numbers"
   :input-schema {:type "object"
                  :properties {:a {:type "number"}
                               :b {:type "number"}}
                  :required ["a" "b"]
                  :additionalProperties false}}]
 :dependencies [{:package "strings.util" :version "0.3.0"}]}
```

Notes:

- `:entry.files` exists because the runtime cannot rely on JVM classpath updates at runtime.
- The loader uses explicit file lists to `load-file` in deterministic order.

### 5.3 Export Contract

Each export `:var` must resolve to an IFn with signature:

```clojure
(fn [ctx args] ...)
```

`args` is a map. `ctx` is a map provided by runtime (see below).

## 6. Runtime Context (`ctx`)

Every tool invocation receives a `ctx` map. Minimal contract:

```clojure
{:runtime runtime-handle
 :session {:thread-id "...", :turn-id "...", :tool-call-id "..."}
 :call-tool (fn [tool-name arguments] ...)
 :package-create (fn [spec] ...)
 :package-test (fn [package] ...)
 :package-load (fn [package] ...)
 :package-read (fn [package] ...)
 :package-search (fn [query] ...)}
```

This enables:

- Tool composition (tools calling other tools)
- Packages managing their own lifecycle (test/load) in POC mode
- Richer traces (session correlation)

## 7. Meta-Tools (Codex-Visible API)

Codex sees a fixed set of dynamic tools. The meta-tool set must support the closed loop:

### 7.1 Required For Closed Loop

1. `package-create`
   - Create or overwrite a package definition and files.
   - Input:
     - `name`, `version`, `description`
     - `files` map: path -> content (string)
   - Output:
     - `{ :package ..., :version ..., :created true }`

2. `package-test`
   - Load test files for the package and run tests.
   - Output includes structured failures.

3. `package-load`
   - Load package entry files and rebuild export indices.
   - Output includes exported tool names.

4. `tool-call`
   - Input: `{ :tool-name "adder", :arguments {...} }`
   - Output: `{ :value ... }` (or any EDN-serializable value)

### 7.2 Optional / Convenience

5. `package-search`
   - Search packages by name/description and optionally exports.

6. `package-read`
   - Read manifest, files, exports, last test result.

7. `package-list`
   - List available packages and statuses.

### 7.3 Compatibility Layer

During transition from current POC (function-based `tool-create`), keep:

- `tool-create` as a sugar:
  - It generates a single-package layout in-memory
  - Calls `package-create` internally
  - Optionally calls `package-load` immediately

This preserves the existing demo while shifting the real abstraction to package-first.

## 8. Loading And Reloading

### 8.1 Loading Strategy (v0.x)

In v0.x, do not depend on dynamic classpath modification. Use deterministic file loads:

1. Write package files to `.grass-runtime/...`.
2. For each file in `manifest[:entry][:files]`, call `load-file` with absolute path.
3. Resolve each export var and validate `(ifn? @var)` or `(ifn? (var-get ...))`.
4. Update `tool-index`.

Why: `load-file` works without classpath changes and is simple enough for POC.

### 8.2 Reloading Strategy (v0.x)

Reload is required, but perfect unloading is not.

Minimal approach:

1. Overwrite files on disk.
2. `load-file` entry files again, or `require` `:reload` if the ns is on classpath.
3. Re-resolve export vars and rebuild index.

Known limitation: stale vars or state leakage may occur. Acceptable in POC.

### 8.3 Future Hardening (later phases)

Possible evolutions:

- Per-package classloader
- Namespace eviction / symbol unmapping
- Separate JVM process per package

These are explicitly deferred until after capability boundaries are introduced.

## 9. Testing Flow

Testing is a first-class runtime operation.

### 9.1 POC Test Model

1. `package-test` ensures test files exist in the workspace.
2. Load test files via `load-file`.
3. Determine test namespaces (from manifest `:tests.namespaces` or by scanning `ns` forms).
4. Run `(clojure.test/run-tests ...)`.
5. Convert results into structured payload:
   - counts: test/pass/fail/error
   - failures: [{:ns ..., :var ..., :expected ..., :actual ..., :message ...}]
   - stderr/out capture (optional)

### 9.2 Determinism And Debuggability

`package-test` must return enough information for the LLM to fix code:

- failing assertions and their forms
- stack traces for errors
- the exact namespace/file that failed

## 10. Tool Output Normalization

Because meta-tools respond over app-server dynamic tool responses, the runtime must normalize:

- Return value -> EDN string
- Wrap into `contentItems` with type `inputText`

Design choice: always return EDN strings for programmatic results. This makes it easy for the LLM to parse.

Example meta-tool response item (host -> Codex):

```clojure
{:success true
 :content-items [{:type "inputText"
                  :text "{:package \"math.basic\" :loaded true :exports [\"adder\"]}"}]}
```

## 11. Evolution Phases

### Phase 0 (done)

- Fixed meta-tools (`tool-create`, `tool-call`, `tool-search`) creating single functions in-memory.
- Real Codex integration via app-server and dynamic tool call callback.

### Phase 1 (next)

- Introduce package model:
  - `package-create`, `package-load`, `package-test`, `tool-call`
- Keep `tool-create` as sugar calling `package-create`.
- Persist packages to `.grass-runtime/`.

### Phase 2

- Add package read/list/search endpoints.
- Add dependency loading order and basic dependency resolution.
- Add basic reload semantics (overwrite + reload + reindex).

### Phase 3

- Trace and observability:
  - per session call trace
  - package load/test logs
- Better error typing and standardized error payloads for LLM.

### Phase 4 (boundary tightening)

- Capability boundary design (not implementation) and migration path:
  - allowlists for runtime APIs
  - package permission manifests
  - restricted evaluation modes

## 12. Tradeoffs (Explicit)

1. Fixed meta-tools vs dynamic tool list growth
   - Fixed meta-tools keep the Codex integration stable and avoid tool-list resync complexity.
   - Dynamic top-level tool registration can be added later but is not required for the closed loop.

2. `load-file` vs classpath mutation
   - `load-file` is simple and reliable for POC but has imperfect reload/unload.
   - Proper isolation requires bigger machinery; defer.

3. EDN as the lingua franca
   - EDN is natural in Clojure and makes results parseable for LLMs.
   - JSON-schema input remains required for Codex tool UI/validation; runtime should treat schemas as metadata at first.

4. Max freedom first
   - Enables fast prototyping and emergent workflows.
   - Accumulates technical debt and safety risk; plan Phase 4 explicitly to avoid unbounded growth.

## 13. Implementation Checklist (for the next PR)

1. Add new meta-tools and keep existing ones as aliases:
   - `package-create`, `package-load`, `package-test`, `tool-call`
2. Add runtime workspace directory and file materialization helpers.
3. Implement package store + tool-index.
4. Implement package loader using manifest `:entry.files`.
5. Implement test runner using manifest `:tests.files` and `:tests.namespaces`.
6. Update demo prompt to force the full `package-create -> package-test -> package-load -> tool-call` loop.
7. Add non-Codex integration tests that run the loop purely inside Clojure.
