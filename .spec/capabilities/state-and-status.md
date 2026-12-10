# State and status

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of what the proxy keeps about itself and what it tells operators: its state file, its start, readiness and shutdown, the status JSON and the status page, the verdicts, the advice, the codes of states, advice and refusals, the versions it reports and the timeline of changes.
It collects the requirements `R-STA-*` and the `R-PRX-*` of the proxy's state and lifecycle of [001](../specs/001-walking-skeleton/spec.md), [004](../specs/004-operating/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [023](../specs/023-review-findings/spec.md), [024](../specs/024-security-review/spec.md) and [026](../specs/026-durable-replication/spec.md), as they hold now, with the latest restatement of each.
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-STA-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-proxy`, in the package `org.keycloak.switchyard.proxy.state`: `StateStore`, `FileStateStore` and `InMemoryStateStore` (the state file, and whether the first round of capture reports is done, which is never written to it), `Timeline` (the timeline) and `StateReadiness`; the root package `org.keycloak.switchyard.proxy` holds `StateBeans`, which produces the store, `LifecycleRecorder`, which records the timeline, `StatusResponse` and `Advice` (the status) and `ManagementRoutes`, which hosts the status JSON, the status page and the endpoints of every capability; `StatusCode`, `ClusterVersions` and `Blocker` sit in `….proxy.common`, and the other readiness checks, `RoutingReadiness` and `FreezeReadiness`, in the packages of their capabilities ([code map](../../docs/development/code-map.md)).

## Goal

An operator sees at a glance, in a browser and without a token, which cluster serves, whether Switchyard records, whether each cluster is fine and what to do next, and finds the details for a script or an incident in the authenticated status JSON, under codes that stay stable across releases.
A restarted proxy routes to the cluster the operator last chose and tells whether its last stop lost anything, and a load balancer or Kubernetes takes it out of the traffic before it stops.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who follows the advice through a first upgrade, the [on-call SRE](../personas.md#on-call-sre), who reads the verdicts, the timeline and the refusals during an incident, and the [security reviewer](../personas.md#security-reviewer), who checks what the page shows without credentials.

## Scope

In scope: the state file and the state store, the initial mode, the start without a state file, the health endpoints and the graceful stop, the warnings at start and stop, the status JSON and its schema version, the bounded list of failed batches, the removal of the reports of gone nodes, the status page with its refresh, logo, verdicts, counters and advice, the option that puts the page behind the secret, the codes of states, advice and refusals, the versions of the proxy and the clusters with the refusal on a mismatch, and the timeline; the outboxes, the routes, the peers and the direct sends in the status.

Out of scope:

- The cutover, its drain, its closing step and the transitions between modes, which [Routing and cutover](routing-and-cutover.md) holds; the timeline here records them.
- The queue, its counts, its spill and its purge, which [Queue and delivery](queue-and-delivery.md) holds; the status here shows them.
- The capture state, its adoption and the per-node reports, which [Capture](capture.md) holds (`R-CAP-*`); the status here shows them, and removes the reports of gone nodes (`R-STA-26`).
- The preflight check and its codes, which [Preflight and hardening](preflight-and-hardening.md) holds; the status page here shows its last result.
- The classification and refusal of public writes, which [Write freeze](write-freeze.md) holds; the status here counts them.
- The options of the state file and the status page, which [Configuration](configuration.md) holds (`R-CFG-7`).
- The metrics, which [Observability](observability.md) holds.

## Requirements

### State file

- **R-PRX-15** WHEN the proxy starts without a state file, or with the state file turned off, THE PROXY SHALL start in the configured initial mode, `switchyard.initial-mode`, `BLUE` by default.
  (The 001 text started every start in the initial mode; the state file of `R-PRX-28` takes precedence since 004.)
- **R-PRX-28** WHEN the proxy starts and its state file exists, THE PROXY SHALL take its mode and the desired capture state from the file (`D-64`).
- **R-PRX-29** WHEN the proxy starts and its state file does not exist, THE PROXY SHALL start in its configured initial mode, and take the desired capture state from the capture records the clusters report (`R-CAP-5`): `RECORDING` as soon as any cluster reports that it records, and `SLEEPING` once every cluster has answered and none records, without sending a capture state to a cluster while the desired one is unknown.
  Why the asymmetry: a cluster that records and starts later is never put to sleep by an early answer of the other one.
  The status JSON leaves `capture` out and the page shows "unknown" until the state is adopted, and the timeline records the adoption with `by` set to `adoption`.
- **R-PRX-100** WHEN the proxy starts without a state file, THE proxy SHALL refuse the writes that the freeze refuses ([Write freeze](write-freeze.md), `R-PRX-56`, `R-PRX-57`), and report itself not ready (`R-PRX-49`), until each cluster has answered its first capture report or failed it, and then follow the capture state it adopted (`R-PRX-29`).
  While no capture state is adopted after that first round, such as while `BLUE` sleeps and `GREEN` does not exist yet, the proxy decides on writes as while Switchyard sleeps; with a state file, the capture state comes from the file and nothing waits.
  Why the freeze: without it, the writes that the freeze refuses passed until the proxy had adopted the clusters' capture state.
  Why the first round and not the adoption (`D-270`): the first round starts at once and ends within the readiness timeout (`switchyard.readiness.timeout`, `2s` by default), and after it the proxy knows whether any cluster records; the adoption waits for every cluster's answer unless one records, so before `GREEN` exists a sleeping `BLUE` is never adopted, and the proxy would never become ready.
- **R-PRX-30** IF the state file exists but cannot be read or parsed, or has an unknown format version, THEN THE PROXY SHALL log an `ERROR` that names the file and the cause, and refuse to start.
- **R-PRX-31** WHEN the proxy changes its mode, the desired capture state, the drain's deadline or the timeline, THE PROXY SHALL first write the state file, as a temporary file in the same directory that it syncs to disk and renames over the old file, and only then act in the new state.
  (The 004 text named the mode and the capture state; the drain's deadline of `R-PRX-42` and the timeline of `R-STA-16` are written the same way since 009.)
- **R-PRX-32** IF the proxy cannot write the state file, THEN THE PROXY SHALL log a `WARN` that names the file and the cause, keep its previous state, and answer the request that asked for the change with `503`, the code `STATE_FILE_NOT_WRITABLE`, the cause and the next step (`R-STA-14`).
  Routing and delivery go on in the current mode, so a full volume refuses only changes.
- **R-PRX-33** THE PROXY SHALL write the state file `switchyard-state.json` in format version 2, with the mode, the desired capture state, the time and the source of the last change (for example `cutover` or `capture`), the time the capture state last changed (`R-CAP-18`), the drain's deadline (`R-PRX-42`), whether the proxy runs (`R-STA-22`) and the timeline (`R-STA-16`), and no queue data, no `seqId` and no secret; IT SHALL read a file of format version 1 with an empty timeline and write version 2 at the next change.
  (The 004 text named the format version, the mode, the capture state and the last change; 009 and 015 added the other fields.)
- **R-PRX-34** WHEN the proxy starts with the state file enabled, THE PROXY SHALL create the state directory if it does not exist and probe that it can write there (`R-PRX-51`), and IF it cannot create it or cannot write to it, THEN THE PROXY SHALL log an `ERROR` that names the directory and the cause, and refuse to start.
- **R-PRX-35** WHERE the proxy runs in the Quarkus `dev` or `test` profile, or `switchyard.state.enabled` is `false`, THE PROXY SHALL keep its state only in memory and use no state file; in the `dev` and `test` profiles, `switchyard.state.enabled=true` turns the file on.
- **R-PRX-51** THE proxy SHALL write its state file through a temporary file whose name is unique to the instance, and probe the state directory at startup with such a name, so that two instances that share the directory do not overwrite or delete each other's temporary file.
  Why no lock: each write replaces the whole file by an atomic rename, so the last write wins, and a sleeping proxy writes only when an operator changes the mode or capture state; two instances in a rolling update can drop each other's timeline entry (`L-33`).

### Lifecycle

- **R-PRX-49** THE proxy SHALL offer liveness, readiness and startup endpoints on its management interface, `/q/health/live`, `/q/health/ready` and `/q/health/started`, without the shared secret; the readiness SHALL say whether the proxy has read its state file and serves public traffic, not whether the clusters are ready.
  Why: a cluster that is down must not take the proxy out of its load balancer, as the proxy still routes to the other one.
  Without a state file, the readiness also waits for the first capture reports of the clusters (`R-PRX-100`).
- **R-PRX-50** WHEN the proxy is asked to stop, THE proxy SHALL report not ready and keep serving for a shutdown delay, `quarkus.shutdown.delay`, then stop accepting connections and let the requests in flight finish within a shutdown timeout, `quarkus.shutdown.timeout`, before it stops.
  Why 5 and 20 seconds (`D-177`): a Kubernetes Service drops the endpoint before the proxy stops accepting, and the requests in flight finish within Kubernetes' default grace period of 30 seconds; the `dev` and `test` profiles set the delay to `0s`.
  Rejected: no delay, which drops requests during a rolling update; longer values, which need a longer grace period.
  Revisit: if other load balancers need more.
- **R-PRX-52** THE proxy SHALL log a `WARN` line WHEN it shuts down while a cluster records or a queue is not empty, counting the batches it loses per target (`R-DLV-9`); WHEN it starts with a state file whose desired capture state is `RECORDING`, saying that this is expected only after a restart of the single instance; and WHEN the capture state that the nodes report after its start differs from its state file's, naming the cluster, the nodes and both states, until it has pushed its own state.
  (As restated by 024; the 009 text named the pending batches it loses.)
  Why warnings only: a restart of the single instance while recording, for example after a crash, is legitimate, and the proxy cannot tell it from a second instance (`D-60`).

### Status JSON

- **R-STA-1** (restated, 004) WHEN the proxy receives `GET /q/switchyard/status` with a valid secret, THE PROXY SHALL respond with the current mode, the desired capture state and, for each cluster, its readiness, the Keycloak version it last reported (`R-WIRE-6`, `R-STA-6`) or null if none, its reported capture state with the age of its record and its capture refresh interval, and its queue statistics: pending, delivered, failed and rejected batches, the batches in flight, the oldest pending `seqId` and when the proxy accepted it, the last delivery error, and the list of failed batches, each with `seqId`, `batchId`, realm, source cluster, rejection reason and the resync body for its users and sessions (`R-DLV-16`), without item contents; IF the secret is missing or wrong, THEN THE PROXY SHALL respond `401` (`C-11`).
  The 001 spec defined the list of failed batches as `R-STA-2` and the `401` as `R-STA-3`; 004 reused both IDs for the status page, so both obligations hold here.
  The other fields of the status JSON belong to the requirements that add them, such as `R-STA-7`, `R-STA-9`, `R-STA-11`, `R-STA-15`, `R-STA-16`, `R-STA-18`, `R-STA-23`, `R-CAP-16` and `R-PRX-45`; the [reference](../../docs/reference.md#the-status-json) lists them all.
  Why the Keycloak version: with a long-lived proxy, the clusters keep their colours across upgrades, so the version tells which release each one runs (`D-15`).
- **R-STA-6** WHEN a cluster answers the proxy's read of its capture report, THE SPI SHALL send its Keycloak version in the header `Switchyard-Keycloak-Version`, and THE PROXY SHALL record it for the status, as it does from the headers of an ingestion request and an apply response.
  Why: the proxy learned the version only from batches, so the status named none for a recording cluster before its first login, which a newcomer to the sandbox meets first; the proxy reads the capture report on every readiness tick (`R-DLV-11`), so the header costs no request.
- **R-STA-7** THE proxy's status JSON SHALL name the proxy's own version, as its build sets it, in a field `proxyVersion`; the status page SHALL not show it.
  Why: an operator who reports a problem, or follows the release notes, needs the release of the proxy as well as the Keycloak versions; the page shows no versions, so it tells an attacker nothing about the software (`TM-17`).
- **R-STA-9** THE SPI SHALL send its own Switchyard version in the header `Switchyard-Version` wherever it sends its Keycloak version (`R-WIRE-6`), and on its capture answers; THE proxy's status JSON SHALL name the version each cluster last reported in `switchyardVersion`, and its status page SHALL give a cluster whose version differs from the proxy's the verdict `Problem`, without naming either version.
  Why: the extension and the proxy come from the same build (`D-70`), and a mismatch otherwise shows only as batches that cannot be parsed or applied (`D-168`).
- **R-STA-10** WHEN a node reports a Switchyard version other than the proxy's (`R-STA-9`), THE proxy SHALL refuse to wake capture and to start a cutover with `409` and the code `VERSION_MISMATCH`, naming both versions, and SHALL refuse batches from that extension with `409`, so its log names both versions (`D-168`).
  The refusal of a wake and a cutover is the preflight check's `VERSION_MISMATCH`, one of the few checks that block (`DV-2`).
- **R-STA-14** WHEN the proxy refuses a request with `409` or `503`, THE answer SHALL be a JSON body with the code of `R-STA-15`, the reason and the next step, such as `{"code":"BACKLOG","reason":"…","next":"…"}`.
  A refused write on the public listener is the exception, as its caller learns only that the change is blocked (`R-PRX-59`).
- **R-STA-15** THE status JSON and every refusal SHALL carry a stable, documented code for each state, piece of advice and refusal reason, and the status JSON a schema version, `schemaVersion`, which rises only when a field is removed or changes meaning, not when a field or a code is added.
  The codes are one enum in the proxy, never renamed or reused, documented on the reference page and checked against it by a unit test (`D-175`).
- **R-STA-18** THE status JSON SHALL show the number of refused writes per code since Switchyard last woke, with the time of that wake, the keys of the unknown writes with their counts since the proxy started, and the operator's rules in effect, with the file's path, its SHA-256 hash, the time it was loaded and its rules.
  The unknown keys are bounded, with the writes of further keys counted under `other` (`D-196`).
  Why in memory (`D-200`): the counts start again with the proxy, as a restart while Switchyard records already records a `START` entry in the timeline (`R-STA-22`), and the counts only guide the operator.
  Rejected: persisting them in the state file.
  Revisit: if operators need the counts across restarts for a report.
- **R-STA-23** THE status, the failed batches and the resync SHALL count and act on spilled batches as on those in memory, and the status page and its JSON SHALL show per target whether it spills, its spilled batches and their bytes, whether its cluster is behind its spill, its parked keys and whether a resync of them runs, so an operator without a metrics stack sees what `BACKLOG_SPILLED` waits for.
- **R-STA-25** THE proxy SHALL keep per target cluster the 100 latest failed batches since the list was last cleared, list them in the status JSON's `failedBatches`, and count the failed batches it left out of the list since then in `failedBatchesOmitted`; `failed` SHALL keep counting every failed batch since the proxy started, and the verdict `FAILED_BATCHES` SHALL hold while the list or the omitted count is not empty.
  Why a bound: the list grew with every failed batch until the proxy restarted, so a cluster that rejected batches for hours could exhaust the heap; a purge (`R-PRX-37`) and the clearing (`R-PRX-107`) empty it.
  Why 100: enough examples for the operator to find the cause, as for the timeline's 100 entries; the log holds a `WARN` line with the resync body of each failed batch.
  The list keeps the order in which the batches failed and drops the earliest failure when it is full (`D-282`).
  Why: the latest are the latest to fail, and the proxy's log shows them in that order; the list was in `seqId` order before.
  The verdict, the advice and the status page's problem note use the open failed batches, the list plus the omitted count, which the queue's statistics carry as `failedOpen`; `failed`, the timeline's counters and the metrics keep counting every failed batch since the start (`D-283`).
  Why: once cleared, the batches are handled and should not keep the verdict, while the totals stay for the record.
  Out of scope: keeping the failed batches across a restart of the proxy, as its queue is not kept either (`L-4`).
- **R-STA-26** WHEN a node's report arrives, THE proxy SHALL remove the reports of its cluster's nodes that the status shows as gone, by the rules of the status (`R-CAP-16`), so the reports it keeps do not grow with the nodes that restarted under new names while no one reads the status; reading the status, the preflight check or the advice SHALL not change the reports.
  Why on arrival (`D-288`): nodes report at each capture refresh interval, so the removal runs often without a timer of its own, and a read that changes state surprises.
  Rejected: a timer that sweeps the reports, as the reports already arrive at that pace; a cap on the reports, as it could drop a live node's report.

### Status page

- **R-STA-2** (restated, 009) WHEN the proxy receives `GET /` on its management port, THE proxy SHALL respond with a minimal HTML page titled "Switchyard" that shows the current mode, the desired capture state and, for each cluster, its URL, its readiness, its reported capture state, its number of pending batches, its nodes and its verdict, without the secret unless `R-STA-12` asks for it.
  (004's text also showed each cluster's management URL, which 009 removed with the management URLs, `D-158`.)
  The page also shows the switch in progress (`R-PRX-45`), the overall verdict (`R-STA-8`), the advice and the last preflight result (`R-STA-11`), the counters (`R-STA-13`), the spill (`R-STA-23`) and the counts of refused and unknown writes (`R-STA-19`).
  Why without a secret (`D-84`): an operator sees the mode and the clusters' readiness in a browser, and the management port is internal.
  The 001 spec used `R-STA-2` for the list of failed batches, which `R-STA-1` now holds.
- **R-STA-3** THE PROXY SHALL show on the page of `R-STA-2` no Keycloak or Switchyard version, no error message, no batch, user or node ID, no realm and no control, escape every value it shows, and send headers that forbid scripts and framing and allow images only from the proxy itself: `Content-Security-Policy: default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'` and `X-Content-Type-Options: nosniff`.
  The 001 spec used `R-STA-3` for the `401` of the status JSON, which `R-STA-1` now holds.
