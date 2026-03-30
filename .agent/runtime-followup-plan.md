# Complete runtime follow-up scope with narrow callback APIs and explicit contracts

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds.

This document must be maintained in accordance with `.agent/PLANS.md`.

## Purpose / Big Picture

The runtime hardening work is complete, but three follow-up items remain open: package callbacks still receive a wider capability surface than they need, runtime state and the runtime handle are still validated mostly by convention, and the repository has not yet made a final observability decision for restore and scheduler boundaries. After the work in this plan lands, package tools and hooks will run against explicit supported APIs instead of ad hoc access to the raw runtime internals, runtime construction and restore will fail early when core shapes drift, and operators will have one consistent observability story for boundary failures without guessing whether they should read logs or runtime events.

This matters because the current system is intentionally loading and executing locally authored package code. That is acceptable for this repository, but the allowed surface area must be deliberate. A contributor should be able to prove the result by running the test suite, by seeing that malformed runtime state is rejected with a readable `ex-info`, by seeing that hook callbacks no longer receive an internal escape hatch back into the runtime, and by seeing that restore and scheduler failures continue to appear as structured runtime events without adding a new logging dependency.

## Progress

- [x] (2026-03-29 16:11Z) Re-read `.agent/PLANS.md`, reviewed the completed runtime remediation work, and identified the remaining follow-up scope that still needs implementation.
- [x] (2026-03-29 16:11Z) Inspected `src/grass/runtime/lifecycle/dispatch.clj`, `src/grass/runtime/lifecycle/hooks.clj`, `src/grass/runtime/state.clj`, `src/grass/runtime.clj`, `src/grass/core.clj`, and the existing runtime tests to map the current callback surface and validation gaps.
- [x] (2026-03-29 16:11Z) Confirmed repository constraints that affect the design: `src/grass/runtime` and `test/grass/runtime` are already at the direct-entry limit, and `src/grass/runtime.clj` is already near the 400-line namespace limit.
- [x] (2026-03-29 16:11Z) Chose the implementation direction for the follow-up work: keep structured runtime events as the source of truth instead of adding a logging library, introduce explicit callback API constructors, and add a small constructor/assertion layer instead of a `clojure.spec.alpha` rollout.
- [x] (2026-03-29 16:11Z) Wrote this ExecPlan.
- [x] (2026-03-29 16:26Z) Reviewed the initial plan against existing tests and tightened three compatibility constraints: hooks must remain unable to re-enter tool dispatch through callback context, dispatch resolve failures keep their exception-first contract, and scheduler success-path event names remain unchanged.
- [x] (2026-03-29 16:46Z) Re-ran the baseline from the repository root: `clojure -M:test` passed and `clojure -M:lint` reported zero errors and zero warnings before any edits.
- [x] (2026-03-29 16:46Z) Implemented `src/grass/runtime/lifecycle/observability.clj`, migrated dispatch, hooks, restore, heartbeat, and scheduler failure payloads to shared throwable summaries, added failure-summary regression tests, and fixed a scheduler shutdown race revealed by the new coverage.
- [x] (2026-03-29 16:46Z) Implemented `src/grass/runtime/lifecycle/api.clj`, replaced ad hoc callback context construction in dispatch and hooks, removed raw runtime escape hatches from callback maps, and added tests proving the tool runtime view hides implementation keys and hook callbacks no longer receive `:runtime-snapshot` or `:call-tool`.
- [x] (2026-03-29 16:46Z) Implemented `src/grass/runtime/lifecycle/contracts.clj`, wired runtime-handle and runtime-state assertions into runtime creation, state updates, restore completion, and callback API construction, and added regression tests for malformed restored state, malformed callback-boundary state, and invalid update results.
- [x] (2026-03-29 16:46Z) Ran milestone-targeted validation during implementation and finished with green `clojure -M:test` and `clojure -M:lint` runs from the repository root. The full suite now passes with 74 tests and 303 assertions.
- [x] (2026-03-30 00:38Z) Closed the remaining review follow-ups by restoring legacy snapshots that omit `:heartbeat`, adding direct async scheduler failure-summary coverage, and re-running `clojure -M:test` plus `clojure -M:lint`. The full suite now passes with 76 tests and 310 assertions.

