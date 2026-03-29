# Validate and remediate runtime persistence, dispatch, and heartbeat risks

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds.

This document must be maintained in accordance with [.agent/PLANS.md](/Users/mike/projs/main/grass/.agent/PLANS.md).

## Purpose / Big Picture

The runtime currently works for the happy path, but several edge cases make failure handling opaque, persistence fragile, and security boundaries under-documented. After the changes in this plan, a contributor will be able to prove three user-visible improvements: persisted runtime state is read and written with explicit safety constraints, tool and heartbeat failures preserve actionable root-cause context, and restore/scheduling behavior degrades predictably instead of failing in surprising ways.

The work matters because this repository is intentionally executing locally generated Clojure code. That is acceptable for a trusted local demo, but it must be explicit in the documentation, and the runtime state around that execution must be robust enough that a crash, a bad package, or a compile error can be diagnosed and recovered from without manual spelunking.

## Progress

- [x] (2026-03-29 09:20Z) Read `.agent/PLANS.md` and inspected the runtime, persistence, dispatch, heartbeat, scheduler, builtin, and lint modules.
- [x] (2026-03-29 09:38Z) Verified the claimed issues against source and existing tests; identified which items are fully confirmed, partially confirmed, theoretical, or stale.
- [x] (2026-03-29 09:46Z) Captured reproducible evidence for the EDN reader behavior, heartbeat event truncation behavior, heartbeat test coverage, runtime-inspect behavior, and current lint status.
- [x] (2026-03-29 09:58Z) Wrote this initial ExecPlan with prioritized remediation work and concrete validation commands.
- [x] (2026-03-29 10:12Z) Reviewed the ExecPlan itself and corrected four implementation gaps: loader-vs-dispatch error preservation, restore dependency propagation, legacy event-sequence migration, and scheduler thread lifecycle requirements.
- [x] (2026-03-29 15:29Z) Implemented Milestone 1 hardening changes in persistence, dispatch, heartbeat, README, and small cleanup points. Added `:event/seq` tracking plus legacy restore normalization, hardened persisted EDN parsing, preserved loader and dispatch resolve root causes, enriched heartbeat failure payloads, replaced hardcoded builtin package checks, documented the trust boundary, and fixed the runtime-inspect formatting cleanup.
- [x] (2026-03-29 15:29Z) Added Milestone 1 regression coverage for unknown EDN tags, loader resolve failures, dispatch resolve failures, heartbeat event truncation, and legacy event-sequence migration. Re-ran `clojure -M:test` and `clojure -M:lint` successfully.
- [x] (2026-03-29 15:46Z) Implemented Milestone 2 reliability changes. Persistence now writes one atomically replaced `runtime.edn` snapshot and restores from either the new snapshot or the legacy three-file layout. Restore no longer aborts for broken user packages: direct package restore failures become `:restore-failed`, downstream dependents become `:restore-blocked`, registries only include healthy loaded packages, and the degraded states are visible through `package-read`, `package-search`, and `runtime-inspect`.
- [x] (2026-03-29 15:46Z) Added Milestone 2 regression coverage for new snapshot persistence, legacy three-file restore compatibility, degraded restore with a surviving good package, dependency-blocked restore propagation, and the heartbeat/scheduler single-swap helper refactor. Re-ran `clojure -M:test` and `clojure -M:lint` successfully.
- [x] (2026-03-29 15:54Z) Implemented Milestone 3 scheduler and builtin validation improvements. `start-heartbeat-loop!` now uses a per-runtime daemon `ScheduledThreadPoolExecutor` instead of a blocking `future` worker, stop semantics cancel scheduled work and shut down the executor cleanly, and builtin exports are validated eagerly during bootstrap so broken symbols fail at runtime creation rather than first use.
- [x] (2026-03-29 15:54Z) Added Milestone 3 regression coverage for daemon scheduler threads, async scheduler cleanup, and builtin export bootstrap failure. Re-ran `clojure -M:test` and `clojure -M:lint` successfully.

## Surprises & Discoveries

- Observation: `clojure.edn/read-string` does not evaluate `#=` forms, so the original exploit description for issue 1 was too strong.
  Evidence:
    `clojure.edn/read-string "#=(+ 1 2)"` raised `RuntimeException: No dispatch macro for: =`.

- Observation: issue 1 still represents a real hardening gap, but the current classpath does not ship any `data_readers.clj`, so the risk is future-facing or environment-dependent rather than immediately exploitable in this checkout.
  Evidence:
    `rg --files | rg 'data_readers\\.clj[c]?$|data-readers|data_readers'` returned no matches.
    Searching the current classpath JARs for `data_readers.clj` also returned no matches.
    `clojure.edn/read-string {:readers {'boom (fn [x] ... )}} "#boom {:x 1}"` executed the supplied reader function, while `{:readers {}}` rejected the same tag with `No reader function for tag boom`.