- **R-STA-4** THE proxy's status page SHALL refresh itself with an HTML `meta` refresh, without JavaScript, every 2 seconds while the mode is draining and every 10 seconds otherwise, show when it last read the state, in UTC, and offer a link that turns the refresh off and, once off, one that turns it on again.
  Why: the Compose walkthrough and the sandbox show draining and catching up as it happens, and an operator can tell a current page from a stale one; two intervals are simple to explain, and the page is cheap to render.
- **R-STA-5** THE proxy's status page SHALL show the Switchyard logo, floated to the right with the text flowing around it, and link it and a line at the end of the page to the project's repository on GitHub, until the project has a homepage; THE PROXY SHALL serve the page with `Cache-Control: no-store` and the logo from its own JAR at `/switchyard.svg` with a cache time of a day.
  Why: the page is the first thing a newcomer to the Compose example or the sandbox opens, and the logo and link tell them what it belongs to and where to read more; the page is never cached, so a browser shows the current state, and the logo is cached, so the refresh of `R-STA-4` does not fetch it each time; the logo comes from the JAR, so the page needs nothing outside the management interface.
- **R-STA-27** THE proxy's status page, and the minimal page that `R-STA-12` shows, SHALL name the Switchyard symbol as the tab's icon, and THE proxy SHALL serve it from its own JAR at `/favicon.svg` with the cache time of the logo (`R-STA-5`).
  Why: an operator with the status page next to Keycloak's consoles and Grafana finds the tab by its icon; the icon is the symbol cropped to its edges, as the square mark's margin makes it look too small in a tab, and it comes from the JAR, so the page still needs nothing outside the management interface.