## Surprises & Discoveries

- Observation: the obvious place for new source files, `src/grass/runtime`, is already full from the linter's point of view because it has seven files plus the `lifecycle` directory.
  Evidence:
    `find src/grass/runtime -maxdepth 1 -mindepth 1 | sort` returned eight direct entries.

- Observation: `test/grass/runtime` is also already at the direct-entry limit, so the implementation cannot add a new top-level test namespace there.
  Evidence:
    `find test/grass/runtime -maxdepth 1 -mindepth 1 | sort` returned eight direct entries.

- Observation: `src/grass/runtime.clj` is already close to the repository's 400-line namespace limit, so most of the new behavior must live in helper namespaces and not inlined wiring.
  Evidence:
    `wc -l src/grass/runtime.clj` returned `385`.

- Observation: hook handlers can currently attempt recursive tool dispatch only because they receive the raw runtime handle in `(:runtime ctx)`, but the existing contract is that this attempt fails and records `:hook-failed` rather than re-entering successfully.
  Evidence:
    `test/grass/runtime/hook_test.clj` contains a fixture where `recurse-after` calls `(rt/tool-call (:runtime ctx) ...)`.
    That same test currently expects `[:tool-called :hook-failed]` rather than a nested successful tool call.

- Observation: the repository currently has no logging library dependency, and the remaining `println` usage is in CLI/demo or lint output, not in runtime lifecycle code.
  Evidence:
    `deps.edn` lists only `org.clojure/clojure` and `codex-sdk` under base deps.
    `rg -n "taoensso|tools\\.logging|println|prn|log/|log-" src test README.md` found `println` in `src/grass/grass.clj` and `src/grass/lint_runner.clj`, but no runtime logger library.

- Observation: narrowing scheduler failure reporting exposed a pre-existing race where `heartbeat-loop-running?` could return false before the loop entry was actually closed, which left the heartbeat status observable as `:running` after the test thought shutdown had finished.
  Evidence:
    The first Milestone 1 targeted test run failed in `test/grass/control/scheduler_test.clj` with `expected: (= :stopped ...) actual: (not (= :stopped :running))`.
    Treating any non-closed scheduler entry as still running resolved the race without changing success-path event names.

- Observation: malformed restored heartbeat state could still blow up as a raw `ClassCastException` during normalization before the new contract layer got a chance to report a readable `ExceptionInfo`.
  Evidence:
    The first Milestone 3 targeted test run failed in `test/grass/runtime/persistence_test.clj` with `java.lang.ClassCastException` from `grass.runtime.state/normalize-heartbeat-state`.
    Adding an explicit map check in `normalize-restored-heartbeat` restored the intended `:grass/invalid-runtime-state` error contract at path `[:heartbeat]`.

- Observation: the stricter restore path still needed one explicit legacy-compatibility carveout for snapshots that predate persisted heartbeat metadata entirely.
  Evidence:
    Review identified that `normalize-restored-heartbeat` would reject missing `:heartbeat` as malformed even though omission is a plausible legacy shape.
    Treating `nil` heartbeat data as `state/default-heartbeat-state` preserved the fail-fast behavior for malformed heartbeat values while allowing legacy snapshots with no heartbeat block to restore successfully.

## Decision Log

- Decision: Do not add a logging library in this follow-up.
  Rationale: The runtime already persists structured events and enriched failure payloads, and the repo has no existing logging stack to extend. Adding `clojure.tools.logging` or another logger now would create a second observability channel without a clear operator need. The implementation will instead centralize boundary failure payload shaping in a small helper namespace so a logger can be added later from one place if requirements change.
  Date/Author: 2026-03-29 / Codex