- Observation: issue 7 is real, but the normal symptom is silent loss of `:events-appended`, not `subvec` out-of-bounds. When the event ring buffer is already full, `start-index` points past the surviving prefix after truncation, so the returned slice becomes empty even though new events were recorded.
  Evidence:
    With 200 pre-seeded events, running one heartbeat produced:
      `{:before 200, :after 200, :events-appended-types [], :tail-types [:seed :heartbeat-start :heartbeat-finished]}`

- Observation: issue 14 is stale in the current tree. The custom lint rule allows at most 8 direct entries, and both directories now have exactly 8. The lint command passes.
  Evidence:
    `clojure -M:lint` printed:
      `linting took 341ms, errors: 0, warnings: 0`
      `lint:file-length ok (39 namespace files checked)`
      `lint:directory-size ok (14 directories checked)`

- Observation: the scheduler concern is valid, but the implementation does not use `Thread/sleep` in production. It blocks a `future` worker by waiting on `deref` with a timeout in `default-sleep-fn`, which still occupies the same pooled thread for the entire interval.
  Evidence:
    `src/grass/control/scheduler.clj` uses `(future ...)` in `start-heartbeat-loop!` and `(deref stop-signal interval-ms ::timeout)` in `default-sleep-fn`.

- Observation: the new `:event/seq` migration path is sufficient to recover correct `:events-appended` behavior from legacy persisted events with no sequence numbers.
  Evidence:
    `test/grass/control/heartbeat_test.clj` now strips `:event/seq` plus top-level `:event-seq` from persisted files, restores the runtime, runs one heartbeat, and still observes `[:heartbeat-start :heartbeat-finished]` in `:events-appended`.

- Observation: adding the new resolve-regression tests directly to `test/grass/runtime_test.clj` immediately violated the repository's 400-line namespace limit.
  Evidence:
    `clojure -M:lint` initially reported:
      `lint:file-length test/grass/runtime_test.clj has 460 lines; max is 400.`
    Moving those tests into `test/grass/runtime/dispatch_test.clj` restored lint compliance.

- Observation: once Milestone 2 landed, `src/grass/runtime/persistence.clj` also exceeded the 400-line namespace limit, so the restore semantics had to be extracted into their own namespace instead of staying inline beside snapshot I/O.
  Evidence:
    `clojure -M:lint` reported:
      `lint:file-length src/grass/runtime/persistence.clj has 459 lines; max is 400.`
    Moving restore-specific logic into `src/grass/runtime/lifecycle/restore.clj` returned lint to green without weakening the behavior.

- Observation: `Executors/newSingleThreadScheduledExecutor` returns a delegated executor wrapper, not a `ScheduledThreadPoolExecutor`, so calling `setRemoveOnCancelPolicy` required constructing `ScheduledThreadPoolExecutor` directly.
  Evidence:
    The first Milestone 3 test run failed with:
      `ClassCastException: Executors$DelegatedScheduledExecutorService cannot be cast to ScheduledThreadPoolExecutor`
    Switching to `(ScheduledThreadPoolExecutor. 1 thread-factory)` fixed the issue and kept cleanup behavior explicit.

## Decision Log

- Decision: Treat issue 1 as a hardening fix, not as proof of immediate arbitrary code execution in this repository.
  Rationale: The local classpath does not currently provide custom data readers, and `edn/read-string` rejects `#=`. The safer and more precise claim is that explicit `:readers {}` prevents future or environment-specific tagged-literal execution paths.
  Date/Author: 2026-03-29 / Codex

- Decision: Reframe issue 7 from "possible `subvec` out-of-bounds" to "incorrect event delta computation under ring-buffer truncation."
  Rationale: The reproduction in this checkout shows dropped `:events-appended` data, which is a confirmed correctness problem and a better target for tests than a speculative exception path.
  Date/Author: 2026-03-29 / Codex

- Decision: Mark issue 14 as already resolved and keep it out of the implementation scope unless the directory structure grows again.
  Rationale: The repo currently satisfies the custom lint rule, so spending implementation effort here would add churn without improving behavior.
  Date/Author: 2026-03-29 / Codex

- Decision: Keep issue 2 in scope only as documentation work for now.
  Rationale: `load-file` execution is the core mechanism of this runtime. Replacing it with a sandbox is a separate product decision. The actionable improvement in this plan is to document the trust boundary clearly in `README.md`.
  Date/Author: 2026-03-29 / Codex

- Decision: Treat issue 9 as optional cleanup rather than a blocking correctness fix.
  Rationale: The `volatile!` self-reference is awkward and worth removing when touching `create-runtime`, but no reachable call path in the current construction sequence invokes `:persist!` before `vreset!`.
  Date/Author: 2026-03-29 / Codex

