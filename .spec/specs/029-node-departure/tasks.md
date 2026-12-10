# 029 Orderly node departure: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and its focused checks pass.
At the end of the phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
A task that changes only Markdown passes `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
The coordinator then ticks the box, updates the handover and commits with a first line `029 T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
The Keycloak lifecycle and extension tasks run in the main loop.

## Handover

T-322 is done: Keycloak closes factories before their dependencies on both supported versions, but that does not prove that requests or Switchyard's workers have finished.
The standard timer has no dependencies; 26.8 disables it in import mode.
T-323 adds the departure marker to node reports and verifies ordinary and departing reports round-trip with the process counts.
T-324 removes matching departures while retaining final counts, and refuses a direct route for expected members without reports.
T-325 stops the reporter and relay with one shared grace period, then attempts a departure from the cached report.
T-326 verifies serving and import process departures on both supported versions and the Kubernetes smoke test.
The full verify passed in 9m02s, above the 7m30s budget.
T-327 records the maintainer's acceptance.
T-328 folds the requirements and verification into the capability files and freezes the feature.
The Kubernetes PR run exposed an import process's stale node report.
The maintainer accepted a bounded best-effort shutdown and the possibility that a report arrives after departure.

## Phase A: departure

- [x] **T-322 Keycloak's shutdown ordering is understood.**
  Research request shutdown and provider factory dependencies on Keycloak 26.6.4 and 26.8.2, including the import path and Switchyard's timer and outbox worker.
  Record what the ordering does and does not guarantee in the plan (`A-87`, `R-CAP-21`).
  Done when: the plan names the source and lifecycle for both versions, and any proposed factory dependency is checked for cycles; a fact that contradicts the plan is reported before implementation.
  The real-process verification of `A-87` follows in T-326.

- [x] **T-323 The node report carries an orderly departure.**
  Add the departure marker to `NodeReport`, with the existing process UUID and direct-send counts (`R-CAP-19`, `R-CAP-20`, `D-309`).
  Done when: `WireContractTest` covers ordinary reports and departure round trips, and the common module's focused checks pass.
  Prerequisites: T-322.

- [x] **T-324 The proxy removes only the departing process.**
  Validate the authenticated departure on the existing endpoint, atomically remove a matching incarnation, retain the observed direct totals, and refuse a direct route when a reported view or shared database names a member without a report (`R-CAP-15`, `R-CAP-20`, `R-CAP-22`, `R-PRX-110`, `R-STA-34`).
  Update the reference, the operations guide, the threat model if its mitigation changes, and the coming release notes with the behavior operators notice.
  Done when: `NodeReportsTest` covers valid, duplicate, mismatched and unauthenticated departures, final counts and the missing-departure fallback, and `RouteRoutesTest` covers an expected missing member; focused proxy and documentation checks pass.
  Prerequisites: T-323.

- [x] **T-325 The extension announces an orderly departure.**
  Cache the report and identity, stop new work, give the reporter and relay a shared bounded grace period, then send the marked report even if work is still in flight; use the verified lifecycle ordering and preserve the silent fallback (`R-CAP-19`, `R-CAP-21`, `D-309`, `D-310`).
  Update the architecture guide and the coming release notes in the same commit.
  Done when: `NodeReporterTest` and the relay's shutdown test cover the grace period, a blocked report or relay, bounded departure, closing before the first identity is available, and no new sends after close; focused extension and documentation checks pass.
  Prerequisites: T-322, T-323, T-324.

- [x] **T-326 Real Keycloak and the Kubernetes example show departure.**
  Test a serving node's orderly stop and a separate import process alongside a serving node on both supported Keycloak versions; verify the proxy removes only the departing process and the import does not hold a direct-route choice back (`A-87`, `R-CAP-19`, `R-CAP-20`, `R-SBX-29`).
  Run the existing Kubernetes example smoke test, the phase's full verify and its documented checks.
  Done when: the real-process tests and `dev/ci.sh kubernetes` pass, `A-87` records the evidence, `./mvnw -B verify` passes with its runtime reported, and a runtime over the testing budget is raised with the maintainer.
  Prerequisites: T-325.

- [x] **T-327 The maintainer accepts the feature.**
  The maintainer tries the result and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [x] **T-328 Fold into the capability files.**
  Move the new and restated requirements into the capture capability and the single-requirement decision into its why; review the other capability mappings and living documents as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: the documentation checks and `CheckIds.java` pass, every requirement is in a capability file, and the spec, plan and tasks are frozen.
  Prerequisites: all other tasks.