- Decision: Replace both `runtime-context` and `hook-context` with constructors from a dedicated callback API namespace and stop exposing the raw runtime handle to package code.
  Rationale: The current `ctx` maps are ad hoc and too permissive. Package tools should receive only supported operations, and hook handlers should receive an even smaller set. Existing tests already treat hook-triggered recursive dispatch through callback context as disallowed behavior, so the narrowed hook API will preserve that restriction rather than replacing one escape hatch with another.
  Date/Author: 2026-03-29 / Codex

- Decision: Use a small constructor/assertion layer instead of rolling out `clojure.spec.alpha`.
  Rationale: This repository does not currently use `spec`, and the immediate need is to fail early on malformed runtime handles and core state snapshots. A focused assertion layer is cheaper to adopt, easier to keep close to the runtime implementation, and easier to make part of create/restore flows without widening the change set.
  Date/Author: 2026-03-29 / Codex

- Decision: Place all new implementation namespaces under `src/grass/runtime/lifecycle/` and expand existing runtime test namespaces instead of adding new top-level entries under `src/grass/runtime` or `test/grass/runtime`.
  Rationale: The repository linter allows at most eight direct entries per directory. This structure keeps the work lint-compliant before any code is written.
  Date/Author: 2026-03-29 / Codex

- Decision: Keep the existing observable contracts for dispatch and scheduler success paths while standardizing only failure summaries.
  Rationale: Current tests already lock in dispatch resolve failures as exception-first behavior and scheduler success paths as `:heartbeat-loop-started` and `:heartbeat-loop-stopped` events. The follow-up should unify throwable payload shaping without adding duplicate success events or silently converting exception-only paths into event-only paths.
  Date/Author: 2026-03-29 / Codex

- Decision: Consider any scheduler entry that has not been marked closed as still running for control-plane purposes.
  Rationale: The previous implementation used transient worker fields (`:running?`, `:waiting?`, and the scheduled task handle) to answer `heartbeat-loop-running?`, which allowed a false negative in the narrow window between clearing those fields and recording the final stopped state. Keying the public predicate off the `:closed?` lifecycle flag preserves the intended operator view and removes test flakiness without changing the scheduler event contract.
  Date/Author: 2026-03-29 / Codex

- Decision: Guard restored heartbeat normalization with an explicit map check before merging defaults.
  Rationale: The contract layer should fail malformed restore data with readable `ExceptionInfo`, not raw host-language type errors. A small local guard in `normalize-restored-heartbeat` catches the remaining early failure point before `merge` can throw a `ClassCastException`.
  Date/Author: 2026-03-29 / Codex

- Decision: Treat missing restored heartbeat data as a legacy-compatibility case and normalize it to the default heartbeat state.
  Rationale: Missing `:heartbeat` is materially different from malformed heartbeat data. The former can come from older persisted layouts and should restore safely; the latter should still fail with `:grass/invalid-runtime-state`.
  Date/Author: 2026-03-30 / Codex

## Outcomes & Retrospective

The planned follow-up work is now fully shipped. `src/grass/runtime/lifecycle/observability.clj` centralizes throwable summaries and is used by dispatch, hooks, restore, heartbeat, and scheduler boundaries so failure payloads now share `:boundary`, `:class`, `:message`, and optional `:data` fields without adding a logger dependency. `src/grass/runtime/lifecycle/api.clj` now constructs the only supported callback maps, which means tool callbacks receive a read-only runtime view plus the supported helper functions, while hook callbacks no longer receive `:runtime-snapshot`, `:call-tool`, or the raw runtime handle. `src/grass/runtime/lifecycle/contracts.clj` now validates runtime handles and runtime state in create, update, restore, and callback-boundary flows, and malformed persisted state fails with readable `ExceptionInfo` that points at the bad path.