- **R-STA-8** THE proxy's status page SHALL show a verdict for each cluster and the worst of them for the whole page: `Problem` when a cluster is not ready while the desired capture state is `RECORDING`, the mode drains or routes to it, when it has batches it could not apply, when its extension's Switchyard version differs from the proxy's (`R-STA-9`), or when its capture report shows dead letters (`R-SPI-83`); `Attention` when its reported capture state differs from the desired one, when a node does not report the desired capture state (`R-CAP-16`), when a cache cluster's view is split (`R-CAP-17`), or when batches or outbox entries are pending; `OK` otherwise, with a reason for the first condition but no cause, ID or version; THE status JSON SHALL show the same verdict per cluster, as `OK`, `ATTENTION` or `PROBLEM`, with the state code of each condition behind it (`R-STA-15`).
  THE page SHALL NOT disclose outbox entry details.
  (As restated by 026, which added the dead letters and the pending outbox entries; the 008 text named the conditions without the version, the nodes and the split view, which 008 and 009 added in their own requirements.)
  Why: a newcomer to the sandbox or the Compose example sees at a glance whether things are fine, without reading the counters; the verdict points to the status JSON and the proxy's log for the details (`TM-17`).
- **R-STA-11** THE status page SHALL show the advice for the current state, what the operator can do next and what blocks it, with the command for each step, such as "GREEN is ready and 0 batches are pending: you can switch", and the result of the last preflight check with its next steps; the page SHALL stay read-only, keep the self-refresh of `R-STA-4` with its link to turn it off, and run no preflight check itself.
  (The 009 text pointed to `R-STA-8` for the self-refresh, which `R-STA-4` defines.)
  Why the advice as codes (`D-174`): the proxy computes the advice from its state and returns it as codes, which the status page renders in words and the status JSON lists in `advice` with what blocks each step and its command, so scripts and the page agree; what blocks a switch is the cutover endpoint's own check, so the advice never promises a step that the proxy refuses.
  Rejected: advice written by the page's template.
  Revisit: if the advice needs data that only the page has.