- Decision: Solve issue 5 with a single atomically replaced snapshot file instead of making each of the existing three files individually atomic.
  Rationale: temp-file-plus-rename on three separate files still leaves cross-file inconsistency windows. One durable snapshot file can be atomically replaced and directly models the runtime snapshot this code is trying to persist.
  Date/Author: 2026-03-29 / Codex

- Decision: Fix swallowed resolve-time errors in both `grass.runtime.loader` and `grass.runtime.lifecycle.dispatch`, with loader/export resolution treated as the primary user-facing path.
  Rationale: package load and restore fail earlier than tool invocation, so repairing dispatch alone would leave the more common error path opaque.
  Date/Author: 2026-03-29 / Codex

- Decision: Define restore degradation as transitive across the loaded dependency graph.
  Rationale: if package B depends on package A and A cannot be restored, B must not remain `:loaded` or appear healthy in registries.
  Date/Author: 2026-03-29 / Codex

- Decision: Require legacy event migration when introducing `:event/seq`.
  Rationale: without an explicit seeding rule, the first restore after the change would have ambiguous event ordering and flaky `:events-appended` behavior.
  Date/Author: 2026-03-29 / Codex

- Decision: Any scheduler backed by `ScheduledExecutorService` must define shutdown ownership and use daemon-safe threads.
  Rationale: otherwise the refactor can pass functional tests while leaking threads or preventing the CLI/test JVM from exiting.
  Date/Author: 2026-03-29 / Codex

- Decision: Keep the new loader/dispatch root-cause regression tests in `test/grass/runtime/dispatch_test.clj` instead of expanding `test/grass/runtime_test.clj`.
  Rationale: the repository's custom lint rule caps namespace files at 400 lines, and the focused dispatch tests form a coherent sub-area rather than incidental overflow.
  Date/Author: 2026-03-29 / Codex

- Decision: Represent degraded restore state with two explicit statuses, `:restore-failed` and `:restore-blocked`, and include structured `:package/restore-failure` data directly on the package record.
  Rationale: the distinction keeps dependency propagation honest, lets registries exclude unhealthy packages deterministically, and makes `package-read` / `runtime-inspect` directly useful during diagnosis.
  Date/Author: 2026-03-29 / Codex

- Decision: Extract restore semantics into `grass.runtime.lifecycle.restore` while keeping snapshot read/write logic in `grass.runtime.persistence`.
  Rationale: the code now has a clean split between durable-format concerns and restore-state semantics, and that split was necessary to satisfy the repository's namespace-size lint rule without sacrificing readability.
  Date/Author: 2026-03-29 / Codex

- Decision: Keep `run-heartbeat-loop!` as the synchronous helper for deterministic tests and CLI flows, but reimplement only `start-heartbeat-loop!` / `stop-heartbeat-loop!` on top of `ScheduledThreadPoolExecutor`.
  Rationale: this preserves the existing small-step test surface while removing the production concern that idle async heartbeat loops occupy `future` pool threads.
  Date/Author: 2026-03-29 / Codex

- Decision: Validate builtin exports at bootstrap by requiring their vars, enforcing `grass.core` namespace ownership, and checking that the resolved value is callable.
  Rationale: the main risk here is latent refactor breakage in static export metadata. A startup assertion provides a fast failure mode with actionable ex-data and does not require a broader type system refactor.
  Date/Author: 2026-03-29 / Codex

## Outcomes & Retrospective

Research is complete and the remediation scope is now clearer than the original issue list. Confirmed implementation work clusters around persistence hardening, failure transparency, and heartbeat correctness. The most important scope corrections are that issue 14 is already gone, issue 7 needs a better fix than index clamping, and issue 1 should be described precisely so the security documentation stays credible.

All three milestones are now complete and validated. The runtime persists and restores monotonic event sequence numbers, rejects unknown EDN tags in persisted files, preserves root-cause details for both package export resolution and tool dispatch resolution, records richer heartbeat failure payloads, states the trust boundary explicitly in `README.md`, writes one atomically replaced `runtime.edn` snapshot instead of three independently updated files, and now runs async heartbeat scheduling on a runtime-owned daemon `ScheduledThreadPoolExecutor`.

Restore is now predictably degradable instead of all-or-nothing for user packages. A bad package becomes `:restore-failed`, dependents become `:restore-blocked`, healthy packages still load, and the failure metadata is visible through `package-read`, `package-search`, and `runtime-inspect`. Builtin export metadata also fails fast during bootstrap instead of silently drifting until the first tool call. The whole repository is green under both `clojure -M:test` and `clojure -M:lint`.

The original remediation plan is implemented. The only remaining follow-up from the issue list is optional: deciding whether any additional logging beyond the richer in-memory/persisted event stream is worth adding for this demo.

## Context and Orientation