The final proof is a green `clojure -M:test` run with 76 tests and 310 assertions and a green `clojure -M:lint` run from `/Users/mike/projs/main/grass`. The main lesson from implementation is that the architectural direction in the design phase was correct, but a few boundary cases only became obvious once the new tests existed: the scheduler had a small shutdown race, restore had one heartbeat-normalization path that could bypass the new contract layer, and legacy snapshots that omit heartbeat metadata needed an explicit compatibility path. Fixing those cases kept the final system aligned with the original purpose of explicit contracts, narrow package APIs, and event-first observability.

## Context and Orientation

The runtime handle in this repository is the map returned by `grass.runtime/create-runtime` in `src/grass/runtime.clj`. It currently holds at least `:workspace-dir`, `:notification-sink`, `:scheduler`, `:state`, and `:persist!`. The runtime state is the map stored in the `:state` atom; `src/grass/runtime/state.clj` builds and mutates it, and that state contains packages, registries, heartbeat metadata, notifications, and recent events.

Package tool callbacks are dispatched in `src/grass/runtime/lifecycle/dispatch.clj`. Today that file constructs a broad `runtime-context` map containing the raw runtime handle plus helper functions such as `:call-tool`, `:package-create`, `:package-test`, `:package-load`, `:package-read`, `:package-search`, `:switch-preset`, `:runtime-inspect`, `:notify`, `:enqueue-notification`, and `:mark-notification`. Hook callbacks are run from `src/grass/runtime/lifecycle/hooks.clj`. Today `hook-context` is smaller, but it still exposes `:runtime-snapshot` and a `:runtime` field that, in practice, allows package code to reach back into the raw runtime.

The builtin package exported from `src/grass/core.clj` is the main consumer of the tool callback API. It uses `:switch-preset`, `:runtime-inspect`, `:notify`, `:mark-notification`, `:package-create`, `:package-test`, `:package-load`, `:package-read`, `:package-search`, and `:call-tool`. Existing package fixtures in `test/grass/runtime/dispatch_test.clj` and `test/grass/runtime/hook_test.clj` prove that third-party packages also use `:call-tool` and `:notify`.

The current observability model is event-first. Runtime lifecycle changes append structured events into runtime state, which is persisted to disk. The remaining `println` calls belong to CLI/demo and lint output paths, not to the runtime lifecycle. This means the real follow-up question is not "which logger should we add," but "how do we make boundary failures use one consistent payload format and one consistent source of truth without changing already-tested success-path event names or exception contracts."

Two repository constraints must shape the implementation. First, the lint rules enforce a maximum of 400 lines per namespace file. Second, the lint rules enforce a maximum of eight direct entries per directory. Because `src/grass/runtime` and `test/grass/runtime` are already full, this plan must avoid adding new top-level files or directories there. New helper namespaces must therefore live under the existing `src/grass/runtime/lifecycle/` directory, and tests must be added to existing runtime test namespaces rather than new top-level files.

## Plan of Work

Implementation will proceed in three milestones so that each stage leaves the repository in a working, testable state.

### Milestone 1: Finalize observability at runtime boundaries

This milestone resolves follow-up item 15 by making the observability decision executable. The repository will keep structured runtime events as the canonical operator signal and will not add a new logging dependency to `deps.edn`. Instead, add `src/grass/runtime/lifecycle/observability.clj` with small helpers that normalize throwable data into compact maps and merge that summary into existing failure payloads. The helper should capture at least the throwable class, message, `ex-data` when present, and a small boundary identifier such as `:dispatch/tool-resolve`, `:hooks/hook-failed`, `:scheduler/run`, or `:restore/package`.

Use this helper from the existing runtime boundaries that already decide what operators need to know: tool dispatch failure handling in `src/grass/runtime/lifecycle/dispatch.clj`, hook failure recording in `src/grass/runtime/lifecycle/hooks.clj`, restore degradation paths in `src/grass/runtime/lifecycle/restore.clj`, and scheduler failure handling in `src/grass/control/scheduler.clj`. The goal is not to emit more events everywhere. The goal is to remove ad hoc payload shaping so failure payloads all carry the same core error fields and future logger integration, if ever needed, has exactly one place to hook in. Preserve the current success-path scheduler events `:heartbeat-loop-started` and `:heartbeat-loop-stopped`, and preserve the current dispatch behavior where resolve failures raise `ExceptionInfo` instead of appending a new runtime event.