- **R-PRX-102** THE proxy SHALL compute the status page's advice from the running counts of `R-PRX-92`, without copying the queue.
  A target's backlog in the advice is its pending and in-flight batches minus the batches in synchronous delivery toward it (`R-DLV-8`), which the ingestion counts in a map whose size the batches in synchronous delivery bound.
  Why (`D-275`): the same numbers as the status, at O(1) plus the few batches in synchronous delivery; the advice copied every pending and in-flight `seqId`, spilled ones included, under the queue's locks.
- **R-STA-12** WHERE an operator turns on the option to require the secret for the status page, `switchyard.status.require-secret`, off by default, THE proxy SHALL show a request without the secret only the name Switchyard, the logo and that the proxy runs; with the secret as a bearer token, the page shows in full.
  Why: the page is public by default (`D-84`), so an operator can open it in a browser without a token; where the management port is reachable by others, the option hides what the page tells about the deployment.
- **R-STA-13** THE status page SHALL show per cluster, next to its pending batches, the batches delivered, in flight, failed and rejected, the dropped items, the held requests and hold timeouts, and the age of the oldest pending batch, by the time the proxy accepted it; it SHALL show no batch, user or node IDs, realms, reasons, errors or versions, and its advice SHALL point to the authenticated status JSON for them.
- **R-STA-19** THE status page SHALL show the number of refused and unknown writes, and no paths, realms or keys (`R-STA-13`), and SHALL point to the status JSON for the detail.
- **R-STA-20** THE status page SHALL show, for the workflow warning, the number of workflows and realms per cluster, and no names (`R-STA-13`), and SHALL point to the status JSON for the detail.