This repository is a minimal Clojure runtime that lets Codex create, test, load, and call package exports. The runtime state lives in an atom stored under the plain Clojure map returned by `grass.runtime/create-runtime` in [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj). Persisted state is handled in [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj). Dynamic package code is loaded from workspace files by [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj). Runtime tool dispatch happens in [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj). Heartbeat orchestration lives in [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj), and the asynchronous heartbeat loop lives in [src/grass/control/scheduler.clj](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj).

In this repository, a "package" is a workspace-owned collection of Clojure source files plus a `package.edn` manifest. A "heartbeat" is one automated Codex turn that reads the runtime state, exposes a preset-scoped tool surface, and records events about what happened. A "builtin package" is the special `grass.core` package assembled from static exports in [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj) and bootstrapped by [src/grass/runtime/builtin.clj](/Users/mike/projs/main/grass/src/grass/runtime/builtin.clj).

The current behavior has strong existing test coverage. `grass.control.heartbeat-test` and `grass.runtime-test` already prove that the main flows work. The goal of this plan is not to redesign the whole runtime. The goal is to make the existing design safer, easier to debug, and less fragile under failure.

The validated issue status is:

- Confirmed and in immediate scope: 2, 3, 4, 5, 6, 7, 8, 12, 16, 17.
- Confirmed but reframed or lower priority: 1, 9, 10, 11, 13, 15.
- Stale in the current tree: 14.

Issue-by-issue interpretation:

- Issue 1: hardening gap confirmed, immediate exploit claim not confirmed in this checkout.
- Issue 2: confirmed; README currently does not state that package `.clj` files run with full local process privileges.
- Issue 3: confirmed cosmetic formatting bug in `runtime-inspect-summary`.
- Issue 4: confirmed in two places; both `loader/resolve-var!` and `dispatch/invoke-tool` currently collapse resolve-time failures into generic unresolved-var errors.
- Issue 5: confirmed by inspection; persistence is a three-write sequence with no cross-file atomicity.
- Issue 6: confirmed by inspection; logically related runtime state changes are often split across separate `swap!` and persist calls.
- Issue 7: confirmed as incorrect event-window reporting when the ring buffer is full.
- Issue 8: confirmed as thread occupancy on the `future` pool, though the implementation uses timed `deref`, not `Thread/sleep`.
- Issue 9: theoretical cleanup target; no reachable failure reproduced.
- Issue 10: confirmed design tradeoff; not required for the first correctness pass.
- Issue 11: confirmed design tradeoff; useful follow-up, but not required to fix the operational bugs.
- Issue 12: confirmed; persistence hardcodes `"grass.core"` instead of using the builtin-name helper.
- Issue 13: confirmed; export metadata uses symbols inside plain data, so refactors can silently break builtins until runtime.
- Issue 14: stale.
- Issue 15: confirmed; there is no runtime logging library, only CLI `println` usage and the in-memory event log.
- Issue 16: confirmed; heartbeat failure events store only a message string.
- Issue 17: confirmed; existing test coverage already asserts whole-runtime restore failure for a bad package.

## Milestone 1: Hardening and diagnostics on the current storage model

This milestone keeps the current runtime behavior intact while fixing the most actionable correctness and transparency problems. After this milestone, a contributor can run the existing tests plus a few new ones and observe safer EDN parsing, a clear README trust-boundary warning, preserved root-cause information when tool namespaces fail to compile, correct heartbeat event deltas under event truncation, and small cleanup fixes such as the `runtime-inspect-summary` indentation and `builtin/reserved-package-name?` usage.

The work in this milestone belongs in `src/grass/runtime/persistence.clj`, `src/grass/runtime/lifecycle/dispatch.clj`, `src/grass/control/heartbeat.clj`, `src/grass/runtime.clj`, `src/grass/runtime/builtin.clj`, and `README.md`, plus new or updated tests under `test/grass/runtime` and `test/grass/control`.

Implementation details for this milestone:

In [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj), replace the raw `edn/read-string` call in `read-edn-file` with an explicit options map. Use `{:readers {} :default <fn>}` so unknown tags fail with a clear `ex-info` that identifies the file path and tag. Do not silently coerce or ignore unknown tags. This is a hardening change and should not alter the current successful restore path for plain EDN data.

Still in persistence, replace both hardcoded `"grass.core"` checks with `builtin/reserved-package-name?`. That requires adding `grass.runtime.builtin` to the namespace requires. This keeps the persistence layer aligned with the single source of truth for reserved package names.

In [src/grass/runtime/loader.clj](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj), replace the `try` / `catch Throwable _ nil` inside `resolve-var!` with a helper that preserves the original throwable. Distinguish two cases: the var does not resolve at all, and namespace loading threw while resolving. The thrown `ex-info` must include the export metadata, the package name when available, and a `:cause-message`. It should keep the original throwable as the cause so a user or test can inspect the stack trace. This loader-side fix is the primary repair for issue 4 because package load and restore hit this path before tool invocation.

