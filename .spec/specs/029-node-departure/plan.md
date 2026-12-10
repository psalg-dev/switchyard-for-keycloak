# 029 Orderly node departure: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
The cross-requirement decision is in [decisions.md](../../decisions.md); the feature's last task folds the other into its requirement.

## Spec changes

The maintainer chose process identity without tombstones, then allowed a departure concurrent with an in-flight Keycloak request or node-report request after a bounded best-effort wait.

## Versions

No new dependency.
The extension continues to compile against Keycloak 26.6.4 and run on every supported version; the lifecycle check covers 26.6.4 and 26.8.2.

## Design

### Keycloak lifecycle

In both Keycloak 26.6.4 and 26.8.2, `QuarkusKeycloakApplication` calls `shutdown()` on Quarkus's `ShutdownEvent`, `KeycloakApplication.shutdown()` closes the session factory, and `DefaultKeycloakSessionFactory.close()` closes its provider factories in reverse dependency order.
The non-server import exits through Quarkus after its command runs.
These paths make `SwitchyardEventListenerProviderFactory.close()` the place to attempt departure.
Keycloak closes dependent provider factories before their dependencies, reversing the startup dependency order, but that ordering alone does not prove that HTTP requests or background threads have finished.
Examine the dependencies of Switchyard's factories and Keycloak's request shutdown on both versions, and use that ordering where it helps the bounded shutdown without introducing dependency cycles.
Verify `A-87` with real Keycloak on both versions, for a serving node and an import process.
Keep the last node identity and report in the reporter, so departure does not need to start a Keycloak transaction while its factories close.

T-322 checked `ProviderFactory.dependsOn`, `DefaultKeycloakSessionFactory.close`, `KeycloakApplication.shutdown`, `QuarkusKeycloakApplication` and `KeycloakMain` in both versions.
The factory contract and implementation both put a dependent factory's close before its dependencies' closes; the application closes the session factory from the Quarkus shutdown event, and non-server commands request Quarkus shutdown after running.
Neither establishes when the last HTTP request or the extension's own threads finish.
The existing listener factory depends on the server configuration, cluster and JPA providers, not the timer.
In both versions the standard `BasicTimerProviderFactory` declares no dependencies, so adding `TimerProvider` to the listener's dependencies introduces no cycle with that factory; it keeps the timer available while the listener closes, not the reverse.
The timer exposes `cancelTask`; on 26.6 it runs in import mode, whereas on 26.8 the standard timer is absent in non-server mode and scheduling is ignored.
Cancelling a timer prevents future ticks but does not itself wait for a running reporter or relay.
`NodeDepartureIT` confirms `A-87` on both versions: it stops and restarts each serving node, and runs an independent import JVM alongside each serving node while Switchyard sleeps.
The imports report without a cache cluster, depart before exit and send no batches; the serving nodes remain, and the proxy accepts the direct route after recording resumes.

### Common contract

Add a boolean departure marker to `NodeReport` in `switchyard-common`, false for an ordinary report and true for a departure.
No compatibility with an older Switchyard component is needed: all components run the same version during a migration window (`C-2`, user input).
Use the process UUID already in `DirectSendCounts.incarnation`; a departure without it is invalid.
The existing node-report endpoint, shared secret, size limit and version handling stay in use.
The marker is internal to the extension and proxy; no Keycloak or Quarkus dependency enters `switchyard-common` (`C-1`).

### Extension

`NodeReporter` keeps the last built report, including its node name.
On orderly close, stop accepting triggers, cancel queued ordinary reports and give a running report and Switchyard's background work a short bounded opportunity to finish.
Use Keycloak's own shutdown and verified factory dependency order as the best effort for requests; do not make departure depend on proof that every request has ended.
Wait at most one second for Switchyard's own work, then attempt the departure with the existing five-second HTTP timeout even if work remains; the departure may run concurrently with a report already in flight.
Build the departure from the cached report and current direct-send counts, without reading Keycloak providers during close.
Coordinate publication of the cached identity with shutdown: if no identity is available at close, an unfinished first report must not subsequently start a send that the departure could not name.
Stop the outbox relay before the departure and include its worker in the same one-second wait, without changing its delivery semantics.

