# 026 Durable replication: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the investigations first, then Part A, the failure outbox, in the extension, the proxy and end to end, then Part B, direct sending, in the same order, the status, dashboard and example revision, and the documents last.
Part A works and is tested before Part B starts, so Part B builds on a relay that already runs.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes `dev/ci.sh lint docs` and `CheckIds.java` instead.
For Phase G, the maintainer accepts focused tests for each task and one full verify at the end of the phase, with its runtime reported.
The coordinator then ticks the box, updates the handover, and commits with a first line `026 T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
The tests use the default environment of verify, `BLUE` on 26.6 and `GREEN` on 26.8: `GREEN` covers the outbox and `BLUE` the log without one, in the same run, and a test that needs the proxy unreachable pauses its container, as `CaptureIT` does, rather than stopping it; only a case that a pause can't produce, such as a refused connection, uses a Toxiproxy relay, as `startWithRelayToGreen` does.
A change that operators notice adds its line to the release notes of 0.4.0 in the same commit.
The investigations and the extension's tasks depend on Keycloak's internals and run in the main loop; the proxy's tasks go to Sonnet sub-agents, T-299 and T-300 in parallel, and the coordinator reviews and commits each, with a review by the rubber-duck agent for T-292, T-293 and T-306, whose locking and ordering are the riskiest of the feature.

## Handover

T-289 to T-301, T-312 and T-313 are done: the plan's investigations give the results, the owner key hashes an ID that doesn't fit 64 characters, the outbox seam with its purges and options is in place, the capture path writes entries, and the relay sends them; `JpaOutboxTest` runs on H2, whose `SKIP LOCKED` behaves as PostgreSQL's for the claim, and `OutboxIT` shows `NoOutbox` on a `BLUE` of 26.6.
The relay sends a batch as the user's current state, then the terminal items in the order of their captures, then the sessions' current state; it leaves out a terminal item that needs a user removed since, lets a session wait while another node holds its user's entry, and bounds the whole exchange, body included, by the send timeout.
A user's entry that is due first takes its sessions' entries along, so plan step 1 of the relay now says so, as `R-SPI-74` requires.
The rubber-duck reviews of T-292 and T-293 left one gap, which the maintainer accepted as `L-46`: a `USER_LOGOUT` that the outbox delays also ends the sessions the user started since; the operations guide states it with the docs task.
`ApplyResource` answers `409` `apply_retry` for a model exception other than a duplicate, which the proxy's deliverer already retries, as it retries every status but `204` and `422`.
The administrator's outbox calls answer from a sub-resource of the resync endpoint; `GET` groups the entries into `pending` and `deadLetters` with `truncated`, `requeue` and `DELETE` take repeated `id` parameters or `all=true`, and Keycloak 26.6 answers `409` `no_outbox`; the reference lists them, and `dev/outbox.sh` logs in with `admin-cli` and needs the sandbox's admin URLs, so the Compose example doesn't link it.
`ResyncRequest` has the flag `outbox`; only the proxy's call honours it, writes a snapshot entry per user and per session form, as a resync sends both, and answers `202` with the outcome `outbox`; on 26.6 the call sends as before.
The capture report reads `outbox` from the cluster's database on each call, absent on 26.6; the relay still reads the summary every ten seconds, also while the node sleeps, for the gauges of `R-MET-27`.
The outbox gauges are registered at start and show `0` on 26.6, as `MetricsIT` requires the same metrics on both clusters; the relay's span `switchyard relay` starts a trace of its own and links to up to ten traces of its entries; the operations guide's span table gains it with the docs task.
`CaptureSwitchTest` covers the capture record, route default, capture report and post-commit route changes.
A dropped batch, given up or failed to spill, still logs its resync request, and `ParkedKeyResync` asks the source cluster for outbox entries of its users and sessions, without its tokens and events, from a queue in memory with the parked keys' retry and metric; a restart of the proxy loses that queue, and the log line stays the fallback.
`DeliveryTest` covers both causes, as there is no `DelivererTest`.
`CutoverCheck` refuses a cutover with `OUTBOX_NOT_EMPTY` per cluster whose latest report counts an entry, a forced one too, and the closing step waits with the same code; it keeps using the last reported count if a later read fails, while a cluster with no report yet or on 26.6 has no outbox count; `CaptureMonitor` hands its reports to `CutoverRun` at start, as routing may not import ingestion; the status shows `targets.<cluster>.capture.outbox`.
`AdviceTest`, `CutoverTest` and `StatusTest` cover it, as there is no `CutoverCheckTest` or `StatusResponseTest`.
The preflight check's `OUTBOX` is `OK` with a detail per cluster whose Keycloak version is known, 26.7 and later writing entries, so the status page leaves it out.
`OutboxIT` shows the outbox end to end, with three deviations from T-301's text.
The proxy never answers `422` on the proxy's route, so the IT dead-letters an entry whose payload it damages in the database, the relay's path for an unreadable entry; the unit tests keep the `422`.
No `CloneIT` exists, and a clone of `BLUE` on 26.6 has no outbox table, so the IT writes an entry of `BLUE`'s kind into `GREEN`'s database and restarts `GREEN` on it with `SwitchyardEnvironment.restartGreen()`.
`A-86` stays verified by T-290's spike by hand, as an image of `GREEN` with the shared signals feature costs the verify too much; the plan's mapping names `OutboxIT` for it.
Each login leaves two entries of its session, the login's and the token's that waits behind it, so the IT counts entries by entity.
A pause of the proxy that a node report waits out makes the node's clock look behind until its next report, up to a minute; one report now warns, and two reports at least 5 seconds apart confirm the difference, so `OutboxIT` no longer waits for the clocks to agree.
Older ITs assumed a `BLUE` that only logs a batch it can't send, which fails the upgrade paths from 26.7: `GuardIT` finds the guard's outbox line on 26.7 and later and waits for the session on `GREEN`, `ResyncIT`'s test of the logged resync request runs only on 26.6, and `awaitDelivered` waits for empty database outboxes, not the proxy's last observed count.
T-313 makes the entry check refresh both capture reports through `CaptureMonitor`, refreshes them on the closing-step ticker through `CutoverRun`, falls back to the last observed counts, and confirms a clock difference only from two reports received at least 5 seconds apart.
The full verify after T-313 passes in 8:24, above the budget of 7:30; `OutboxIT` takes 2:20.
T-302 adds `proxy` and `direct` to the capture record and node report, the authenticated peer capture-report probe, and the `peer-url` and `direct-apply-window` options; route changes trigger a peer check even while a node sleeps, and recording nodes check again at each report.
The focused T-302 tests pass, and `./mvnw -B verify` passes in 6:35, with 117 end-to-end tests.
T-303 sends direct batches and resyncs to the peer's apply endpoint with `Switchyard-Apply-By`, never falls back to the proxy, and delays outbox retries without an answer until after the apply fence margin; the relay waits on the route's destination readiness.
The SPI tests pass, `dev/ci.sh lint` passes, and `./mvnw -B verify` passes in 7:19, with 117 end-to-end tests.
T-304 persists the operator's `proxy` or `direct` choice, refuses `direct` unless both clusters are ready and every node reports peer reachability, pushes the route with capture updates, and shows the chosen and per-node routes in status.
The sandbox configures its peer URLs, and `SandboxIT` uses `dev/route.sh` to choose both routes; the focused tests and lint pass, and the full verify passes in 7:27, within the 7:30 budget.
T-305 reports the estimated difference between clocks in both clusters on the direct route, refuses it above half the smallest reported apply window, and refuses when a live node does not report its window; the focused tests, documentation lint and ID check pass, and the full verify passes in 7:51, 21 seconds over the 7:30 runtime budget.
T-306 hands a direct-route drain over to `proxy`, waits for reachable capture records, every node report and empty outboxes, serializes capture exchanges so an older write cannot undo the handover, and restores the chosen route when the drain ends; the focused tests and lint pass, and the full verify passes with 619 proxy tests and 117 end-to-end tests in 7:49, 19 seconds over the 7:30 runtime budget.
T-307 proves direct sending end to end: sessions replicate while the proxy route is bypassed, a paused peer receives queued entries when it resumes, and drain plus rollback restore direct routing; its focused rerun passes, and full verify passes with 619 proxy tests and 119 end-to-end tests in 8:12, 42 seconds over the 7:30 runtime budget.
The status, dashboard and example peer configuration plan and tasks are approved.
T-314 adds each node's peer configuration to its report and authenticated status, independently of reachability; the direct route refuses an unconfigured peer.
The focused tests and lint and docs checks pass.
T-315 counts direct attempts independently of metrics and sends sequenced process snapshots in node reports; the focused tests, including `MetricsIT` on both clusters, and lint and docs checks pass.
T-316 accumulates the observed direct attempts per source cluster in the proxy and shows the totals and their completeness in the authenticated status JSON; the focused tests and lint and docs checks pass.
T-317 shows the chosen route, each cluster's node routes and peer states, outbox counts and oldest age and the observed direct totals with their caveats on the status page, and adds `OUTBOX_PENDING` (`ATTENTION`) and `OUTBOX_DEAD_LETTERS` (`PROBLEM`) to the verdict, evaluated before the readiness returns from the last counts a cluster reported.
The status JSON's `capture.outboxState` tells `REPORTED`, `STALE`, `UNAVAILABLE` and `UNSUPPORTED`, and keeps the last counts while a cluster does not answer; `StatusOutboxStaleTest` runs in an application of its own because the proxy keeps a stopped cluster's last report.
The focused proxy tests, `spotless`, lint and docs checks and the ID check pass.
T-318 adds the oldest pending timestamp to the existing grouped outbox summary and exposes its age as a separate cluster-scoped gauge; the focused tests, including `MetricsIT` on both clusters, and lint and docs checks pass.
T-319 adds a dashboard row and two example alerts for both clusters' outboxes and direct sends, takes the maximum of the cluster-wide counts and ages and the sum of the rates, and keeps absent series absent; `dev/promtool.sh` runs the `promtool` fixtures, `MetricsIT` checks the queries against real scrapes, and the dashboard was inspected in Grafana with both clusters and with one cluster's scrape missing.
The `promtool` and `MetricsIT` runs and the lint and docs checks pass.
T-320 configures trusted peer URLs in both examples, and their shared smoke test checks each cluster's live peer and route reports before restoring the proxy route; the focused fixtures, lint, docs, Compose and Kubernetes checks pass.
The Phase G full verify passes in 7:57, 27 seconds over the 7:30 runtime budget.
The maintainer accepted the feature for T-310.
T-308 states `CA-26` and `CA-27` in the constitution, adds `L-45`, `L-47`, `L-48` and `L-49`, since `L-46` was taken, narrows `L-4` to the drain and the proxy route, adds the calls between the clusters to `L-15` and the outbox to `L-31`, adds `KF-18` and the threat model's `TM-25`; lint, docs and the ID check pass.
T-309 describes the routes, the outbox and its dead letters in the operations guide, with one diagram per route, the outbox relay, the direct route's fence and `OutboxEntryEntity` in the architecture guide, the outbox and route log lines and the fresh outbox counts of `R-SPI-93` in the reference, and the direct route and the proxy restart in the PRFAQ; the sandbox guide's two new walkthroughs ran as written on a fresh sandbox, which showed that on the direct route `OUTBOX_NOT_EMPTY` answers only after the handover's 10 seconds; lint, docs and the ID check pass.
T-310 is done, as the maintainer accepted the feature and its prerequisites are done.
After the acceptance, the maintainer asked how the switch to the direct route treats batches in the proxy's queue, which could arrive after a newer direct send; T-321 adds `R-PRX-114` for it and is done: the proxy delivers before answering while the nodes switch between the routes, and a choice of `direct` waits for empty queues and the nodes' reports.
T-311 folded the requirements into the capability files and froze the feature; nothing is next.

## Phase A: investigations

- [x] **T-289 The extension reaches Keycloak's outbox table.**
  A stub of `OutboxEntryEntity` in `switchyard-spi/src/stub/java`, and a spike that inserts, claims with `UPGRADE_SKIPLOCKED`, updates and deletes a row from the guard's transaction and from a timer task, on `GREEN` with PostgreSQL; the longest session ID of 26.6 to 26.8 is measured against `OWNER_ID` (investigations 1 and 4).
  Done when: the plan's investigation notes give the result per version, and whether session IDs need hashing.

- [x] **T-290 Keycloak's drainer and the lock order.**
  An IT with the shared signals feature on shows that Keycloak's drainer and cleanup leave rows of the extension's kind alone (`A-86`); a test with two nodes shows that a relay holding an entry and waiting for the entity's lock, and a capture holding the lock and inserting an entry, do not deadlock (investigations 2 and 3).
  Done when: the notes give both results; `A-86` says "Verified by" the IT.
  Prerequisites: T-289.

## Phase B: Part A in the extension

- [x] **T-291 The outbox seam and its options.**
  `Outbox`, `JpaOutbox` with the row of the plan, `NoOutbox` chosen by the class's presence, the purges at `SLEEPING` and at start, the kind per cluster, and the options `outbox-send-timeout` and `outbox-max-retry-time` (`R-SPI-84` to `R-SPI-87`, part of `R-CFG-17`, `D-301`).
  Done when: `JpaOutboxTest` covers each method on an H2 or PostgreSQL database; `OutboxesTest` shows `NoOutbox` chosen when the entity's class is missing; T-301 shows it on `BLUE`.
  Prerequisites: T-290.

- [x] **T-292 The capture path writes entries.**
  `CaptureContext.guardAndSend` checks the pending owners of the batch and of its sessions' users, and writes entries in the guard's transaction on a failed, timed-out or rejected send, on a lock not taken, and on a pending owner; `Dispatcher` logs only when the write fails or `NoOutbox` is used (`R-SPI-72`, `R-SPI-76`, `R-SPI-12` restated).
  Done when: the plan's `CaptureContextTest` cases pass; a rubber-duck review finds no ordering gap.
  Prerequisites: T-291.

- [x] **T-293 The outbox relay.**
  `OutboxRelay` on a timer: claims one entity's entries without waiting, takes the guard's lock, reads the current state, a missing entity as a removal or a sign-out, adds the terminal items, sends to the proxy, and deletes, retries with backoff or dead-letters; readiness of the proxy; dead-letter time and `422` (`R-SPI-73` to `R-SPI-75`, `R-SPI-77` to `R-SPI-83`, `D-302`, `D-303`).
  Done when: `OutboxRelayTest` and `OutboxTimingTest` pass; a rubber-duck review finds no ordering gap.
  Prerequisites: T-292.

- [x] **T-294 A model exception is retried.**
  `ApplyResource` answers `409` `apply_retry` for a `ModelException` other than a `ModelDuplicateException` (`R-APL-32`).
  Done when: `ApplyResourceTest` covers both; the reference lists `409`.
  Prerequisites: none.

- [x] **T-295 The administrator's calls.**
  `OutboxResource` with list, requeue and remove, the role of the resync endpoint, and no call that creates an entry (`R-APL-33`); `dev/outbox.sh` calls them in the sandbox with its admin login, and the sandbox guide lists it (part of `R-SBX-28`).
  Done when: `OutboxResourceTest` passes; `dev/ci.sh lint` passes, and the script lists, requeues and removes an entry in the sandbox.
  Prerequisites: T-291.

- [x] **T-296 A resync into the outbox.**
  `ResyncResource.handle` takes `"outbox": true` and writes entries on 26.7 and later (`R-RSY-11`).
  Done when: `ResyncResourceTest` covers both versions' answers.
  Prerequisites: T-291.

- [x] **T-297 The outbox in the capture report, the metrics and the traces.**
  The capture report's `outbox` counts, read at most every ten seconds; the gauges and counters of `R-MET-27`; the relay's span links (`R-TRC-9`).
  Done when: `SwitchyardMetricsTest` covers the meters; `CaptureSwitchTest` covers the report.
  Prerequisites: T-293.

## Phase C: Part A in the proxy

- [x] **T-298 A dropped batch goes to the outbox.**
  `Deliverer.expire` and a failed spill write pass the batch's user and session keys to `ParkedKeyResync` with `"outbox": true`, and still log the batch (`R-DLV-20`, `R-PRX-109`).
  Done when: `DelivererTest` covers both causes.
  Prerequisites: T-296.

- [x] **T-299 The cutover waits for empty outboxes.**
  `CutoverCheck` refuses the cutover and the closing step with `OUTBOX_NOT_EMPTY`, naming the cluster, the counts and the calls; `StatusResponse` shows the counts (part of `R-PRX-112` and `R-STA-28`).
  Done when: `CutoverCheckTest` and `StatusResponseTest` pass; the reference lists the code.
  Prerequisites: T-297.

- [x] **T-300 The preflight check reports the outbox.**
  `Preflight` reports per cluster whether it writes entries or only logs, by its Keycloak version (part of `R-PRE-18`).
  Done when: `PreflightTest` covers 26.6 and 26.8.
  Prerequisites: T-297.

## Phase D: Part A end to end

- [x] **T-301 The outbox end to end.**
  `OutboxIT`: the proxy paused, a login on `GREEN` leaves entries and one on `BLUE` only a log; the proxy unpaused, the session works on the other cluster; a `422` dead-letters, a later change still goes through, the administrator requeues and removes; `SLEEPING` purges; the span links.
  `CloneIT` gains a clone taken while recording, which purges the other kind at start.
  Done when: the ITs pass, and `dev/ci.sh upgrade-paths` stays green.
  Prerequisites: T-293 to T-300.

- [x] **T-312 The capture report counts the current outbox.**
  `GET .../switchyard/capture` counts the cluster's outbox in the database at each call and answers `503` when the count fails (`R-SPI-93`, `D-306`); `CaptureSwitch` no longer keeps the relay's counts, which the relay still reads every ten seconds for the gauges of `R-MET-27`.
  Done when: `ApplyResourceTest` covers fresh counts on each call and a count failure; the endpoint maps that failure to `503`.
  Prerequisites: T-301.

- [x] **T-313 The cutover counts the outbox at its check, and a clock difference needs two reports.**
  `ManagementRoutes` refreshes both reports through `CaptureMonitor` before `Preflight` and `CutoverCheck`; `CutoverRun` refreshes them while the closing step waits, falling back to the last observed reports (`R-PRX-113`); `NodeReports` and `Preflight` refuse with `CLOCK_DIFFERS` only for two reports in a row received at least 5 seconds apart, and warn otherwise (`R-PRE-17` restated, `D-307`); `SharedEnvironment.awaitDelivered` no longer waits for the proxy's counts, and `OutboxIT` no longer waits for the clocks to agree.
  Done when: `CutoverTest` and `PreflightTest` cover it; `OutboxIT` and `SamlIT` pass, the latter on the upgrade pairs from 26.7.5 and 26.8.0.
  Prerequisites: T-312.

## Phase E: Part B in the extension

- [x] **T-302 The route and the reach of the other cluster.**
  `CaptureRecord.route`, `CaptureSwitch` applying it, `PeerProbe` on the capture report, the node report's `route`, `peerReachable`, `peerCheckedAt` and clock, and the options `peer-url` and `direct-apply-window` (`R-SPI-92`, the rest of `R-CFG-17`, `D-304`, `D-305`).
  Done when: `CaptureSwitchTest` and `PeerProbeTest` pass.
  Prerequisites: T-301.

- [x] **T-303 Direct sending.**
  `Dispatcher` sends to the other cluster's apply endpoint on the route `direct`, with `Switchyard-Apply-By`; a failure without an answer sets the next attempt after the `Apply-By` plus the margin; a failure never goes to the proxy; the relay sends to the route's destination, the other cluster ready by its capture report (`R-SPI-88` to `R-SPI-91`).
  Done when: `DispatcherTest` and the direct cases of `OutboxRelayTest` pass, against a fake endpoint, with each answer on both routes: `204` and `202`, `422`, `409` `apply_retry`, a `5xx`, the fence's refusal past `Apply-By`, an answer held past the dispatch timeout and a refused connection.
  Prerequisites: T-302.

## Phase F: Part B in the proxy and end to end

- [x] **T-304 The operator chooses the route.**
  `POST /q/switchyard/route`, kept in the state file, written to both capture records, refused with `ROUTE_NOT_READY` and the nodes; the status shows the chosen route and each node's (`R-PRX-110`, the rest of `R-STA-28`); `dev/route.sh` chooses it in the sandbox, and the sandbox guide lists it (part of `R-SBX-28`).
  Done when: `RouteRoutesTest` and `StatusResponseTest` pass; the reference lists the endpoint and the code; `dev/ci.sh lint` passes, and the script chooses both routes in the sandbox.
  Prerequisites: T-302.

- [x] **T-305 The clock difference in the preflight check.**
  `Preflight` reports the largest clock difference between the nodes of both clusters, failing above half the smallest reported apply window or when a live node does not report its window, when the route is `direct` (the rest of `R-PRE-18`).
  Done when: `PreflightTest` covers the route threshold, smallest window and missing window; the focused tests, lint, docs lint and `CheckIds.java` pass, and `./mvnw -B verify` passes.
  Prerequisites: T-302.

- [x] **T-306 The handover in the drain.**
  `CutoverRun`'s entry step writes `proxy` to both capture records and waits for the node reports and the empty outboxes within its bound, refusing with the nodes and entries it waited for; the closing step writes the chosen route back; `CutoverCheck` adds `ROUTE_NOT_PROXY` (`R-PRX-111`, the rest of `R-PRX-112`).
  Done when: `CutoverCheckTest` and `CutoverRunTest` pass; a rubber-duck review finds no gap in the hold.
  Prerequisites: T-304.

- [x] **T-307 Direct sending end to end.**
  `DirectRouteIT`: the route chosen, sessions replicate without the proxy; the other cluster's container paused, a login leaves entries, and once it runs again they are sent and nothing went to the proxy; a drain and a rollback with the direct route.
  Done when: the IT passes.
  Prerequisites: T-303 to T-306.

## Phase G: status, dashboard and example peer configuration

- [x] **T-314 The node reports peer configuration.**
  Add `peerConfigured` to the node report and authenticated status JSON, independently of its reachability and check time; do not send the URL or weaken the direct-route readiness check (`R-SPI-94`, `R-STA-29`).
  Update the reference and release notes for the new field.
  Done when: `PeerProbeTest`, `NodeReporterTest`, `StatusResponseTest` and `RouteRoutesTest` cover configured, unconfigured, unchecked and unreachable peers, and a missing URL still refuses direct routing.
  Prerequisites: T-304.

- [x] **T-315 The extension counts direct attempts.**
  Add process-lifetime counters, an incarnation ID and sequenced snapshots to the node reports, independent of metrics; instrument live, outbox relay and resync direct attempts once by outcome, and expose the fixed counter tags when metrics are enabled (`R-SPI-95`, part of `R-MET-32`).
  Preserve the selected route for each attempt, existing failure behavior and the distinction between timeouts and other failures.
  Update the reference and release notes for the metric.
  Done when: `DispatcherTest`, `OutboxRelayTest`, `NodeReporterTest` and `SwitchyardMetricsTest` cover all origins and outcomes, retries, the proxy route, no send, concurrency and metrics disabled; `MetricsIT` finds the counter on both supported test clusters.
  Prerequisites: T-303, T-314.

- [x] **T-316 The proxy accumulates observed direct attempts.**
  Reconcile reports by incarnation and sequence, keeping a first-report baseline, atomic delta updates, per-cluster totals and bounded checkpoints including departed nodes; preserve totals across sleep and reset on proxy restart (`R-STA-34`, `D-308`).
  Expose the totals and completeness in authenticated status JSON, and update the reference and release notes.
  Done when: `NodeReportsTest` covers increments, duplicate, reordered and concurrent reports, restart with the same name, removal and late return, the checkpoint limit, sleep and proxy restart; `StatusTest` covers per-source totals and incomplete reports.
  Prerequisites: T-315.

- [x] **T-317 The status page shows routes, peers and outboxes.**
  Show the chosen and per-cluster effective routes, peer states, outbox counts and oldest age, and observed direct attempts, including mixed, silent, missing, unavailable and unsupported states.
  Add the pending and dead-letter verdict conditions and distinct status codes; keep JSON and page verdicts consistent and the unauthenticated and restricted views within their privacy rules (`R-STA-8`, `R-STA-30` to `R-STA-34`).
  Update the reference, release notes and threat model for the changed status and public view.
  Done when: `StatusTest`, `StatusPageTest` and `StatusPageSecretTest` cover the plan's verdict, privacy, escaping and incomplete-data cases, including no outbox condition lost to an early readiness return.
  Prerequisites: T-314, T-316.

- [x] **T-318 The oldest pending entry has its own gauge.**
  Extend the existing outbox summary query and relay refresh with the oldest pending timestamp and the cluster-scoped pending-age gauge, preserving the existing oldest-of-either-status meaning (`R-MET-29`).
  Update the reference and release notes for the gauge.
  Done when: `JpaOutboxTest` and `SwitchyardMetricsTest` cover pending and dead-letter minima, empty, before the first read and 26.6; `MetricsIT` finds the gauge on both supported test clusters.
  Prerequisites: T-297.

- [x] **T-319 The dashboard and alerts show direct replication and outboxes.**
  Add the per-cluster maximum outbox counts and ages, summed node activity and direct-send rates, the pending-age and dead-letter alerts, and the proxy-route labels and no-data explanations (`R-MET-28`, `R-MET-30` to `R-MET-32`).
  Update the operations guide and release notes for the dashboard and alerts.
  Done when: `MetricsIT` checks real scraped names, `promtool` fixtures check aggregation, absent data and alert timing, and Grafana is inspected with both clusters and a missing scrape.
  Prerequisites: T-315, T-318.

- [x] **T-320 Both examples configure the peer.**
  Configure each Compose and Kubernetes cluster with the other cluster's TLS URL, retain the proxy route by default, extend their shared smoke test and update both guides (`R-SBX-29`).
  Keep the smoke test's minimal tool dependencies, check each cluster's own live report, bound the waits and restore the proxy route on failure after a direct request may have been accepted.
  Update the release notes.
  Done when: focused script fixtures reject absent, silent and wrong-cluster reports and a failed route change; `dev/ci.sh lint docs` and `dev/ci.sh compose kubernetes` pass, including the TLS peer checks and both route changes.
  Prerequisites: T-307.

## Phase H: documents and closing

- [x] **T-308 Constitution, limitations, follow-up and threat model.**
  `C-3`, `C-4`, `C-5`, `C-8`, `C-11` and `C-14` state `CA-26` and `CA-27`; the spec's limitations get IDs from `L-45`, and `L-4`, `L-15` and `L-31` change as the spec says; `KF-18` asks for an outbox SPI; the threat model covers the calls between the clusters.
  Done when: `dev/ci.sh lint docs` and `CheckIds.java` pass.
  Prerequisites: T-307.

- [x] **T-309 The user docs.**
  The operations guide, the architecture guide and the reference as `R-DOC-60` and the plan's list say; the sandbox guide's walkthrough of a dead letter before a cutover and of the direct route with its handover, using `dev/outbox.sh` and `dev/route.sh` (the rest of `R-SBX-28`); the release notes of 0.4.0.
  Explain that an unplanned proxy restart does not lose direct batches in steady state with an empty proxy queue, while public traffic is interrupted; distinguish a handover or drain, where batches use the proxy again, and failed direct sends on Keycloak 26.6.
  Done when: `dev/ci.sh lint docs` passes, a review against the personas finds each limitation stated in full, and the walkthrough runs as written in the sandbox.
  Prerequisites: T-308.

- [x] **T-310 The maintainer accepts the feature.**
  The maintainer tries the result, as the audience will see it, and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [x] **T-321 The switch to the direct route empties the proxy's queues first.**
  `CutoverRun` keeps the phase of the switch, `Ingestion` delivers before answering toward both clusters while it lasts, the capture push keeps `proxy` until the queues are empty, and `POST /q/switchyard/route` waits for the nodes' reports or refuses and keeps `proxy` (`R-PRX-110` restated, `R-PRX-114`, `L-50`); a cutover and another route choice are refused while a choice waits; the drain's end and the proxy's start go through the same switch.
  Update the operations guide, the architecture guide, the reference, the sandbox guide's walkthrough, the example smoke tests if their waits change, and the release notes of 0.4.0.
  Done when: `RouteRoutesTest` and `IngestionTest` cover the cases of the plan's row, the proxy module's tests and `dev/ci.sh lint docs` pass, and `route.sh direct` and a cutover with the direct route work in the sandbox.
  Prerequisites: T-310.

- [x] **T-311 Fold into the capability files.**
  The requirements of this spec, as added and restated, move into their capability files; each decision that shaped one requirement, `D-302`, `D-303` and `D-308`, moves into that requirement's **Why** and leaves the decision log; the PRFAQ, the README, the release notes and the threat model are current (see [Keeping the documents current](../../../docs/development/keeping-docs-current.md)); the roadmap's entry moves out of "Not scheduled".
  Done when: `java .github/scripts/CheckIds.java` passes, every requirement of the spec is in a capability file, and the spec, plan and tasks are `frozen`.
  Prerequisites: all other tasks.