In [src/grass/runtime/lifecycle/dispatch.clj](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj), apply the same error-preserving helper shape around `requiring-resolve` for invoked tools. The dispatch path must also preserve the original throwable, tool id, tool name, tool var, and a `:cause-message`, but it is the secondary path after loader/export resolution.

In [src/grass/control/heartbeat.clj](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj), stop deriving `:events-appended` from the vector index captured at heartbeat start. Introduce a monotonic event sequence number in runtime state so each event record carries a durable `:event/seq`, or use an equivalent mechanism that survives ring-buffer truncation. Capture the last seen sequence before the heartbeat starts and return all surviving events whose sequence is greater than that value. This fixes the currently reproducible empty `:events-appended` result when the buffer is already full.

When introducing `:event/seq`, also update restore behavior so legacy persisted events that lack sequence numbers are normalized on load. During restore, assign increasing sequence numbers to historical events in their persisted order and seed the top-level runtime `:event-seq` counter to the maximum assigned value. A restored runtime must therefore produce correct `:events-appended` behavior on the very first heartbeat after upgrade.

Also in heartbeat, enrich `:heartbeat-failed` event payloads so they remain EDN-serializable but include more than `.getMessage`. At minimum include the exception class name, the message, and `ex-data` when present. If a concise stack summary is added, keep it bounded so persistence files do not explode in size.

In [src/grass/runtime.clj](/Users/mike/projs/main/grass/src/grass/runtime.clj), fix the formatting of `runtime-inspect-summary`. This is intentionally trivial and should be kept trivial.

In [README.md](/Users/mike/projs/main/grass/README.md), add a short "Security / Trust Boundary" section near the runtime model. State plainly that package entry files and tests are executed with `load-file` in the local JVM process, without sandboxing, and therefore must be treated as trusted local code. Also mention that persisted runtime files should be treated as trusted local state, even after the EDN hardening change.

The tests for this milestone should add four focused assertions. First, add a persistence test that writes an EDN file with an unknown tag and proves runtime creation fails with the new hardening error. Second, add a loader-facing test that creates a package whose namespace fails during export resolution and proves the thrown exception preserves root-cause data instead of collapsing to a generic unresolved-var error. Third, add a dispatch test that proves invoked tools preserve root-cause data through the dispatch path as well. Fourth, add a heartbeat test that pre-fills the event ring buffer to 200 entries and proves `:events-appended` still includes the heartbeat events after the fix, including immediately after restoring legacy events that originally had no `:event/seq`.

## Milestone 2: Make persistence and restore semantics robust

This milestone changes the durable format. After it lands, a crash between persistence writes will no longer leave `state.edn`, `notifications.edn`, and `events.edn` out of sync, and a broken user package will no longer prevent the whole runtime from booting. A novice should be able to start from an existing workspace, restore it successfully, and observe that unhealthy packages are marked as restore failures rather than taking down the process.

In [src/grass/runtime/persistence.clj](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj), replace the three-file write path with one snapshot file such as `runtime.edn` or `snapshot.edn`. The file should contain the current persisted state, notifications, and recent events in one top-level map. Write to a temp file in the same directory, flush the bytes, and then atomically move it into place with `java.nio.file.Files/move` and `ATOMIC_MOVE` when supported, falling back to `REPLACE_EXISTING` when the filesystem does not support atomic moves. Keep the read path backward-compatible during migration by first checking for the new snapshot file and falling back to the legacy three-file layout if needed.

Do not attempt to preserve cross-file atomicity by simply making each `spit` atomic. That still leaves a window where one file is new and another is old. The acceptance condition for issue 5 is one replaceable durable snapshot file.

For issue 6, introduce a small set of runtime-state helper functions that apply logically related updates in one `swap!` and persist once. The mandatory scope for this plan is every heartbeat path that currently performs separate heartbeat-state mutation plus event append. Other event paths may stay unchanged for now if they are not part of heartbeat lifecycle transitions. Avoid a large generic transaction framework. A handful of explicit helpers such as `record-heartbeat-start!`, `record-heartbeat-finished!`, and `record-heartbeat-failed!` is sufficient and keeps call sites easy to read.

For issue 17, change restore behavior so bad user packages degrade instead of aborting the entire runtime. When `restore-package-record` or `reload-loaded-packages` fails for a user package, capture the failure into that package entry as `:package/status :restore-failed` with structured failure metadata, append a restore-failure event, and continue booting the rest of the runtime. Preserve strict failure for builtin bootstrap errors and for corruption that makes the top-level snapshot unreadable.

This degradation must propagate transitively across the loaded dependency graph. If package B depends on package A and A becomes `:restore-failed`, then B must not remain `:loaded`. Mark such dependents as a non-loaded degraded state such as `:restore-blocked` or fold them into `:restore-failed` with a failure reason that points at the failed dependency. The chosen representation must keep registries honest: only truly restored loaded packages may contribute tools, lenses, or hook handlers. `runtime-inspect` and `package-read` must make both direct failures and dependency-blocked failures visible.