### Timeline

- **R-STA-16** THE proxy SHALL keep a timeline of each change of mode and capture state with its time, the duration of each drain and the counters at each switch, in its state file and across sleeps and wakes, and the authenticated status JSON SHALL show it; it SHALL keep at most the latest 100 entries and show how many it dropped since the last clearing.
  The entries are of the kinds `MODE`, `CAPTURE`, `DEADLINE`, `CLOSING`, `REFUSED`, `CLEARED`, `RULES`, `START` and `STOP`; the requirements that add a kind say what it holds, such as `R-PRX-42`, `R-PRX-44`, `R-PRX-46`, `R-DLV-13`, `R-STA-21` and `R-STA-22`.
  Why 100: one upgrade with a rollback adds a few dozen entries at most, and the state file, which the proxy reads at each start, stays at a few tens of kilobytes.
- **R-STA-17** WHEN an operator clears the timeline through the authenticated management interface, `POST /q/switchyard/timeline/clear`, THE proxy SHALL start a new timeline whose first entry records the clearing with the caller's address, and answer `200` with the new timeline; THE proxy SHALL NOT clear the timeline on its own, also not at the start of a migration.
  Why not at each sleep: the timeline is what an operator analyzes after an upgrade, also after a rollback days later.
- **R-STA-24** WHEN an operator clears the timeline during a forced drain, THE proxy SHALL keep the drain forced, and the new timeline SHALL show it.
  While the mode drains, the new timeline keeps, after the `CLEARED` entry, the last `MODE` or `DEADLINE` entry of the drain in progress, from which the proxy reads whether the drain is forced (`R-PRX-46`).
  Why (`D-272`): whether a drain is forced is read from that entry, and the new timeline should show the drain it belongs to.
  Rejected: a field `forced` in the state file, as the timeline already records it.