The milestone is complete when `deps.edn` remains unchanged, existing event-producing failure paths still appear in runtime history, dispatch resolve failures still preserve their exception contract, and failure payloads from those paths share a common structure. Extend existing runtime tests instead of creating new top-level files; `test/grass/runtime/dispatch_test.clj`, `test/grass/runtime/hook_test.clj`, and `test/grass/runtime/persistence_test.clj` are the right homes. If scheduler coverage needs expansion, add it to `test/grass/control/scheduler_test.clj` rather than creating a new runtime directory entry.

### Milestone 2: Replace ad hoc callback contexts with explicit APIs

This milestone resolves follow-up item 10. Add `src/grass/runtime/lifecycle/api.clj` and move callback context construction there. Define one constructor for tool callbacks and one constructor for hook callbacks. Both constructors should return ordinary maps so package code continues to use the same style, but the maps must now be deliberate contracts rather than whatever helper functions happened to be convenient.

The tool callback API should include `:session`, a read-only `:runtime` view map containing only stable descriptive fields such as `:runtime/id`, `:runtime/workspace-dir`, and `:preset`, and the supported operations required by builtin tools: `:call-tool`, `:switch-preset`, `:runtime-inspect`, `:notify`, `:mark-notification`, `:package-create`, `:package-test`, `:package-load`, `:package-read`, and `:package-search`. It should not expose `:enqueue-notification`, raw atoms, or the raw runtime handle. The hook callback API should be narrower still: `:session`, `:hook-point`, the same read-only runtime view, `:runtime-inspect`, and `:notify`. It must not expose `:runtime-snapshot`, `:call-tool`, or the raw runtime handle.

Update `src/grass/runtime/lifecycle/dispatch.clj` to call the new tool API constructor, and update `src/grass/runtime/lifecycle/hooks.clj` to call the new hook API constructor. Migrate tests and fixtures that currently rely on `(:runtime ctx)` being a raw runtime handle. The existing recursive hook test should continue to prove that hooks cannot re-enter tool dispatch through callback context after the raw runtime handle is removed. Add at least one regression assertion proving that the exposed runtime view under `(:runtime ctx)` no longer contains implementation-only keys such as `:state`, `:scheduler`, or `:persist!`, and that hooks no longer receive `:runtime-snapshot`.

The milestone is complete when builtin tools still work unchanged from the outside, hook-triggered re-entry through callback context remains disallowed, and runtime package callbacks can no longer escape through a raw runtime object.

### Milestone 3: Add runtime-handle and runtime-state contracts

This milestone resolves follow-up item 11. Add `src/grass/runtime/lifecycle/contracts.clj` with a focused assertion layer. This namespace should validate two related but distinct things. First, it should validate the runtime handle map used by runtime/control code. Second, it should validate the runtime state snapshot stored in the runtime atom and persisted by the restore pipeline.

For the runtime handle, assert the presence and basic shape of the fields that other namespaces actually depend on: `:workspace-dir` must be a string, `:state` must be an atom-like reference holding a map, `:scheduler` must be an atom-like reference, `:persist!` must be a function, and `:notification-sink` may be nil or a function. For the runtime state, assert the presence and map/vector shape of the core top-level keys created in `src/grass/runtime/state.clj`: runtime identity, workspace dir, package and registry maps, `:event-seq`, `:events`, `:preset`, `:preset-registry`, `:notifications`, `:policies`, `:outbox`, and normalized `:heartbeat`. The contract layer does not need to validate every package manifest field in depth; it needs to catch structural drift early and fail with readable `ex-info` that names the missing or malformed key.

