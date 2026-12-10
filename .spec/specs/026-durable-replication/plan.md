# 026 Durable replication: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-301` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

Applied to the spec when the plan was accepted.

- `R-SPI-76`: the check also covers the users of the batch's sessions, so a session whose user has a pending entry becomes an entry too, and the relay sends both (`R-SPI-74`); otherwise the target refuses a new user's session that overtakes the user's entry.
- `R-SPI-72`: on Keycloak 26.7 and later, a batch whose race-guard lock is not taken within the dispatch timeout becomes entries instead of an unguarded send, as the lock is held by a relay or a send of the same entity, which an unguarded send could overtake; a batch whose entities have no stored row is still sent without the lock, as today.
- `R-SBX-28` (added at the maintainer's request, after the plan was accepted): the sandbox scripts for the route and the outbox calls, and the sandbox guide's walkthrough of them.
- `R-PRX-110` (clarified after the plan was accepted): only the operator chooses the route; the proxy changes the route the nodes use only for the drain, to `proxy` and back, and never the chosen one.
- `R-SPI-93`, `R-PRX-113` and `R-PRE-17` restated (added at the maintainer's request after T-301, whose IT showed both): the cutover counts the outboxes at the time of its check, and a clock difference needs two reports in a row.
- `R-SPI-77`: the relay locks every pending entry of the entity that it can take without waiting, and deletes all of them after one acknowledged send, as the state it read is newer than each of them; the terminal items of these entries go into the same batch.

## Versions

None new.
The extension still compiles against Keycloak 26.6.4 and uses `OutboxEntryEntity` of `keycloak-model-jpa` from 26.7.0, which is unchanged up to 26.8.2.

## Investigations first

Results of T-289 and T-290, on `GREEN` 26.8.2 and `BLUE` 26.6.4 with PostgreSQL.

1. **Entity access**: on 26.8.2 the extension inserts with `persist`, claims with `PESSIMISTIC_WRITE` and `UPGRADE_SKIPLOCKED`, updates and deletes with JPQL, through the `EntityManager` of `JpaConnectionProvider`, from `runJobInTransaction` and from a `TimerProvider` task.
   A second claim while another transaction holds the row returns no row, within 3 to 6 ms.
   On 26.6.4 the entity's class is missing (`ClassNotFoundException`), so the check by the class's presence chooses `NoOutbox`.
   26.7 needs no run of its own: its table and entity match 26.8.2's, except for a named query that the extension doesn't use.
2. **Keycloak's drainer** (`A-86`): with the shared signals feature on, one round of its drainer moved a stale pending row of `ssf-push` to dead letter and purged a dead letter of `ssf-push` older than 30 days, and left pending, due and 31-day-old dead-letter rows of `switchyard:GREEN` untouched, also after the next round.
3. **Lock order**: with two database sessions, a relay holding an entry's row `FOR UPDATE` and a capture taking the user's lock `NOWAIT`, the capture reads the pending entry and inserts a new one in 59 ms without waiting; the other way round, a relay's skip-locked claim followed by the user's lock `NOWAIT` fails at once while the capture holds that lock.
   Neither side waits on the other, so no deadlock is possible; the relay leaves the entry for its next round.
4. **IDs**: a session ID is 36 characters on 26.6 to 26.8 and a user's ID 36, so `session:<id>` and `user:<id>` fit `OWNER_ID` (64).
   The ID of a federated user without import (`f:<provider>:<external ID>`) can be longer, and a hex SHA-256 with the `single-use:` prefix is 75, so neither fits; the row below hashes a key that doesn't fit.

## Design

### switchyard-common

- `OutboxEntryView` and `OutboxSummary`: the records of the administrator's list and of the counts in the capture report, with no Keycloak types (`C-1`).
- `CaptureRecord` gains `route` (`proxy` or `direct`), and the node report gains `route`, `peerReachable`, `peerCheckedAt` and the node's clock.

### switchyard-spi

**The outbox seam.**
`Outbox` is an interface with `pendingOwners`, `write`, `claim`, `complete`, `retryLater`, `deadLetter`, `summary`, `list`, `requeue`, `remove` and `purge`.
`JpaOutbox` implements it on `OutboxEntryEntity` with the extension's own JPQL; a stub of the entity in `src/stub/java` lets it compile against 26.6.4 (`D-41`).
`NoOutbox` is used when the class is missing, found as `RevokedTokens` finds its provider, and logs as today.

**The row.**

| Column | Value |
|---|---|
| `ENTRY_KIND` | `switchyard:BLUE` or `switchyard:GREEN` (`R-SPI-86`) |
| `REALM_ID` | the realm |
| `OWNER_ID` | `user:<id>`, `session:<id>`, `token:<id>` or `event:<id>` when it fits 64 characters, otherwise the prefix, `#` and the base64url SHA-256 of the ID (43 characters); `single-use:<base64url SHA-256 of the key>` always (investigation 4) |
| `CONTAINER_ID` | the owner key of a session's user, in the form of `OWNER_ID`, so the check of `R-SPI-74` compares the same values |
| `CORRELATION_ID` | a random UUID, as the unique key spans kind, owner and correlation |
| `ENTRY_TYPE` | `snapshot` or the item type of a terminal item |
| `PAYLOAD` | for a snapshot, the entity's IDs as JSON (a user's ID; a session's ID, offline flag and user's ID), as the owner key may be a hash and the column is not null; the sealed item and the header fields of its sealing for a terminal item (`R-SPI-75`) |
| `METADATA` | the trace context and the reason of the first failure |
| `STATUS` | `PENDING` or `DEAD_LETTER` |
| `ATTEMPTS`, `NEXT_ATTEMPT_AT`, `LAST_ERROR`, `CREATED_AT` | as their names say |

**Capture path.**
`CaptureContext.guardAndSend` asks `Outbox.pendingOwners` for the batch's owners and the users of its sessions, in the guard's transaction after the lock, with one query on `IDX_OUTBOX_OWNER`.
If one is pending, or the send fails, times out or is rejected, or the lock is not taken in time, `Outbox.write` inserts one row per entity in the same transaction (`R-SPI-72`, `R-SPI-76`).
A failed send without an answer on the direct route sets `NEXT_ATTEMPT_AT` to the `Apply-By` plus the fence's margin (`R-SPI-90`).
`Dispatcher` logs the resync body only when the write fails or `NoOutbox` is in use (`R-SPI-84`).

**The outbox relay.**
`OutboxRelay` runs on every node from a `TimerProvider` task, once a second, while the capture state is `RECORDING` and the destination is ready.
Each round, in a transaction per entity:

1. claim the oldest due entry with `UPGRADE_SKIPLOCKED`, and the other pending entries of the same owner, for a session of its user, and for a user of its sessions, without waiting (`R-SPI-74`);
2. take the race guard's lock of the user and the session as `Guard` does, retrying until `outbox-send-timeout`;
3. read the current state through the providers (`R-SPI-79`), a missing user as a removal and a missing session as a sign-out (`R-SPI-78`, as `Resync` builds them), add the terminal items of the claimed rows, and send the batch, user first;
4. on `204` or `202`, delete the claimed rows; on `422`, mark them dead letters (`R-SPI-82`); otherwise raise `ATTEMPTS` and set `NEXT_ATTEMPT_AT` by the backoff (`R-SPI-80`).

The destination is the route of the node: the proxy's events endpoint or the other cluster's apply endpoint, with the `Switchyard-Apply-By` of `R-SPI-89`.
The relay sends nothing while the destination is not ready: the proxy when its last call failed, the other cluster when its capture report does not answer `200`.

**Dead letters.**
The relay keeps in memory the time from which it found the destination ready; an entry becomes a dead letter when `now - max(CREATED_AT, readySince)` passes `outbox-max-retry-time` (`R-SPI-81`, `D-303`).

**Routes.**
`CaptureSwitch` stores the route in the capture record, so every node learns it from the record, its notification and its timer, as it learns the capture state (`D-304`).
`PeerProbe` calls the other cluster's capture report with the shared secret at every refresh of the capture state while it records, and the node report shows the result (`R-SPI-92`).
`Dispatcher` gains a second target, the other cluster's apply endpoint, chosen by the route (`R-SPI-88`).

**State changes.**
`CaptureSwitch` calls `Outbox.purge` for the cluster's kind in the transaction that stores `SLEEPING` (`R-SPI-85`), and the factory's `postInit` purges the other cluster's kind (`R-SPI-87`).

**Apply.**
`ApplyResource` answers a `ModelException` other than `ModelDuplicateException` with `409` and the error `apply_retry` (`R-APL-32`).

**Administrator calls.**
`OutboxResource` under `/admin/realms/<realm>/switchyard/outbox` requires `auth.users().requireManage()`, as `ResyncResource` does (`R-APL-33`).

**Resync.**
`ResyncResource.handle` takes `"outbox": true` from the proxy's call and writes entries instead of sending (`R-RSY-11`).

**Capture report and metrics.**
The capture report reads `outbox`, the counts and the oldest age, from the database on each call; the relay still reads it every ten seconds for the gauges.
`SwitchyardMetrics` adds `switchyard.outbox.entries` with the tag `status`, `switchyard.outbox.oldest.age`, both with the tag `scope=cluster`, and the counters `switchyard.outbox.written`, `.sent`, `.dead.lettered` and `.removed` (`R-MET-27`).
The relay's span links to the trace contexts of its rows, up to ten (`R-TRC-9`).

**Options** (`R-CFG-17`): `outbox-send-timeout` (`5s`), `outbox-max-retry-time` (`1h`), `direct-apply-window` (`5s`) and `peer-url`, the other cluster's internal URL that the proxy also delivers to, never the proxy's public listener (`C-11`).

### switchyard-proxy

- `Deliverer.expire` and a failed spill write pass the batch's user and session keys to `ParkedKeyResync`, which calls the extension with `"outbox": true` (`R-DLV-20`).
- `POST /q/switchyard/route` with `{"route":"direct"}` or `{"route":"proxy"}`; the route is kept in the state file next to the mode, and the proxy writes it to both clusters' capture records (`R-PRX-110`); a refusal uses the code `ROUTE_NOT_READY` with the nodes that do not reach the other cluster.
- `CutoverRun`'s entry step, with the route `direct`, first writes `proxy` to both capture records and waits, within the entry step's bound, for the node reports and the empty outboxes (`R-PRX-111`); the closing step writes the chosen route back (`R-PRX-112`).
- `CutoverRun` keeps the switch to `direct` as a phase in memory, `EMPTYING` and then `CONFIRMING`, and `LEAVING` on the way back to `proxy`, which its ticker advances; the route in use stays `proxy` while `EMPTYING`, `Ingestion` delivers before answering toward both clusters in each of them until the node reports show the new route, and `POST /q/switchyard/route` waits for the phase to end or writes `proxy` back at the bound (`R-PRX-114`, added after the maintainer's acceptance).
- `CutoverCheck` adds `OUTBOX_NOT_EMPTY`, with the cluster, the counts and the calls of `R-APL-33`, and `ROUTE_NOT_PROXY`.
- `ManagementRoutes` refreshes both clusters' capture reports through `CaptureMonitor` before `Preflight` and `CutoverCheck`; `CutoverRun` refreshes them on its closing-step ticker, within the readiness timeout, as the last poll may be a second old, and uses the last observed report when a call fails (`R-PRX-113`).
- `NodeReports` keeps each node's previous report and receipt time; `Preflight` gives `CLOCK_DIFFERS` as `ERROR` only when the latest and previous reports both exceed the clock tolerance and arrived at least 5 seconds apart, and as `WARN` otherwise (`R-PRE-17`).
- `StatusResponse` adds the route chosen, each node's route and the outbox counts (`R-STA-28`).
- `Preflight` reports the outbox of each cluster by its Keycloak version, and the largest difference between the clocks of the nodes of both clusters, as each node reports its clock and the proxy corrects for the time the report took (`R-PRE-18`).

## Decisions

- **D-301** The extension writes its own JPQL on Keycloak's `OutboxEntryEntity`, compiled against a stub, and does not use `OutboxStore`.
  Why: `OutboxStore.enqueuePending` skips a row that exists, its drain claims a batch of rows with no owner lock, and its purges follow the shared signals' rules; the entity keeps the table and its indexes.
  Alternatives rejected: `OutboxStore`, for the reasons above; a table of the extension's own through `JpaEntityProvider`, which would work on 26.6 too but needs a Liquibase changelog of its own, a table that a clone carries and an operator removes after Switchyard; the spec chose Keycloak's table.
  Revisit: when Keycloak offers an outbox SPI (`KF-18`), or changes the entity.
- **D-302** The relay handles one entity per transaction and claims every pending entry of it at once.
  Why: one transaction holds the guard's lock for one entity only, so a user's request waits at most for one send; the claimed entries collapse into one send.
  Alternatives rejected: a batch of entities per transaction, which holds several locks during several sends.
  Revisit: if the entries of an outage drain too slowly.
- **D-303** The dead-letter time counts from the later of the entry's creation and the time the node last found the destination ready, kept in memory.
  Why: no write per round, and a node that restarts only counts more leniently.
  Alternatives rejected: a time stored in the row, which needs a write for each entry whenever the destination goes down.
  Revisit: if nodes disagree visibly on dead letters.
- **D-304** The route's name, `proxy` or `direct`, travels in the capture record, which the proxy writes, and every node reads it as it reads the capture state; the URLs stay in the extension's options, the proxy's URL as today and `peer-url`.
  Why: the record already reaches every node through its notification and its timer, and a clone inherits it as it inherits the capture state.
  Alternatives rejected: a call from the proxy to every node, as the proxy does not know the nodes' addresses.
  Revisit: none.
- **D-305** The node checks the other cluster with its capture report, the same call that tells the proxy that a cluster is ready.
  Why: it shows both reachability and readiness, with the shared secret that the apply also checks.
  Alternatives rejected: `/health/ready`, which may be on the management port.
  Revisit: none.

- **D-306** The capture report counts the outbox in the database at every call, and answers `503` when the count fails.
  Why: the counts are then current for the status and for the cutover, without a parameter; the maintainer accepted a query per poll, every second by default, and that a slow database makes the cluster look not ready.
  Alternatives rejected: counting only when the cutover asks, which leaves the status ten seconds behind and requires two report paths; a shorter interval of the relay's read, which narrows the gap but keeps it.
  Revisit: if the count loads the database during a long outage, or a slow database stops delivery too often.
- **D-307** A clock difference counts only when two reports in a row of a node, received at least 5 seconds apart, show it.
  Why: a report that waited for a stalled proxy is read late with no sign of its wait, and the next report is on time; the reports that queued up during a stall longer than a report interval are read together, within less than the node's report timeout; the node and the wire format stay as they are.
  Alternatives rejected: an answer that asks the node to report again, which a node that gave up on the stalled report never reads; a quicker retry of a failed report, which changes the node for a case that is rare outside tests.
  Revisit: if a real clock difference must refuse sooner than one report interval.

## Constitution amendments

- **CA-26** `C-3`: the read transaction writes outbox entries when its send fails, when its lock is not taken, or when an entity of its batch has a pending entry, and sends to the destination of the route; `C-5`: the `WARN` line remains for Keycloak 26.6 and for an entry that cannot be written.
- **CA-27** `C-4`, `C-8`, `C-11` and `C-14`: with the direct route, which the operator chooses, the extension sends to the other cluster's apply endpoint with the shared secret, without a `seqId`, and the race guard, the fence and the outbox keep each entity's order; the proxy stays the only sequencer for the proxy route and the drain, and all other traffic goes through the proxy.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-SPI-72`, `R-SPI-76`, `R-SPI-84` | `CaptureContextTest` (entries on failure, timeout, rejection and lock timeout, the check of pending owners including a session's user, a failed write logs); `OutboxIT` step 1 (the proxy paused, a login leaves entries on `GREEN` and only a log on `BLUE`) |
| `R-SPI-73`, `R-SPI-74`, `R-SPI-77`, `R-SPI-78`, `R-SPI-79` | `OutboxRelayTest` (one send for the entity's entries, user first, a missing entity as a removal or a sign-out, deletes after the acknowledgement only); `OutboxIT` step 2 (the proxy back, the session works on the other cluster) |
| `R-SPI-75` | `OutboxRelayTest` (a sign-out stored in the row reaches the target after a restart of the node) |
| `R-SPI-80`, `R-SPI-81`, `R-SPI-82`, `R-SPI-83` | `OutboxTimingTest` (backoff, the time restarts, `422` at once); `OutboxRelayTest` (each answer of a fake destination on both routes: `204` and `202` delete, `422` dead-letters, `409` `apply_retry`, a `5xx`, the fence's refusal and no answer keep the entries for a later attempt); `OutboxIT` step 3 (a dead letter, a later change still sent) |
| `R-SPI-85`, `R-SPI-86`, `R-SPI-87` | `OutboxIT` step 4 (`SLEEPING` purges); `CloneIT` (a clone started while recording purges the other kind) |
| `R-SPI-88` to `R-SPI-92` | `DirectRouteIT` (sessions replicate without the proxy; the other cluster paused, a login leaves entries that are sent once it runs again, and nothing goes to the proxy); `DispatcherTest` against a fake apply endpoint (header, target by route, an answer held past the dispatch timeout sets the next attempt after the `Apply-By` plus the margin, a failure never goes to the proxy) |
| `R-APL-32` | `ApplyResourceTest` (`409` for a model exception, `422` for a duplicate) |
| `R-APL-33` | `OutboxResourceTest` (list without payloads, requeue, remove, the role); `OutboxIT` step 3 |
| `R-RSY-11`, `R-DLV-20` | `DelivererTest` (an expired batch asks for an outbox resync); `ResyncResourceTest` |
| `R-PRX-109`, `R-PRX-110` | `RouteRoutesTest` (accept, refuse with the nodes, the state file keeps it) |
| `R-PRX-114` | `RouteRoutesTest` (the nodes stay on `proxy` until the queues empty, a full queue or a node that does not confirm refuses and keeps `proxy`, a second choice waits); `IngestionTest` (delivers before answering while switching) |
| `R-PRX-111`, `R-PRX-112` | `CutoverCheckTest` (`OUTBOX_NOT_EMPTY`, `ROUTE_NOT_PROXY`); `DirectRouteIT` (a drain and a rollback with the direct route) |
| `R-SPI-93` | `ApplyResourceTest` (the capture report reads fresh counts on each call and propagates a failed count; the endpoint answers `503`) |
| `R-PRX-113`, `R-PRE-17` | `CutoverTest` (a fresh count refuses a cutover that the observed counts allow, the closing step uses observed counts when a fresh report fails); `PreflightTest` (one report beyond the tolerance warns, two in a row refuse, two received within 5 seconds only warn); `OutboxIT` and `SamlIT` pass without waiting for the proxy's counts or for the clocks to agree |
| `R-STA-28`, `R-MET-27`, `R-TRC-9` | `StatusResponseTest`; `SwitchyardMetricsTest`; `OutboxIT` (the span links) |
| `R-CFG-17`, `R-PRE-18` | `SwitchyardConfigTest` (extension options); `PreflightTest` (version and clock difference) |
| `A-86` | `OutboxIT` with the shared signals feature on |
| `R-SBX-28` | `dev/ci.sh lint` (shellcheck); the scripts run against the sandbox once, by hand, as the other scripts were |
| Upgrade from 26.6 | The default test environment, `BLUE` on 26.6 and `GREEN` on 26.8: `OutboxIT` shows `BLUE` logging and `GREEN` writing entries; `dev/ci.sh upgrade-paths` stays green without a new case |

The ITs run in the default environment with PostgreSQL, `BLUE` on 26.6 and `GREEN` on 26.8, as the other ITs do; a test that needs the proxy unreachable pauses its container, as `CaptureIT` does, and only if a pause can't produce the case, such as a refused connection, uses a Toxiproxy relay, as `startWithRelayToGreen` does (`D-231`); `DirectRouteIT` pauses the other cluster's container, as `OutboxIT` pauses the proxy; the answers of the destination, the fence's refusal past `Apply-By` among them, are tested against a fake endpoint in the unit tests, which reach each case faster and surely, so the ITs only show that sending stops and resumes on each route.

## Documents to update

- [Operations guide](../../../docs/operations.md): the outbox, its calls and dead letters, the routes, the handover, the clone step, 26.6 (`R-DOC-60`); [failed dispatches and resync](../../../docs/operations.md#failed-dispatches-and-resync) shrinks.
- [Architecture guide](../../../docs/architecture.md): the relay, the check of pending owners, the fence of the direct route, the failure table.
- [Reference](../../../docs/reference.md): the options, the endpoints, `409`, the refusal codes and the metrics.
- [Threat model](../../../docs/threat-model.md): the calls between the clusters.
- [Sandbox guide](../../../docs/sandbox.md): `dev/route.sh` and `dev/outbox.sh` in the list of helper scripts, and a walkthrough of a dead letter and of the direct route (`R-SBX-28`).
- [Known limitations](../../known-limitations.md): the four of the spec, from `L-45`; `L-4`, `L-15` and `L-31` as the spec says.
- [Keycloak follow-ups](../../keycloak-follow-ups.md): `KF-18`, an outbox SPI.
- The constitution with `CA-26` and `CA-27`, the release notes, the capability files and the roadmap.

## Risks

- **Internal entity**: Keycloak may change `OutboxEntryEntity` in a minor; the ITs run on every supported minor, and `NoOutbox` takes over if the class is missing.
- **A query per batch**: the check of pending owners costs one indexed query per batch on 26.7 and later; if it shows in the guard's time, the relay can publish a cluster-wide flag that there are no entries at all.
- **Databases**: `UPGRADE_SKIPLOCKED` depends on Hibernate's dialect; the ITs run on PostgreSQL only, so MySQL, MariaDB, Oracle and SQL Server rely on the dialects that Keycloak's own drainer uses.
- **Lock time**: a relay holding a user's lock for up to `5s` turns that user's concurrent changes into entries, by the second spec change, instead of delaying the user's request.
- **Clock difference**: a direct send whose apply window is shorter than the clock difference plus the apply fails every time and fills the outbox; the preflight check reports it.

## Status, dashboard and example peer configuration revision

This revision plans the accepted status, dashboard and example peer configuration requirements without changing route selection, delivery or cutover checks.
The earlier plan remains accepted.

### Node report and direct sends

`NodeReport` adds a `peerConfigured` boolean, set from the node's `peer-url` independently of the probe result, without sending the URL.
`peerReachable` and `peerCheckedAt` remain absent until a check; an absent URL is shown as not configured rather than as an unreachable network.
The direct-route readiness check still requires a successful probe, including refusing an unconfigured peer (`R-SPI-94`, `R-STA-29`).
The page calls a report without a current check unknown, not unreachable.

`Dispatcher`, which has one instance per node, keeps thread-safe, process-lifetime direct-send counters independent of Micrometer.
Each has fixed dimensions: origin `live`, `outbox_relay` or `resync`, and outcome `acknowledged`, `rejected`, `timeout` or `failure`.
Each actual attempt on the direct route counts once, including a retry as another attempt and a missing URL as a local failure; a relay whose deadline expires before it calls the dispatcher counts no attempt.
An HTTP 2xx is acknowledged, a non-2xx is rejected, a timeout is timeout, and another I/O error or interruption is failure.
Inspect the cause of an asynchronous relay failure so an HTTP timeout is not misclassified.
A timeout does not say whether the peer applied the batch.
The dispatcher samples the route once for the destination and the count; sends through the proxy do not increment the direct counters.
The existing capture-send metrics and failure handling stay as they are.

The node reporter includes a random process-incarnation identifier, a strictly increasing report sequence and a snapshot of the fixed counters in every report, even when Keycloak metrics are disabled.
The incarnation and counters share the dispatcher's lifetime, not a session or reporter run.
Increments and snapshots are thread-safe and each counter in successive snapshots is nondecreasing; a sequence identifies the snapshot before the request is sent.
When metrics are enabled, `SwitchyardMetrics` also exposes the attempts as the per-node counter `switchyard.direct.send.attempts`, with `origin` and `outcome` tags; the incarnation is not a metric label (`R-SPI-95`, `R-MET-32`).
Initialize the fixed tag combinations so a zero rate is distinguishable from an absent scrape.

### Proxy aggregation and status

`NodeReports` accumulates observed direct attempts per source cluster, origin and outcome.
For each incarnation, its first report establishes a baseline without adding its counts.
A later sequence adds the difference from the last accepted snapshot; a duplicate or older sequence adds nothing.
A restarted node has a new incarnation and starts a new baseline, even if it reuses its name.
Update the checkpoint and totals atomically under concurrency, without using wall-clock time to order counts.
Keep checkpoints after the ordinary live status reports are removed under `R-STA-26`, so a late report cannot count an already observed increment twice.
The totals and checkpoints survive sleep and reset only with the proxy process.

**D-308** Keep at most 10,000 incarnation checkpoints per source cluster per proxy lifetime, including removed nodes, and never evict and readmit a checkpoint.
Once full, continue tracking known incarnations, do not add counts from new ones, and mark the affected cluster's totals incomplete until the proxy restarts.
Why: retaining every checkpoint forever is unbounded, but evicting one and later accepting a delayed report can double-count it; the bound leaves ample room for ordinary node churn.
Alternatives rejected: unbounded retention; eviction with readmission; persistent checkpoints, which would change the proxy-lifetime reset.
Revisit if deployments approach the bound or proxy high availability changes ownership of the totals.

The authenticated status JSON exposes peer configuration alongside each node's route and reachability, and the observed direct totals and their completeness per source cluster.
The status page shows the chosen route and the distinct effective routes and peer states of the reporting nodes in each cluster: yes, no, not configured or unknown.
It indicates mixed states, silent nodes and expected nodes that have not reported, including when there are no reports.
The direct totals are grouped by source cluster, origin and outcome, marked incomplete for missing or silent reports or the checkpoint limit, and explained as observations that may miss attempts before the first or after the last report and reset on proxy restart (`R-STA-30`, `R-STA-34`).

Show each cluster's pending entries, dead letters and oldest entry age separately from the proxy's pending batches.
Use the capture report's overall oldest timestamp for the age; an empty outbox is distinct from an unavailable report, and a known 26.6 cluster is shown as unsupported rather than as zero.
Do not present a stale last-observed report as a current zero; retain the existing fallback for cutover checks (`R-STA-31`, `R-STA-33`).
When `switchyard.status.require-secret` is off, the unauthenticated page includes these summaries and the observed totals; when on, it keeps the minimal view.
Neither page exposes node IDs, peer URLs, secrets or entry details, and all rendered values remain escaped (`R-STA-32`, `R-STA-3`, `R-STA-12`).

Add distinct stable status codes for pending outbox entries and dead letters, separate from the cutover refusal `OUTBOX_NOT_EMPTY`.
The former contributes `Attention` and the latter `Problem`; include the conditions in the JSON verdict and apply the existing worst-level rule to the page and each cluster.
The verdict evaluates outbox conditions even when another readiness condition applies (`R-STA-8`).

### Outbox age, dashboard and alerts

`JpaOutbox.summary` already reads the count and minimum creation time per status in one grouped query.
Retain the existing overall oldest timestamp and also return the oldest pending timestamp in `OutboxSummary`, without a second query or changing the meaning of the capture report's overall age.
The relay's existing summary refresh feeds `switchyard.outbox.oldest.pending.age`, a cluster-wide time gauge tagged `scope=cluster`.
It reads zero when there is no pending entry, before the first successful read and on 26.6, where `NoOutbox` returns no entries (`R-MET-29`).

The example scrape configuration supplies the `cluster` label.
Show both clusters independently of the dashboard's target selector: use `max by (cluster, status)` over the cluster-scoped pending and dead-letter gauges and `max by (cluster)` over the cluster-scoped overall oldest-age gauge.
Use `sum by (cluster)` of the per-node rates for each outbox activity counter and `sum by (cluster, origin, outcome)` of rates for direct attempts.
Do not fill absent series with zero.
Explain that the maximum can lag a change and that zero also occurs before a first count and on 26.6.
Label the existing proxy queue and replication-lag panels as measurements of replication through the proxy, not the direct route (`R-MET-28`, `R-MET-30`, `R-MET-32`).

The example warning evaluates `max by (cluster) (switchyard_outbox_oldest_pending_age_seconds{scope="cluster"}) > 60` for `5m`.
The example dead-letter alert evaluates `max by (cluster) (switchyard_outbox_entries{scope="cluster",status="dead_letter"}) > 0`.
Neither expression supplies a zero for missing series; a stale node's value can delay recovery until it refreshes or its series goes stale.
Describe the thresholds as starting points to tune (`R-MET-31`).

### Compose and Kubernetes examples

Set `peer-url` to `https://kc-green:8443` on Blue and `https://kc-blue:8443` on Green in the Compose services and the corresponding Keycloak custom resources.
Both examples already give those names to the clusters' certificates and trust their common authority.
The Kubernetes Services select the ready nodes; the names are in the examples' shared namespace, not a prescription for deployments with separate namespaces.
Do not add a startup dependency on the peer: Blue starts before Green and its peer probe fails until Green is ready.
The setting makes direct routing available but does not choose it; a fresh proxy starts with the proxy route and retains a later operator choice in its state file (`R-SBX-29`).

Extend the shared `examples/smoke-test.sh` after its existing proxy-route upgrade and rollback.
With a bounded wait, read the authenticated status until each cluster has a non-silent node that reports its peer reachable, then post `{"route":"direct"}` to `/q/switchyard/route` and wait for each cluster's node to report `direct`.
Post `{"route":"proxy"}` and wait for both nodes to report `proxy`, leaving the mode Blue and the route proxy.
Require the initial route to be proxy rather than silently replacing an operator's direct choice, and attempt to restore proxy on failure once the direct request may have been accepted, even if its answer was lost.
Keep the script usable in the minimal Kubernetes Job with Bash, `curl` and `sed`, and parse the node fields within the correct cluster rather than accepting a match from the other cluster or the top-level chosen route.
An empty or silent node list, an absent check and a timeout fail rather than passing vacuously.
The existing Compose and Kubernetes CI jobs run the shared test; check their deadlines against the bounded waits (`R-SBX-29`, `R-CMP-4`, `R-K8S-2`).

Update the Compose guide's options, URLs and smoke-test explanation and the Kubernetes guide's trust and Service descriptions and route example.
Explain that the example's shared CA lets each cluster trust the other's certificate, that direct routing is opt-in and that a production peer URL needs a reachable, trusted, ready-node endpoint for the other cluster.
The walkthrough keeps the proxy-route upgrade and rollback.

### Revision requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-SPI-94`, `R-STA-29`, `R-STA-30` | `PeerProbeTest`, `NodeReporterTest`, `StatusResponseTest`, `StatusPageTest` and `RouteRoutesTest`: configured, unconfigured, unchecked, unreachable, mixed and silent nodes, missing members and the direct-route refusal |
| `R-SPI-95`, `R-STA-34`, `R-MET-32` | `DispatcherTest` and `OutboxRelayTest`: both routes, all three origins and outcomes, retries, no send and metrics disabled; `NodeReportsTest`: baseline, increments, simultaneous, reordered and duplicate reports, restart with the same name, removal and late return, the limit, sleep and proxy restart; status tests: per-source totals, incomplete reports and their explanation |
| `R-STA-31`, `R-STA-32`, `R-STA-33`, `R-STA-8` | `StatusTest`, `StatusPageTest` and `StatusPageSecretTest`: empty, pending, dead-letter, both, unavailable and unsupported outboxes, oldest age, verdict and codes, full unauthenticated and restricted pages, escaping and no sensitive details |
| `R-MET-29` | `JpaOutboxTest` and `SwitchyardMetricsTest`: pending and dead-letter minima independently, zero before a read, empty and 26.6; `MetricsIT`: metric families on both Keycloak versions |
| `R-MET-28`, `R-MET-30`, `R-MET-31`, `R-MET-32` | `MetricsIT` checks metric names in queries, rules and reference against real scrapes; Prometheus rule and query fixtures exercise two nodes with differing values, counter rates, missing series, pending versus dead-letter age and alert timing; inspect both clusters and a missing scrape in Grafana |
| `R-SBX-29` | `dev/ci.sh compose kubernetes`: each example starts with the proxy route, reports both peers reachable over TLS, selects direct and observes it on both nodes, then selects and observes proxy; focused script fixtures reject absent, silent and wrong-cluster reports and a failed route change |

Use focused module tests and the existing shared PostgreSQL end-to-end environment with Blue 26.6 and Green 26.8, without enabling a feature globally that changes the baseline.
Run the relevant Prometheus fixtures with `promtool` from the existing example Prometheus image, so they check expression semantics and alert timing rather than only metric names.
The implementation verifies the affected tests, lint and docs, then the full verify and reports its runtime.

Update the reference for the fields, status codes and metrics, the operations guide for the page, dashboard and alerts, and the release notes in each user-visible change.
Review the threat model for the expanded unauthenticated view and the other living documents and capability files at the feature's final task.