- **R-STA-21** WHEN the proxy starts with a rules file or uses a reloaded one, and the file's SHA-256 hash differs from the last one in the timeline (`R-STA-16`), THE proxy SHALL record an entry in the timeline with the hash, so the timeline shows which rules applied during an upgrade; WHEN Switchyard starts to record, THE timeline's entry for the change of capture state SHALL hold the file's hash, so the report of an upgrade starts with the rules in effect; WHEN the proxy starts, THE proxy SHALL log an `INFO` line with the file's path and its hash.
- **R-STA-22** WHEN the proxy starts or stops gracefully while Switchyard records or a drain is open, THE proxy SHALL record an entry in the timeline: at a start with the proxy's version, the rules file's hash and whether its last stop was graceful, and at a stop with the counters of each cluster's queue, so the report of an upgrade shows each restart and the batches it may have lost (`L-4`).
  Why only then: a proxy that sleeps between upgrades may restart often, and its entries would push the last upgrade's out of the 100 that the timeline keeps.
  Whether the last stop was graceful is the state file's field `running` (`D-199`), written `true` at every start and `false` at a graceful stop, also while Switchyard sleeps, within format version 2; a file without the field counts as a graceful stop, so the first start after an upgrade of the proxy claims no crash.
  Why: the `START` entry tells a crash from a graceful stop without a new file.
  Rejected: a separate marker file; a new format version.
  Revisit: with the next change of the state file's format.

### The outboxes, the routes and the direct sends

- **R-STA-28** THE proxy's status SHALL show for each cluster the number of pending entries and dead letters and the age of the oldest, as the capture report gives them, the route the operator chose, and the route each node uses.
- **R-STA-29** THE authenticated status JSON SHALL show for each node whether its peer URL is configured, alongside its peer reachability and route.
  It SHALL distinguish an absent configuration from a configured but unreachable peer and from a node that has not yet checked its peer.
- **R-STA-30** THE status page SHALL show the operator's chosen replication route and, for each cluster, the route its nodes use and whether they reach the other Keycloak cluster: yes, no, not configured or unknown.
  IF nodes of a cluster differ, THEN THE page SHALL show the differing states instead of presenting one as true of every node.
  IF a node is silent or expected nodes have not reported, THEN THE page SHALL indicate that the cluster's state is incomplete.
  THE page SHALL NOT show node IDs or the peer URL (`R-STA-3`), and SHALL preserve the restricted view of `R-STA-12`.
- **R-STA-31** THE status page SHALL show each cluster's pending outbox entries and dead letters separately from the proxy's pending batches.
  IF the counts are unavailable, THEN THE page SHALL say so instead of showing zero; IF the cluster is known not to support an outbox, THEN THE page SHALL say so.
- **R-STA-32** WHEN the status page is accessed without authentication and `switchyard.status.require-secret` is off, THE page SHALL show the route, peer reachability and outbox summaries of `R-STA-30` and `R-STA-31`, without node IDs, peer URLs, secrets or entry details.
  WHEN that option is on, THE page without the secret SHALL continue to show only the minimal view of `R-STA-12`, without those summaries.
- **R-STA-33** THE status page SHALL show the age of each cluster's oldest outbox entry, pending or dead letter, when the capture report supplies it, and SHALL distinguish an empty outbox from unavailable information.
  The unauthenticated page SHALL show this age under the same conditions as the outbox counts of `R-STA-32`.