Wire these assertions into the places where malformed data is expensive: immediately after constructing base runtime state, immediately after restore produces a runtime state, and at the callback API boundary where package code would otherwise inherit an invalid runtime view. Keep the assertions cheap and deterministic. The main entry points should be explicit functions such as `assert-runtime-handle!`, `assert-runtime-state!`, `build-runtime-view`, `build-tool-api`, and `build-hook-api`, not macros.

This milestone is complete when malformed runtime handles or restored states fail early with informative exceptions, valid runtime creation still succeeds, persisted runtime restore still works, and the callback API constructors rely on the same contract helpers instead of re-implementing key checks.

## Concrete Steps

Work from the repository root:

    cd /Users/mike/projs/main/grass

Before editing, re-run the current baseline so there is a known-good starting point:

    clojure -M:test
    clojure -M:lint

Expect both commands to pass. `clojure -M:lint` should still report zero errors and zero warnings.

Implement Milestone 1 first. Add `src/grass/runtime/lifecycle/observability.clj`, then update the existing boundary call sites to use it. After that edit set, run:

    clojure -M:test -n grass.runtime.dispatch-test -n grass.runtime.hook-test -n grass.runtime.persistence-test
    clojure -M:lint

Expect the targeted tests and lint to pass before moving on.

Implement Milestone 2 next. Add `src/grass/runtime/lifecycle/api.clj`, switch dispatch and hooks to the new constructors, and migrate the affected test fixtures in existing test files. Then run:

    clojure -M:test -n grass.runtime.dispatch-test -n grass.runtime.hook-test -n grass.runtime.core-test
    clojure -M:lint

Expect tool dispatch, builtin tools, and hook non-reentry coverage to pass with no new lint violations.

Implement Milestone 3 last. Add `src/grass/runtime/lifecycle/contracts.clj`, wire assertions into `src/grass/runtime.clj`, `src/grass/runtime/state.clj`, and any restore entry points that materialize runtime state. Then run:

    clojure -M:test -n grass.runtime.persistence-test -n grass.runtime.dispatch-test -n grass.runtime.hook-test
    clojure -M:lint
    clojure -M:test

Expect malformed-shape regression tests to fail before this milestone and pass after it, while the full suite stays green.

As each milestone lands, update the `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` sections in this file before stopping.

## Validation and Acceptance

Acceptance is behavior, not just code movement.

After Milestone 1, hook, restore, heartbeat, and scheduler failure events must still produce structured runtime events with shared error fields, while dispatch resolve failures must still raise readable `ExceptionInfo` with enriched failure data. There must still be no new logging dependency in `deps.edn`, and the success-path scheduler events must remain `:heartbeat-loop-started` and `:heartbeat-loop-stopped`.

After Milestone 2, builtin tools from `src/grass/core.clj` must continue to work through the new tool API, hooks must no longer receive a raw runtime handle or `:runtime-snapshot`, and the existing hook non-reentry behavior must still hold after that escape hatch is removed.

After Milestone 3, creating or restoring a runtime with malformed core state must raise readable `ExceptionInfo` data that points at the bad key, while normal `grass.runtime/create-runtime` and restore flows still succeed. The final proof is a green `clojure -M:test` and `clojure -M:lint` run from the repository root.

## Idempotence and Recovery

This plan is designed to be applied incrementally and safely. Each milestone is additive first and should leave the repository passing tests before moving on. If a milestone introduces a regression, revert only the incomplete edits in that milestone and rerun the targeted tests from `Concrete Steps` until the baseline is green again.

Because file-count and line-count lint rules are active, recovery sometimes means moving code rather than deleting behavior. If a modified namespace approaches 400 lines, move helpers into one of the planned `src/grass/runtime/lifecycle/` namespaces instead of growing the file further. If a test namespace approaches 400 lines, rebalance by moving older helper fixtures into `test/grass/runtime/test_support.clj` rather than adding a new top-level entry under `test/grass/runtime`.