Add tests that prove both migration and degradation behavior. One test should persist a runtime using the new single-file format and restore it. Another should restore from the old three-file layout to prove compatibility. A third should create a workspace with one good package and one deliberately broken package, then prove runtime creation succeeds, the good package remains callable, and the broken package is marked `:restore-failed` with a readable failure reason. A fourth should create a dependency chain where an upstream package fails restore and a downstream package is correctly marked as blocked or failed rather than left `:loaded`.

## Milestone 3: Scheduler occupancy, export validation, and structural follow-ups

This milestone addresses the remaining operational risks that are real but not blocking the first two milestones. After it lands, long-running heartbeat loops will no longer tie up `future` pool threads during idle waits, builtin export breakage will fail fast, and the roadmap for the bigger architecture concerns will be explicit.

In [src/grass/control/scheduler.clj](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj), replace the `future`-plus-blocking-wait model with a scheduler backed by `ScheduledExecutorService`. Use one single-thread scheduled executor per runtime instance or one shared executor with per-runtime tasks. The essential requirement is that the waiting period between heartbeats does not occupy a `future` worker thread.

The scheduler design must also define lifecycle ownership. If executors are per-runtime, `stop-heartbeat-loop!` must cancel the scheduled task and shut down the executor, and any lazily created replacement executor must be recreated on the next `start-heartbeat-loop!`. If a shared executor is used, its threads must be daemon-safe and runtime-owned tasks must still be cancelled cleanly. Preserve the current public API shape of `start-heartbeat-loop!`, `stop-heartbeat-loop!`, and `heartbeat-loop-running?` so the tests and callers do not need a broad rewrite, but it is acceptable to add an internal shutdown helper or a runtime cleanup function if tests need one.

In [src/grass/core.clj](/Users/mike/projs/main/grass/src/grass/core.clj) and [src/grass/runtime/builtin.clj](/Users/mike/projs/main/grass/src/grass/runtime/builtin.clj), add eager builtin export validation. The minimal pragmatic fix is a test and a startup assertion that every builtin export var resolves and has the expected callable shape. That does not solve the deeper "plain data symbol" problem, but it converts refactor breakage into an immediate failure instead of a latent runtime surprise.

For issues 10 and 11, document the intended follow-up rather than forcing a large refactor into the correctness plan. The recommended next step is to introduce a narrow runtime API map or protocol for package callbacks, and to define either a `clojure.spec.alpha` schema or a small constructor/assertion layer for the runtime map. Neither change is required to fix the production bugs in this plan, but the plan should leave the codebase in a state where those refactors are easier.

For issue 15, decide whether a logging library is actually needed or whether structured events plus richer error payloads are sufficient for this demo. If a logger is added, use it only at runtime boundaries such as restore failure, scheduler lifecycle, and heartbeat failure. Do not spray logging through every pure helper. This is optional follow-up work, not a prerequisite for Milestones 1 through 3.

## Plan of Work

Start by modifying the smallest, most testable correctness issues in place. Update persistence EDN parsing and reserved-package-name usage first because those are local changes with straightforward tests. Then fix dispatch error preservation, because that change improves the debugging experience for later milestones too.

Next, refactor heartbeat event accounting and failure serialization together. Both live in the same function, and the test matrix already exists in `grass.control.heartbeat-test`. Once heartbeat has a reliable event delta and richer failure payloads, clean up the formatting bug in `runtime-inspect-summary` and add the README trust-boundary section. At that point Milestone 1 should be fully testable.

Only after Milestone 1 is green should the persistence format change begin. Add the new single-file snapshot writer and backward-compatible reader in parallel, then switch `save-runtime!` to the new path, leaving a fallback reader for legacy workspaces. As part of that migration, normalize legacy events so restored runtimes have seeded `:event-seq` values before the first post-upgrade heartbeat. Once the format is stable, introduce explicit restore-failure package states and dependency-blocked package states, then update `package-read` and `runtime-inspect` so the degraded state is observable.

The scheduler change comes last because it is the most invasive and because its acceptance criteria are operational rather than purely functional. Keep the public API stable, port the tests, add at least one assertion that multiple started runtimes do not each consume a blocked `future`, and add one lifecycle assertion that the chosen executor strategy does not leak live non-daemon threads after the loop is stopped.

## Concrete Steps

Work from the repository root:

    cd /Users/mike/projs/main/grass