- **R-STA-34** THE proxy SHALL accumulate the direct send counts reported by the nodes of each source cluster, by origin and outcome, without decreasing a total when a node stops reporting, leaves or restarts.
  Repeated or reordered reports SHALL NOT count the same reported attempts twice.
  THE first report the proxy observes from a node SHALL establish its baseline rather than adding attempts from before that report; the totals SHALL reset when the proxy restarts, not when Switchyard sleeps.
  THE status JSON and the status page SHALL show these observed totals per cluster and SHALL indicate when node reports are incomplete; the unauthenticated page SHALL follow `R-STA-32`.
  THE page SHALL explain that the totals are based on node reports, may miss attempts before a first report or after a last report, and reset when the proxy restarts.
  Why at most 10,000 checkpoints (`D-308`): the proxy keeps at most 10,000 checkpoints per source cluster and proxy lifetime, removed node incarnations included, without eviction and readmission; at the limit it keeps tracking the known incarnations, omits new ones and marks the totals incomplete until it restarts, as unbounded retention costs unbounded memory, while evicting and readmitting a checkpoint can count a late report twice.
  Rejected: unbounded retention, eviction with readmission, and persistence, which changes the reset at the proxy's restart.
  Revisit: if deployments approach the bound, or proxy high availability changes who owns the totals.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-15` The clusters are named `BLUE` and `GREEN` instead of `OLD` and `NEW`, and the status shows each cluster's Keycloak version (`R-STA-1`).
  Why: with a long-lived proxy (`D-14`), `OLD` and `NEW` would require relabelling the active cluster after each upgrade, which means restarting the extension, swapping URLs and changing the meaning of markers in logins in progress; the colours are familiar to operators, and replication is symmetric (`C-9`), so the rename was mechanical.
  Rejected: keeping `OLD` and `NEW`, clear for a single upgrade and wrong afterwards; `A` and `B`, neutral but unfamiliar.
  Revisit: if the colours set expectations of a classic blue-green deployment that Switchyard cannot meet.
- `D-60` The proxy runs as a single instance while Switchyard records; several proxy instances on shared state are not planned (`A-5`, `L-4`).
  The proxy is replaced, including by a rolling update (`R-K8S-3` in [Sandbox and tests](sandbox-and-tests.md#kubernetes-example)), only while Switchyard sleeps, when it holds no queue and a new instance reads its mode from its state file (`R-PRX-28`).
  Why: simplicity; sharing the sequencing, the mode and the delivery claims across instances is complex, and the sleeping mode covers updates between migrations.
  Rejected: the multi-instance proxy of the former Milestone 3.
  It amends `CA-1` and the scope of Milestone 3 in `D-18`, and is amended by `D-130` and `D-131`.
- `D-64` The proxy stores its mode, and since 004 the desired capture state, in a local JSON file instead of in the clusters (`R-PRX-28` … `R-PRX-34`): it reads the file on startup and rewrites it on every change, before it acts in the new state, through a temporary file that it syncs to disk and renames over the old one, so a crash never leaves a partial file; when the file cannot be written, it rejects the change, so it never routes in a mode it has not stored.
  Operators mount the file on a persistent volume if a restarted proxy should keep its mode, and can read it to see the mode.
  Why: simplicity; no extension endpoint and no trust path for the mode, and the startup does not depend on which cluster answers.
  Rejected: the mode stored in `SERVER_CONFIG` of both clusters with an epoch (`D-53`), and taken from whichever cluster answers at startup (`D-59`, superseded by this decision); H2 or another SQL database, which a later version may use together with a persistent queue.
- `D-77` A `StateStore` holds the mode, the desired capture state, the last change, the drain's deadline and the timeline behind the state seam of `C-12`, and changes the mode only by compare-and-set from an expected mode (`C-10`); `FileStateStore` writes a temporary file, forces it to disk and moves it atomically before it publishes the new state (`R-PRX-31`), and `InMemoryStateStore` serves the `dev` and `test` profiles (`R-PRX-35`).
  Why: the state in memory never runs ahead of the file, and a shared store could plug in at the same place.
  Rejected: the earlier `ModeStore` plus a second store for the capture state.
  Revisit: if a persistent queue is planned again (`D-206`).
- `D-130` Several proxy instances may run while Switchyard sleeps, all in the same mode, and the proxy works in front of a multi-site deployment when it sits outside both sites, so each cluster can span sites; before waking, the operator scales down to one instance and keeps one until both clusters sleep again with empty queues.
  Why: a sleeping proxy holds no queue, sequences nothing and only routes to the active cluster; each instance pushes its desired capture state to the clusters, so instances that disagree would put a woken cluster back to sleep.
  Rejected: a single instance at all times as in `D-60`, which makes the proxy a single point of failure also between upgrades, where operators who keep it in place spend most of their time.
  Revisit: if a persistent queue is planned again (`D-206`), or if instances should share a mode.
  It amends `D-60`; two instances that change the state while both run can drop each other's timeline entry (`L-33`, `R-PRX-51`).
- `D-180` A future idea, not scheduled, adds an authenticated endpoint that marks a proxy instance not ready, so its readiness (`R-PRX-49`) fails while it still serves the requests that reach it, and it stops pushing its capture state; before waking, the operator marks all instances but one not ready and waits until the load balancer sends traffic only to that one, instead of scaling down to one instance (`D-130`).
  Why: the instances stay deployed for a fast return to several once Switchyard sleeps again, and a platform without a scaling step can still follow the procedure.
  Rejected: nothing yet; scaling down to one instance stays the procedure.
  Revisit: with the rolling update of the proxy (`R-K8S-3` in [Sandbox and tests](sandbox-and-tests.md#kubernetes-example)) or when operators run several instances.

## Assumptions

- **A-5** One proxy instance serves all traffic while Switchyard records, because the queue and the `seqId` counter live in that instance's memory (`D-60`); while Switchyard sleeps, several instances may run in the same mode (`D-130`).
  (The 001 text said one instance serves all traffic, before `D-130` allowed several while asleep.)
- **A-84** The proxy and every extension run the same Switchyard version (`C-2`), so a changed status or body needs no handling of mixed versions.

## Verification

| Requirements | Verified by |
|---|---|
| `R-PRX-15` | `CutoverTest`, `StateFileTest` |
| `R-PRX-28` … `R-PRX-35` | `FileStateStoreTest` (atomic write, unreadable file, unknown format, unwritable directory, format version 1 read), `StateFileTest` (Quarkus test with the file enabled), `CaptureAdoptionTest`, `CaptureMonitorTest` (`R-PRX-29`), `OperatingIT` step 5 |
| `R-PRX-100` | `CaptureAdoptionTest`, `WriteGateTest` (without a state file, a frozen write is refused and the proxy is not ready until each cluster answered or failed; with `GREEN` down and `BLUE` sleeping, the proxy becomes ready and the write passes) |
| `R-PRX-102` | `AdviceTest`, `IngestionTest` (the backlog equals the former computation for pending, in-flight and synchronous batches, spilled ones included) |
| `R-PRX-49`, `R-PRX-50`, `R-PRX-52` | `LifecycleTest` (health endpoints without the secret, readiness down during the delay, the warnings), `CaptureMonitorTest`, `FileStateStoreTest`, `ShutdownReportTest`, the Kubernetes CI job's rolling update |
| `R-PRX-51` | `FileStateStoreTest` (two instances on one directory) |
| `R-STA-1`, `R-STA-7`, `R-STA-18`, `R-STA-23` | `StatusTest`, `StatusWritesTest`; the Keycloak versions: `OperatingIT` |
| `R-STA-2` … `R-STA-5`, `R-STA-27`, `R-STA-8`, `R-STA-12`, `R-STA-13`, `R-STA-19`, `R-STA-20` | `StatusPageTest` (no secret needed, the fields, escaped values, the headers, no version, error or control, the refresh, the logo, the verdicts, the minimal page) |
| `R-STA-6`, `R-STA-9` | `ReadinessTest`, `StatusPageTest`, `OperatingIT` |
| `R-STA-10` | `PreflightTest` (the refusal), `NodeReporterTest` and `SwitchyardTest` (the version the extension reports is the version of its build, `D-299`) |
| `R-STA-11` | `AdviceTest` (the advice per state), `StatusPageTest` |
| `R-STA-14`, `R-STA-15` | `ReferencePageTest` (the codes against the reference page), the refusal tests of each endpoint |
| `R-STA-16`, `R-STA-17` | `StateFileTest` (timeline, its limit and clearing), `FileStateStoreTest`, `OperatingIT` |
| `R-STA-25` | `InMemoryEventStoreTest` (the bound, the order, the omitted count and the total from each source), `StatusTest` (the field and the verdict), `AdviceTest`, `EventStoreEquivalenceTest` |
| `R-STA-26` | `NodeReportsTest` (the removal on a report, and a summary that changes nothing) |
| `R-STA-24` | `CutoverTest` (after clearing the timeline during a forced drain, the closing step still skips the pending batches, and the timeline shows the drain) |
| `R-STA-21`, `R-STA-22` | `StateFileTest`, `FileStateStoreTest` (new kinds, `running`), `RulesReloadTest` (hash entry), `LifecycleTest` (start and stop entries only while recording or draining) |
| `R-STA-8`, `R-STA-31` … `R-STA-33` | `StatusTest`, `StatusPageTest`, `StatusPageSecretTest` |
| `R-STA-28` | `StatusResponseTest` |
| `R-STA-29`, `R-STA-30` | `StatusResponseTest`, `StatusPageTest`, `RouteRoutesTest` |
| `R-STA-34` | `NodeReportsTest` (including final counts and duplicate or mismatched departures), `StatusTest` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the initial mode (`R-PRX-15`) and the status (`R-STA-1`), with the list of failed batches as `R-STA-2` and the `401` of the status as `R-STA-3`, and `A-5`, with `D-15`.
- [004](../specs/004-operating/spec.md) added the state file (`R-PRX-28` to `R-PRX-35`), restated `R-STA-1` and reused `R-STA-2` and `R-STA-3` for the status page without marking them restated, with `D-64`, `D-77` and `D-84`; this file keeps the page under these IDs, as the code and the docs cite them so, and holds 001's obligations in `R-STA-1`.
- [008](../specs/008-adoption/spec.md) added the page's refresh, logo and verdicts and the versions (`R-STA-4` to `R-STA-9`), with `D-168`.
- [009](../specs/009-hardening/spec.md) added the proxy's lifecycle (`R-PRX-49` to `R-PRX-52`), the refusal on a version mismatch, the advice, the option for the page, the counters, the codes and the timeline (`R-STA-10` to `R-STA-17`), and restated `R-STA-2`, with `D-130`, `D-174`, `D-175`, `D-177` and `D-180`.
- [015](../specs/015-security-gaps/spec.md) added the writes in the status, the rules' and the lifecycle's timeline entries (`R-STA-18` to `R-STA-22`), with `D-199` and `D-200`.
- [018](../specs/018-queue-spill/spec.md) added the spill in the status (`R-STA-23`).
- [023](../specs/023-review-findings/spec.md) added the freeze and the readiness at a start without a state file, the advice from the running counts and the forced drain kept across a clearing of the timeline (`R-PRX-100`, `R-PRX-102`, `R-STA-24`), with `D-270`, `D-272` and `D-275`.
- [024](../specs/024-security-review/spec.md) added the bounded list of failed batches and the removal of the reports of gone nodes (`R-STA-25`, `R-STA-26`), and restated `R-PRX-52` for the shutdown's counts, with `D-282`, `D-283` and `D-288`.
- A review during 025 corrected how long the first round of `R-PRX-100` takes: within the readiness timeout, not about one capture interval (user input).
- [026](../specs/026-durable-replication/spec.md) added the outboxes, the routes, the peers and the direct sends to the status (`R-STA-28` to `R-STA-34`), with `D-308`, and restated `R-STA-8` for the outbox.
- [029](../specs/029-node-departure/spec.md) kept the departing process's final direct-send counts under `R-STA-34`.