The commands in this plan are idempotent. Re-running tests, lint, or callback fixtures does not mutate repository state beyond the runtime workspace data already managed by the existing tests.

## Artifacts and Notes

The current tool callback surface in `src/grass/runtime/lifecycle/dispatch.clj` is broader than it needs to be. At the time this plan was written, `runtime-context` exposed:

    :runtime
    :session
    :call-tool
    :package-create
    :package-test
    :package-load
    :package-read
    :package-search
    :switch-preset
    :runtime-inspect
    :notify
    :enqueue-notification
    :mark-notification

The current hook callback surface in `src/grass/runtime/lifecycle/hooks.clj` is smaller, but it still exposes internal escape hatches:

    :runtime
    :session
    :hook-point
    :runtime-inspect
    :runtime-snapshot
    :notify

The implementation in this plan intentionally keeps the supported user-facing operations while removing unsupported internals from those maps. For hooks specifically, the plan preserves the existing non-reentry contract instead of replacing the raw runtime handle with a new callback-based reentry path.

## Interfaces and Dependencies

Define the following new namespaces and stable entry points.

In `src/grass/runtime/lifecycle/observability.clj`, define:

    (defn throwable-summary
      [throwable boundary]
      ...)

    (defn merge-throwable-summary
      [payload throwable boundary]
      ...)

`throwable-summary` must return a plain map with stable keys for throwable class, message, optional `ex-data`, and the symbolic boundary identifier. `merge-throwable-summary` must merge that summary into an existing payload map without introducing a new logging dependency or forcing every caller to append a new event.

In `src/grass/runtime/lifecycle/contracts.clj`, define:

    (defn assert-runtime-handle!
      [runtime]
      ...)

    (defn assert-runtime-state!
      [state]
      ...)

    (defn runtime-view
      [runtime]
      ...)

These functions must throw `ExceptionInfo` with precise `:kind` values and the offending key path when validation fails. `runtime-view` must return only read-only descriptive data intended for package callbacks.

In `src/grass/runtime/lifecycle/api.clj`, define:

    (defn build-tool-api
      [runtime session]
      ...)

    (defn build-hook-api
      [runtime session hook-point]
      ...)

Both functions must call the contract helpers first, then return maps containing only the supported callback keys described in Milestone 2. `build-hook-api` must preserve the current contract that hook callbacks cannot re-enter tool dispatch through the context object.

Update `src/grass/runtime/lifecycle/dispatch.clj` to depend on `api.clj` and `observability.clj`. Update `src/grass/runtime/lifecycle/hooks.clj` to depend on the same helpers. Update `src/grass/runtime.clj` and `src/grass/runtime/state.clj` only for thin wiring and validation entry points so those files stay under lint limits. Do not change `deps.edn` in this plan unless a later discovery proves structured runtime events are insufficient; if that happens, the `Decision Log` in this plan must be updated before adding any dependency.

Revision note (2026-03-29 16:11Z): created the initial ExecPlan for the remaining runtime follow-up scope so implementation can proceed without referring back to the completed remediation plan. The plan is explicit about the no-logger decision, the callback API narrowing, and the contract-layer approach because those were the remaining open design choices.

Revision note (2026-03-29 16:26Z): refined the plan after review to align with already-tested behavior. The plan now preserves hook non-reentry, preserves dispatch's exception-first failure contract, and limits observability unification to shared failure summaries rather than changing success-path scheduler events.

Revision note (2026-03-29 16:46Z): updated the ExecPlan after implementation to mark all milestones complete, record the scheduler shutdown race and restore heartbeat validation edge case discovered during testing, and capture the final green validation runs (`clojure -M:test`, `clojure -M:lint`) that prove the shipped behavior.

Revision note (2026-03-30 00:38Z): updated the ExecPlan after post-implementation review to capture the legacy missing-heartbeat restore compatibility fix, the new direct async scheduler failure-summary coverage, and the refreshed full validation totals.