Use these commands to reproduce the current validated behavior before making changes:

    clojure -M:lint
    clojure -M:test -n grass.control.heartbeat-test
    clojure -M:test -v grass.runtime-test/runtime-inspect-returns-summary-by-default-and-precise-paths-on-demand
    clojure -M -e "(require 'clojure.edn) (println (try (clojure.edn/read-string \"#=(+ 1 2)\") (catch Throwable t (str (class t) \": \" (.getMessage t)))))"
    clojure -M -e "(require 'clojure.edn) (println (clojure.edn/read-string {:readers {'boom (fn [x] (do (spit \"/tmp/grass-edn-proof2\" (pr-str x)) :ok))}} \"#boom {:x 1}\")) (println (slurp \"/tmp/grass-edn-proof2\")) (println (try (clojure.edn/read-string {:readers {}} \"#boom {:x 1}\") (catch Throwable t (str (class t) \": \" (.getMessage t)))))"
    clojure -Sdeps '{:paths [\"src\" \"resources\" \"test\"]}' -M -e "(require 'grass.control.heartbeat 'grass.runtime 'grass.runtime.state 'grass.runtime.test-support) (let [rt (grass.runtime.test-support/temp-runtime)] (doseq [i (range 200)] (grass.runtime.state/append-event! rt :seed {:i i})) (let [res (grass.control.heartbeat/run-heartbeat! rt {:run-turn (fn [_] {:final-response \"ok\"})})] (println {:before 200 :after (count (:events (grass.runtime/runtime-snapshot rt))) :events-appended-types (mapv :event/type (:events-appended res)) :tail-types (mapv :event/type (take-last 3 (:events (grass.runtime/runtime-snapshot rt))))})))"

The expected current outputs are short and specific:

    linting took ... errors: 0, warnings: 0
    lint:file-length ok (...)
    lint:directory-size ok (...)

    Testing grass.control.heartbeat-test
    Ran 6 tests containing 34 assertions.
    0 failures, 0 errors.

    Testing grass.runtime-test
    Ran 1 tests containing 8 assertions.
    0 failures, 0 errors.

    class java.lang.RuntimeException: No dispatch macro for: =

    :ok
    {:x 1}
    class java.lang.RuntimeException: No reader function for tag boom

    {:before 200, :after 200, :events-appended-types [], :tail-types [:seed :heartbeat-start :heartbeat-finished]}

After each milestone, re-run the smallest relevant target first, then the full suite:

    clojure -M:test -n grass.runtime.persistence-test
    clojure -M:test -n grass.control.heartbeat-test
    clojure -M:test -n grass.control.scheduler-test
    clojure -M:test
    clojure -M:lint

## Validation and Acceptance

Milestone 1 is accepted when the following statements are all true:

Reading a persisted EDN file with an unknown tag fails with a clear hardening error from `read-edn-file`, and plain EDN restore still succeeds.

A tool package whose namespace throws during resolution now surfaces the underlying failure message or cause data to the caller, and the test can prove the original throwable is preserved.

Both the package-load/export-resolution path and the runtime tool-dispatch path satisfy the previous requirement.

When the event buffer is full before a heartbeat starts, the returned `:events-appended` still contains the heartbeat events after the fix.

The previous statement remains true immediately after restoring legacy persisted events that originally lacked `:event/seq`.

`runtime-inspect` still passes its existing behavior test, and the only visible change in `runtime.clj` beyond that is the indentation cleanup.

`README.md` explicitly states that package code is trusted local code executed without sandboxing.

Milestone 2 is accepted when:

The runtime persists and restores from one atomically replaced snapshot file.

The runtime can still read workspaces written by the legacy three-file format.

A broken user package no longer aborts runtime startup; instead it becomes observable as `:restore-failed`, while healthy packages still load and run.

Any loaded package that depends on a failed package is also degraded and does not leak exports into runtime registries.

Milestone 3 is accepted when:

The scheduler no longer spends idle intervals blocking a `future` worker thread.

Builtin export breakage fails fast through a targeted test or startup validation.

Stopping the heartbeat loop also releases or cancels the scheduler resources according to the chosen ownership model, and the test suite can exit cleanly without orphaned non-daemon scheduler threads.

The final `clojure -M:test` and `clojure -M:lint` commands both pass.

## Idempotence and Recovery

All commands in this plan are safe to repeat. The tests create temporary workspaces under the system temp directory. If a migration test leaves behind a temp workspace, it can be deleted manually without affecting the repository.

When implementing the persistence format migration, keep the legacy read path until all tests are green. That makes the change retry-safe: if the new writer is partially implemented, the old fixtures and manual workspaces still restore through the fallback path.

If the scheduler refactor becomes unstable, revert only the scheduler internals while preserving the public API and re-run `grass.control.scheduler-test` before attempting another iteration.

## Artifacts and Notes

Key code locations for the validated issues:

- [src/grass/runtime/persistence.clj:31](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj#L31) reads EDN without explicit reader restrictions.
- [src/grass/runtime/persistence.clj:79](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj#L79) persists via three independent writes.
- [src/grass/runtime/persistence.clj:75](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj#L75) and [src/grass/runtime/persistence.clj:164](/Users/mike/projs/main/grass/src/grass/runtime/persistence.clj#L164) hardcode `"grass.core"`.
- [src/grass/runtime/loader.clj:19](/Users/mike/projs/main/grass/src/grass/runtime/loader.clj#L19) executes package files with `load-file`.
- [src/grass/runtime/lifecycle/dispatch.clj:68](/Users/mike/projs/main/grass/src/grass/runtime/lifecycle/dispatch.clj#L68) swallows resolve-time exceptions today.
- [src/grass/runtime.clj:337](/Users/mike/projs/main/grass/src/grass/runtime.clj#L337) contains the indentation bug.
- [src/grass/control/heartbeat.clj:61](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj#L61) captures the index-based event start point.
- [src/grass/control/heartbeat.clj:119](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj#L119) slices `:events-appended` by index.
- [src/grass/control/heartbeat.clj:140](/Users/mike/projs/main/grass/src/grass/control/heartbeat.clj#L140) records only a message for heartbeat failure events.
- [src/grass/control/scheduler.clj:112](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj#L112) starts the loop in a `future`.
- [src/grass/control/scheduler.clj:10](/Users/mike/projs/main/grass/src/grass/control/scheduler.clj#L10) waits by blocking on timed `deref`.
- [src/grass/core.clj:190](/Users/mike/projs/main/grass/src/grass/core.clj#L190) and [src/grass/core.clj:232](/Users/mike/projs/main/grass/src/grass/core.clj#L232) define builtin exports as plain data with symbol refs.

Existing tests worth extending rather than replacing:

- [test/grass/runtime/persistence_test.clj](/Users/mike/projs/main/grass/test/grass/runtime/persistence_test.clj)
- [test/grass/control/heartbeat_test.clj](/Users/mike/projs/main/grass/test/grass/control/heartbeat_test.clj)
- [test/grass/control/scheduler_test.clj](/Users/mike/projs/main/grass/test/grass/control/scheduler_test.clj)
- [test/grass/runtime_test.clj](/Users/mike/projs/main/grass/test/grass/runtime_test.clj)

## Interfaces and Dependencies

No new third-party dependency is required for Milestones 1 and 2. Use the existing Clojure standard library plus `java.nio.file.Files` for atomic move semantics. If Milestone 3 uses a scheduler, prefer JDK concurrency types over adding another library.

The runtime state should gain a monotonic event sequence source. A minimal shape is:

    {:event-seq 42
     :events [{:event/seq 41 ...}
              {:event/seq 42 ...}]}

`state/append-event!` should become the single constructor for `:event/seq`. During restore of legacy persisted data, historical events that lack `:event/seq` must be assigned increasing sequence numbers in persisted order, and the restored runtime state's top-level `:event-seq` must be set to the maximum assigned value.

The degraded package shape for restore failures should remain compatible with `package-read` and runtime registries by keeping the package map present but marking it unloaded. A minimal shape is:

    {:package/name "pkg.bad"
     :package/status :restore-failed
     :package/restore-failure {:message "..."
                               :kind :grass/unknown-hook-point
                               :phase :reload}}

Dependency-propagated degradation may either reuse `:restore-failed` with a dependency-oriented reason or introduce a second explicit state such as:

    {:package/name "pkg.consumer"
     :package/status :restore-blocked
     :package/restore-failure {:message "Dependency failed during restore"
                               :dependency "pkg.base"
                               :phase :dependency-check}}

The single-file persistence format should be one top-level EDN map. A minimal compatible structure is:

    {:format-version 2
     :state {...}
     :notifications [...]
     :events [...]}

The file replacement mechanism should aim for atomic replacement in the same directory. If the implementation does not fsync the parent directory, describe the result as "atomically replaced on supported filesystems" rather than claiming stronger crash-durability guarantees than the code actually enforces.

Revision note: created this ExecPlan on 2026-03-29 after validating the supplied issue list against the current checkout. The original list was preserved in spirit but corrected where the repo evidence showed a different root cause or that the issue was already resolved. Revised later the same day after plan review to close four specification gaps: loader-vs-dispatch root-cause preservation, transitive restore degradation, legacy event-sequence migration, and scheduler shutdown semantics. Revised again on 2026-03-29 after Milestone 1 implementation to record the shipped behavior, the new regression tests, and the lint-driven split of dispatch-focused tests into their own namespace. Revised again on 2026-03-29 after Milestone 2 implementation to record the new single-file snapshot format, degraded restore semantics, the extraction of restore logic into its own namespace to satisfy lint constraints, and the full green validation run. Revised again on 2026-03-29 after Milestone 3 implementation to record the executor-backed scheduler, builtin bootstrap validation, the direct `ScheduledThreadPoolExecutor` construction detail discovered during testing, and the final green test/lint results.