There is no tombstone, and an earlier report can reach the proxy after the departure and temporarily reappear.

### Proxy

`ManagementRoutes` validates the marked report and passes it to `NodeReports` on the existing authenticated `POST /q/switchyard/nodes`; a valid departure answers `204`, including when the report is already absent or belongs to a different process.
An invalid departure answers `400`, and the existing authentication answers `401` before changing anything.
`NodeReports` atomically compares the cluster, node name and process UUID with the current report and removes only a match.
It incorporates the final counts by the existing sequence and checkpoint rules before removing the matching report; a duplicate or mismatched departure must not change another process's report or count the same attempts twice.
The accumulated totals and their bounded checkpoints remain as `R-STA-34` defines them.

The existing direct-route check has a gap: `RouteCheck` checks stored reports but not members that a live cache view or the shared database names and that have no report.
Extend `RouteCheck` and its call in `ManagementRoutes` to refuse `direct` and name these missing members, using `NodeReports.summary()`.
This restores `R-PRX-110` and keeps a departure from making an expected member disappear from that safety check.
The cutover already uses the summaries; the other checks keep their existing rules.

## Decisions

- **D-309** Send a marked final node report on the existing authenticated endpoint, and remove only a report with the same process UUID.
  Why: the report already carries the process incarnation and final direct-send counts, and the endpoint already has the needed authentication and limits.
  Alternatives rejected: a separate endpoint and contract; deleting by node name alone, which could remove a replacement's report.
  Revisit: if the node-report contract or mixed-version support changes.
- **D-310** Give in-flight work a bounded best-effort chance to finish, then attempt departure even if it is still running, without tombstones.
  Why: the reports already describe node status periodically rather than transactionally, and the maintainer accepts a brief discrepancy rather than blocking shutdown.
  Alternatives rejected: indefinite waiting; an immediate departure without a chance to finish; tombstones and persistent ordering for arbitrarily late messages.
  Revisit: if a deployment observes delayed reports after departure or needs a stronger guarantee.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-CAP-19`, `A-87` | A real-Keycloak end-to-end test stops a serving process and runs an import process alongside a serving node; it checks prompt departure on both supported versions. |
| `R-CAP-19`, `R-CAP-21` | `NodeReporterTest` and the relay's shutdown test: a report or worker that finishes within the grace period finishes before departure; a blocked one does not prevent the bounded departure, no new trigger is accepted, and an unfinished first report cannot send without a cached identity at close. |
| `R-CAP-20`, `R-STA-34` | `NodeReportsTest`: matching and mismatched incarnations, absent and duplicate departures, final direct-send totals, and an expected member still named by a live view. |
| `R-CAP-20`, `R-PRX-110` | `RouteRoutesTest`: a ready cluster with a peer-reachable reporter and a missing view member refuses `direct` until that member reports or leaves the view; a departed independent import does not hold it back. |
| `R-CAP-22`, `R-CAP-15` | `NodeReportsTest`: lost departure retains the silent-node and removal behavior; the endpoint rejects missing or wrong secrets and malformed departures. |
| `R-SBX-29` | `dev/ci.sh kubernetes`: the example's import job completes, and the existing smoke test chooses `direct` and returns to `proxy` without waiting for a silent import report. |

Run the focused unit and end-to-end tests first, then the required phase checks and `dev/ci.sh kubernetes`.
The lifecycle test must check actual process exit and proxy status, not merely invoke the factory's `close()` in isolation.

## Documents to update

Update the architecture guide's node-report flow and Keycloak internals table, the operations guide's node-status and refusal guidance, the reference for the node-report contract, and the next release notes.
Review the threat model for the changed authenticated management message and update it if the trust path or mitigation changes.
The feature's last task folds the requirements and their decisions into the capture capability and reviews the routing, status and test capability mappings, the roadmap and the other living documents.

## Risks

- A departure can remove a report while work is still in flight; it is a status signal, not proof that the work has finished.
- An earlier report can arrive after a departure and temporarily reintroduce a stale report; the existing silent-node and removal rules remain the fallback.
- A lost departure leaves the existing delay; a departure for an older process must not remove a replacement's report.
- The direct-route correction may newly refuse deployments with a missing expected node; this is the safety behavior already required by `R-PRX-110`.
