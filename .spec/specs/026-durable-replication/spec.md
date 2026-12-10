# 026 Durable replication

Status: accepted; frozen.

The requirements now live in the [capture](../../capabilities/capture.md), [apply and resync](../../capabilities/apply-and-resync.md), [queue and delivery](../../capabilities/queue-and-delivery.md), [routing and cutover](../../capabilities/routing-and-cutover.md), [state and status](../../capabilities/state-and-status.md), [observability](../../capabilities/observability.md), [configuration](../../capabilities/configuration.md), [preflight and hardening](../../capabilities/preflight-and-hardening.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md) and [docs](../../capabilities/docs.md) capabilities; this spec is history.

## Goal

Replication no longer depends on an operator who resends what failed, or on the proxy as the only path, while Switchyard records for days.
The spec has two parts that do not depend on each other:

- **The failure outbox** (Part A): when a send fails, the extension keeps a durable entry in the cluster's own database, and a background outbox relay sends the entity's current state later.
  It ends the manual resync and the losses that are only logged today, on Keycloak 26.7 and later.
- **Direct sending** (Part B): the clusters send to each other directly while they are healthy, so the proxy carries no replication in the steady state and its loss costs no change.
  It works on every version; a failed direct send leaves an outbox entry on Keycloak 26.7 and later, as in Part A, and is logged on earlier versions, as today.

Neither part closes `L-31`, the crash between a commit and its dispatch; writing an outbox entry for every change is a later enhancement (see the roadmap).
Both parts keep the proxy's other jobs: it routes the users, enforces the freeze and runs the cutover, and during the drain replication goes through it as today so that the [hold](../../../docs/architecture.md#the-hold) knows every change in flight.
A first version of Part A may use Keycloak's `OUTBOX_ENTRY` table through its internal classes until an official SPI exists.
This is a future milestone, not scheduled.

Personas: the on-call SRE, who runs Switchyard in recording mode for days and does not want to resend failures by hand, and the administrator new to Switchyard, who judges the risk of adding a proxy to the infrastructure.

## Scope

In scope: the entries of failed sends and their outbox relay; the direct route and its enabling; the switch of the destination to the proxy before the drain and back after it; the clone's handling of entries; the metrics, the status and the documentation that follow from them.

Out of scope:

- An outbox entry for every change, which closes `L-31` (a later enhancement).
- Running several proxy instances, or a proxy that is not in the users' path (`L-4`, `D-60`, `D-130`): the proxy stays a single instance that the users' traffic and the freeze depend on.
  Part B is a step towards it, as the proxy carries no replication in the steady state: a restart for a new configuration loses nothing when its queue is empty, and several instances could route users in the recording modes; the drain still needs one sequencer.
- Realm configuration and structural edits (`L-44`, the freeze).
- Differential token and HTTP analysis (Phase 2).

## Terms

- **Outbox entry**, or entry: a row of `OUTBOX_ENTRY` in a cluster's database that says that a send of a user or a session failed, with `ENTRY_KIND` naming the cluster and `CORRELATION_ID` the entity, such as `user:<id>`; it holds no state, except for the items that cannot be read again.
- **Outbox relay**, or relay: the background task of each node that sends the entries of its cluster; it has nothing to do with the proxy's drain, which moves the users to the other cluster.
- **Direct route**: the extension sends to the other cluster's apply endpoint instead of the proxy; it is used in the modes `BLUE` and `GREEN` while Switchyard records and after the drain until Switchyard sleeps.
- **Proxy phase**: the drain, from the proxy's handover until its closing step ends; the extension sends to the proxy, as today.
- **Kinds of items**: state snapshots, terminal items and append-only items, as the [architecture guide](../../../docs/architecture.md#kinds-of-items) defines them (`D-221`).

## Requirements

Grouped by capability; the last task folds them into the capability files.

### [Capture](../../capabilities/capture.md): the failure outbox (Part A)

- **R-SPI-72** WHEN a send of a batch to the proxy or to the other cluster fails, times out or is rejected, or, on Keycloak 26.7 and later, the race guard's lock of a batch whose entities have stored rows is not taken within the dispatch timeout, THE extension SHALL write an outbox entry for each entity of the batch in the transaction of the race guard, which has read the data and holds the entity's lock, so the entry is committed before the lock is released, instead of logging a resync body or sending without the lock (`R-SPI-12`, `R-SPI-25`).
  Why: a durable entry replaces an operator who reads the log and resends; writing it in the guard's transaction needs no second connection and orders it before any later send of the entity.
  The lock is held by a relay or a send of the same entity, which a send without the lock could overtake; a batch whose entities have no stored row is still sent without the lock.
  Rejected: a new transaction after the guard's, which needs a second connection while the first is held and can exhaust the pool when the destination is down.
- **R-SPI-73** THE outbox entry of a state snapshot SHALL name the entity and hold no state, and THE outbox relay SHALL read the entity's current state when it sends, under the race guard's lock, so a later send repairs an earlier one.
- **R-SPI-74** THE outbox entry of a session SHALL name its user, and WHEN the user has an outbox entry of its own, THE outbox relay SHALL send both in one batch, user first, and delete both entries after the acknowledgement; a user without an outbox entry SHALL NOT be sent with the session.
  Why: the target refuses a session whose user does not exist, which happens only when the user's send failed; the race guard locks both, so the entries of other entities need no order.
  Rejected: sending the user with every session, which sends credentials again on every retry.
- **R-SPI-75** THE items that cannot be read again, a consumed single-use record, a revoked token, a stored event and a deletion, SHALL be written to the outbox entry in their wire form, sealed under the extension's item key (`R-SPI-66`) together with the batch header fields that the sealing authenticates, and SHALL stay there until acknowledged.
  Why: the entity no longer holds them, and the item key is shared by every node and survives a restart.
- **R-SPI-76** WHILE an entity of a batch, or the user of a session of it, has a pending outbox entry, THE extension SHALL NOT send the entity, directly or to the proxy, and SHALL write another entry instead, turning the whole batch into entries when one of its entities has one; each entry SHALL be a row of its own with a random suffix on its correlation.
  Why: the relay's send is then the next one for the entity, a failure or a change during it keeps its own entry, and a writer never conflicts with a row that a relay holds; a whole batch keeps its atomic apply (`C-6`) and causal order (`C-4`).
- **R-SPI-77** THE outbox relay SHALL hold the entity's race-guard lock and the entry's row lock for the whole send, read the state under them, claim every pending entry of the entity that it can lock without waiting, end the send within `--spi-events-listener--switchyard--outbox-send-timeout`, `5s` by default, and delete the claimed entries after the destination acknowledged the send, which carries the terminal items of the claimed entries and the state read after all of them were written.
  Why: one entity has at most one send at a time across all nodes, and an entry written meanwhile is sent by the next round; entries and concurrent changes of one entity are rare, so a user's request seldom waits for the lock.
- **R-SPI-78** WHEN the entity of an outbox entry no longer exists at the time of the send, THE outbox relay SHALL send a user as a removal and a session as a sign-out, as the resync does (`R-RSY-1`).
  Why: the other cluster may still hold it, and a terminal item is safe to apply late or twice.
- **R-SPI-79** THE outbox relay SHALL read a user, including one of a user federation without import, through the user provider by its ID, and a session through the session provider, so any node of the cluster can send any entry of it.
- **R-SPI-80** THE outbox relay of each node SHALL claim due entries without waiting for rows that another node holds, send them to the destination the node uses at that time, the other cluster or the proxy, retry with a backoff from `100ms`, doubling, up to `1m`, and send nothing while that destination is not ready.
  A cluster is ready when its capture report answers `200`, as the proxy decides it today, and the proxy is ready when it answers the extension's calls; `/health/ready` is not used, as it is served on Keycloak's management port, which a load balancer or Kubernetes probes and the extension may not reach.
- **R-SPI-81** IF an outbox entry keeps failing for `--spi-events-listener--switchyard--outbox-max-retry-time`, `1h` by default, while its destination is ready, THEN THE extension SHALL mark it as a dead letter and log it at `WARN` with the entity and the reason; THE outbox relay SHALL restart that time for its entries whenever it finds the destination not ready.
  Why: the time counts only while a send could succeed; a restart is simpler than a pause, and a destination that flaps without end never dead-letters, which is accepted.
- **R-SPI-82** WHEN the destination answers `422`, THE outbox relay SHALL mark the entry as a dead letter at once, with the reason of the answer; THE relay SHALL retry every other failure, a `5xx`, a `409` and a timeout among them.
  Why: a `422` does not change with a retry, as the proxy treats it today (`C-8`).
- **R-SPI-83** THE extension SHALL keep a dead letter until an administrator requeues or removes it, and a dead letter SHALL NOT hold back later sends of its entity.
  Why: the metrics, the status and the cutover see it, and a newer snapshot goes ahead and may repair it (`C-8`).
- **R-SPI-84** THE extension SHALL write outbox entries on Keycloak 26.7 and later, which have the `OUTBOX_ENTRY` table, without an option; IF the cluster runs Keycloak 26.6, or an outbox entry cannot be written or committed, THEN THE extension SHALL log the resync body at `WARN`, as today (`R-SPI-12`).
- **R-SPI-85** WHILE the capture state is `SLEEPING`, THE extension SHALL send nothing to the other cluster; WHEN a node receives `SLEEPING`, THE node SHALL delete its cluster's outbox entries, dead letters included, and log their number at `INFO` when it is above zero, as it removes the capture record.
  Why: a clone made while Switchyard sleeps then carries none.
- **R-SPI-86** THE outbox entry's kind SHALL name the cluster that wrote it, and THE outbox relay SHALL send only entries of its own cluster's kind.
- **R-SPI-87** WHEN a node starts, THE node SHALL delete the outbox entries whose kind is another cluster's and log their number at `INFO` when it is above zero; a node that receives `RECORDING` SHALL NOT delete entries.
  Why: a clone made while Switchyard records inherits the source's entries, and the entries of a cluster's own kind are pending work.
- **R-SPI-93** THE capture report SHALL count the cluster's pending entries and dead letters in the database at each call, instead of giving the counts that the relay read last; IF the count fails, THEN THE capture report SHALL answer `503`, so that the proxy takes the cluster as not ready.
  Why: the relay reads its counts every ten seconds, and the outbox is the cluster's, so any node can count it; an outbox the proxy does not see would let a cutover through.

### [Capture](../../capabilities/capture.md): direct sending (Part B)

- **R-SPI-88** WHILE the direct route is on and the capture state is `RECORDING`, THE extension SHALL send its batches to the other cluster's apply endpoint, with the shared secret, instead of the proxy, and SHALL send to the proxy otherwise.
- **R-SPI-89** THE extension SHALL send the header `Switchyard-Apply-By` with every direct send, the send's time plus `--spi-events-listener--switchyard--direct-apply-window`, `5s` by default, while the user's request waits only for the dispatch timeout (`CA-22`).
  Why: the target's fence then covers the send (`architecture.md`, the apply's fence); a larger window only pushes the next attempt later.
- **R-SPI-90** WHEN a direct send fails without an answer, a timeout or a reset connection among them, THE extension SHALL write the outbox entries with the next attempt no earlier than the send's `Apply-By` plus the fence's margin.
  Why: the first request may still run in the target and must not apply after a newer snapshot.
- **R-SPI-91** IF a direct send fails, THEN THE extension SHALL NOT send the batch to the proxy.
  Why: the proxy's queue could hold an older snapshot of the entity that would overtake a newer direct send.
- **R-SPI-92** THE node report SHALL show the route each node uses and whether the node reaches the other cluster's apply endpoint, which the node checks when the route changes and while it records.

### [Apply and resync](../../capabilities/apply-and-resync.md)

- **R-APL-32** WHEN applying an item throws a `ModelException` other than a `ModelDuplicateException`, THE apply SHALL answer `409` with the reason, instead of `422`, and roll back the batch.
  Why: a model exception may be a race that one more attempt fixes; the proxy already retries every status but `204` and `422`, and the outbox relay retries it until its own limit.
  Rejected: `422` for every model exception, which dead-letters a race; `409` for a duplicate as well, which is permanent.
- **R-APL-33** THE extension SHALL offer an administrator, with the token and the role of the resync endpoint, three calls under `/admin/realms/<realm>/switchyard/outbox` on the cluster's own entries, which any node answers: `GET` lists the entries by status, pending or dead letter, with the entity, the reason, the attempts and the age, never the payload; `POST requeue` with entry IDs, or `all` for the dead letters, makes them pending again with the time restarted; `DELETE` with entry IDs, or `all` for the dead letters, removes them; THE extension SHALL offer no call that creates an entry.
- **R-RSY-11** WHEN the proxy asks the extension to resync keys with the flag `outbox`, THE extension SHALL write outbox entries for them instead of sending their state, on Keycloak 26.7 and later, and SHALL answer as for today's resync on 26.6.

### [Queue and delivery](../../capabilities/queue-and-delivery.md)

- **R-DLV-20** WHEN the proxy gives up on a batch after `switchyard.delivery.max-retry-time`, or fails to write it to its spill, THE proxy SHALL ask the source cluster's extension to resync the batch's user and session keys with the flag `outbox` (`R-RSY-11`), and SHALL still log the batch.
  Why: the extension's outbox then takes over a change that the proxy dropped; single-use records stay out, as for parked keys (`D-179`).
- **R-PRX-109** THE proxy SHALL keep its queue and its spill (018) for the proxy-only route and the drain.

### [Routing and cutover](../../capabilities/routing-and-cutover.md)

- **R-PRX-110** THE operator SHALL choose the route of replication on the proxy, `proxy`, as today and the default, or `direct`; WHEN the operator chooses `direct`, THE proxy SHALL accept it only when both clusters are ready and the node report shows every node of both reaching the other cluster, and SHALL refuse it otherwise with the nodes that do not (`C-16`); THE proxy SHALL NOT change the chosen route on its own, and SHALL change the route the nodes use only for the drain, to `proxy` when it starts and back to the chosen route when its closing step ends (`R-PRX-111`, `R-PRX-112`), and while it switches them to `direct` (`R-PRX-114`).
- **R-PRX-111** WHEN the operator starts the drain while the route is `direct`, THE proxy SHALL have every node of both clusters send to the proxy, and SHALL start routing users to the drained-to cluster only when the node report shows every node sending to the proxy and the outbox of both clusters is empty; IF this does not hold within the bound of the entry step, THEN THE proxy SHALL refuse the drain with the nodes and the entries it waited for.
  Why: the hold then knows each change in flight from the queue alone, without a list of keys.
- **R-PRX-112** THE proxy SHALL refuse the cutover and the drain's closing step while the outbox of either cluster has an entry, a dead letter included, and the refusal SHALL name the cluster, the number of entries and the calls of `R-APL-33`; WHEN the closing step ends, THE proxy SHALL restore the route the operator chose.
  Why: an entry sent after the switch would send a snapshot of the old source over newer changes of the new one (`R-RSY-3`, `L-6`).
- **R-PRX-113** WHEN the proxy checks the outboxes for a cutover or for the drain's closing step, THE proxy SHALL read each cluster's capture report at that time (`R-SPI-93`), and SHALL fall back to the report it last observed when that call fails.
  Why: with the counts of the relay's last read, a cutover right after an outbox empties was refused with `OUTBOX_NOT_EMPTY`.
- **R-PRX-114** WHEN the route the nodes use is to change from `proxy` to `direct`, as the operator chose `direct`, the drain's closing step ended with the route `direct` or the proxy started with it, THE proxy SHALL deliver each batch toward either cluster before it answers, SHALL keep the nodes on `proxy` until neither cluster's queue has a pending or in-flight batch, SHALL then have the nodes send directly, and SHALL stop delivering before it answers once the node report shows every live node of both clusters using `direct`; WHEN the route the nodes use changes back from `direct` to `proxy`, THE proxy SHALL likewise deliver each batch toward either cluster before it answers until the node report shows every live node of both clusters using `proxy`.
  WHEN the operator chose `direct` and this does not complete within the bound of the entry step, THE proxy SHALL keep the route `proxy` and refuse the choice with `QUEUE_NOT_EMPTY` and the batches of each queue, or with `ROUTE_NOT_CONFIRMED` and the nodes that do not use `direct`; WHILE a choice of `direct` waits, THE proxy SHALL refuse another choice of the route and a cutover with `ROUTE_CHANGE_RUNNING`.
  IF a batch is answered before it was applied while the nodes switch between the routes, THEN THE proxy SHALL log a `WARN` line with the resync body of its users and sessions (`L-50`).
  Why: the apply has no check against an older snapshot, so a batch that waits in the proxy's queue and is delivered after a newer direct send of the same user or session would undo that change; the queues hold batches when the other cluster was not ready, a delivery was retried, or a batch was simply still on its way, and a node takes the direct route as soon as its capture record names it; on the way back, one node may still send directly while another already sends to the proxy, so a batch queued at the proxy can arrive after a newer direct send of another node.
  Alternatives rejected: refusing `direct` while a queue has batches, as batches accepted between the check and the nodes' switch are delivered in the background and can still arrive after a direct send; switching at once and relying on the operator to wait for empty queues, which the drain's end cannot do.

### [State and status](../../capabilities/state-and-status.md)

- **R-STA-28** THE proxy's status SHALL show for each cluster the number of pending entries and dead letters and the age of the oldest, as the capture report gives them, the route the operator chose, and the route each node uses.

#### Status-page revision

- **R-SPI-94** THE node report SHALL distinguish a configured peer URL from an absent one, independently of whether a peer check has run or succeeded.
- **R-SPI-95** THE extension SHALL count direct batch send attempts on each node by origin, live capture, outbox relay or resync, and by outcome, acknowledged, rejected, timeout or other failure, and SHALL include the counts in its node reports even when Keycloak metrics are off.
  Each count SHALL start at zero when the node starts and SHALL count attempts, not distinct batches or entries.
  A timeout SHALL NOT claim that the peer did or did not apply the batch.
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

### [Observability](../../capabilities/observability.md)

- **R-MET-27** THE extension SHALL publish the number of pending entries and dead letters of its cluster and the age of the oldest, read from the database and labelled as cluster-wide so that the nodes' values are not summed, and counters of entries written, sent, dead-lettered and removed by an administrator.
- **R-TRC-9** WHEN the extension writes an outbox entry, THE entry SHALL record the trace context of the request, and THE outbox relay's send span SHALL link to the traces of the entries it sends, up to a cap.
  Why: a change that reaches the other cluster late stays connected to the request that caused it.

#### Dashboard revision

- **R-MET-28** THE Grafana dashboard SHALL show the pending outbox entries and dead letters for each cluster, separately, using the maximum of the cluster-wide gauges reported by its nodes, not their sum.
  IF no gauge is available for a cluster, THEN THE dashboard SHALL show no data rather than zero.
  THE dashboard SHALL explain that the maximum can lag changes and that a zero also appears before a node's first count and on Keycloak 26.6, which has no outbox.
  Why: nodes count the same outbox at different times, and a maximum does not hide a reported dead letter in a fractional average (user input).
- **R-MET-29** THE extension SHALL report the age of the oldest pending outbox entry of its cluster as a cluster-wide gauge, separately from the age of the oldest entry of either status (`R-MET-27`).
  THE gauge SHALL be zero when there is no pending entry, before the first count and on Keycloak 26.6.
- **R-MET-30** THE Grafana dashboard SHALL show for each cluster the age of its oldest outbox entry, pending or dead letter, and the rates of entries written, sent, dead-lettered and removed, summing the per-node counter rates for each cluster.
  THE dashboard SHALL use the maximum of the cluster-wide age gauges across nodes and SHALL show no data, not zero, when a gauge or counter is unavailable.
  THE dashboard SHALL identify its proxy queue and proxy replication-lag panels as measurements of replication through the proxy, not of the direct route.
- **R-MET-31** THE example alert rules SHALL warn when a cluster's oldest pending outbox entry is older than 60 seconds for 5 minutes, and SHALL alert when a cluster has a dead letter.
  THE rules SHALL use the maximum of each cluster-wide gauge across its nodes, and SHALL NOT turn a missing gauge into zero.
  The thresholds are starting points for the operator to tune, as for the other example alerts (`R-MET-22`).
- **R-MET-32** THE extension SHALL expose the direct batch send attempts of `R-SPI-95` as per-node counters with origin and outcome tags.
  THE Grafana dashboard SHALL show their rates per source cluster, summing the rates across nodes, and SHALL distinguish acknowledgements, refusals, timeouts and other failures.

### [Configuration](../../capabilities/configuration.md)

- **R-CFG-17** THE extension SHALL take the options `outbox-send-timeout`, `outbox-max-retry-time` and `direct-apply-window`, and the base URL of the other cluster's apply endpoint, which the direct route needs and its check of `R-PRX-110` reports missing.

### [Preflight and hardening](../../capabilities/preflight-and-hardening.md)

- **R-PRE-18** THE preflight check SHALL report whether each cluster writes outbox entries or only logs, by its Keycloak version, and, when the direct route is chosen, the clock difference between the nodes of the two clusters, failing when it exceeds half of the apply window.

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

- **R-SBX-28** THE SYSTEM SHALL provide `dev/route.sh <direct|proxy>`, which chooses the route through the proxy (`R-PRX-110`), and `dev/outbox.sh <cluster> list|requeue|remove [id]`, which calls the administrator's calls of `R-APL-33` on `BLUE` or `GREEN` with the sandbox's admin login, both printing their requests as `R-SBX-19` says; THE sandbox guide SHALL name both scripts and walk through when to use them: a dead letter that the administrator requeues or removes before a cutover that `OUTBOX_NOT_EMPTY` refuses, and a choice of the direct route and its handover in a drain (user input).

#### Example peer configuration revision

- **R-SBX-29** THE Compose and Kubernetes examples SHALL configure each cluster's peer URL to reach the other cluster over TLS, while keeping the proxy route as the default until the operator chooses direct routing.
  THE examples' smoke tests SHALL wait for both clusters to report successful peer checks, then choose the direct route and return to the proxy route, verifying that both clusters report each chosen route.
  THE examples' guides SHALL explain the peer URLs and how to choose the direct route, including that the peer is unreachable until the other cluster starts.

### [User docs](../../capabilities/docs.md)

- **R-DOC-60** THE operations guide SHALL describe the outbox, its calls and its dead letters, the routes and their choice, the handover in the drain, the clone step, the dependency on Keycloak's table, and that on Keycloak 26.6 a failed direct send is only logged where the proxy's queue would have kept it; THE architecture guide SHALL describe the outbox relay, the gate of `R-SPI-76` and the fence of the direct route; THE threat model SHALL cover the calls between the clusters.

## Restated and withdrawn from earlier specs

- **R-STA-8** ([state and status](../../capabilities/state-and-status.md), restated) THE proxy's status page SHALL show a verdict for each cluster and the worst of them for the whole page: `Problem` when a cluster is not ready while the desired capture state is `RECORDING`, the mode drains or routes to it, when it has batches it could not apply, when its extension's Switchyard version differs from the proxy's, or when its capture report shows dead letters; `Attention` when its reported capture state differs from the desired one, when a node does not report the desired capture state, when a cache cluster's view is split, or when batches or outbox entries are pending; `OK` otherwise, with a reason for the first condition but no cause, ID or version; THE status JSON SHALL show the same verdict per cluster, as `OK`, `ATTENTION` or `PROBLEM`, with the state code of each condition behind it.
  THE page SHALL NOT disclose outbox entry details.
- **R-PRE-17** ([preflight and hardening](../../capabilities/preflight-and-hardening.md), restated) WHEN two reports in a row of a node, received at least 5 seconds apart, show that its clock differs from the proxy's by more than 2 seconds, plus half the time the proxy took to receive each, THE proxy SHALL refuse to wake capture and to start a cutover with `409` and the code `CLOCK_DIFFERS`, naming the nodes and their offsets, and the status and its advice SHALL show the nodes; a single such report SHALL only warn; the preflight check SHALL use the same rule (`R-PRE-3`).
  Why: a report that waited for a stalled proxy, which the proxy reads only once it runs again, looks like a clock difference until the node's next report, up to a minute; the next report tells a delay from a clock that differs; reports that queued up during a longer stall arrive together, within less than the node's report timeout of 5 seconds, and count as one.
- **R-SPI-12** ([observability](../../capabilities/observability.md), restated) logs the resync body only on Keycloak 26.6 or when the outbox entry cannot be written (`R-SPI-84`).

## Constitution and limitations that this changes

- `C-3`: amended, as the read transaction writes an outbox entry on a failure, in the guard's transaction after the dispatch; the Keycloak transaction that changes the entity stays untouched.
- `C-5`: the `WARN` line gives way to the entry on 26.7 and later.
- `C-4`: in the direct route no `seqId` exists, and the race guard's lock and the read at send time keep one entity's order; the proxy remains the only sequencer for the proxy route and the drain.
- `C-8`, `C-11`, `C-14` and `CA-2`: a cluster reaches the other directly; the plan decides the amendment.
- The failure table of the architecture guide and the operations guide's [failed dispatches and resync](../../../docs/operations.md#failed-dispatches-and-resync) shrink to Keycloak 26.6 and to an entry that cannot be written.
- `L-4` shrinks with Part B to the drain and the proxy route; `L-15` changes with the calls between the clusters; `L-31` stays.

## Known limitations

- A send to the proxy that fails during the drain leaves an outbox entry that the hold does not cover until the relay has sent it; the status shows such entries.
- On Keycloak 26.6, a failed direct send is only logged.
- Users without import and without local data, and sessions without a stored row, have no row for the race guard to lock, so the check of `R-SPI-76` and the send are not atomic for them, as for the unguarded batches today.
- A destination that flaps without end never dead-letters its entries (`R-SPI-81`).
- While the nodes switch between the routes, a batch that the proxy answers before applying it can arrive after a newer direct send; the proxy logs its resync body (`R-PRX-114`).

## Keycloak follow-up

- An official SPI for an outbox that an extension can use, so the extension does not depend on internal classes of Keycloak's JPA model.

## Assumptions

- **A-82** The rows of one entity grow while a destination is down for days, one for each change, which is expected and ends when the relay sends them.
- **A-83** Concurrent failures for one entity are rare, so several nodes writing the entries of one entity do not contend in practice.
- **A-84** The proxy and every extension run the same Switchyard version (`C-2`), so a changed status or body needs no handling of mixed versions.
- **A-85** A first version favours a correct result over speed: a send of an entity that has an entry waits for the relay, and a relay that holds a lock delays the next send.
- **A-86** Keycloak's own drainer, its retention purges and its cleanup act only on rows of their own `ENTRY_KIND`.
  Verified by: the source of 26.8 (`OutboxStore.lockDueForDrain`, `promoteStaleQueuedToDeadLetter` and the purges take the kind), and a run of 26.8.2 with the shared signals feature on (the plan's investigation 2); `OutboxIT` keeps it tested.

## Ideas for the plan

- The table has the statuses `PENDING`, `DELIVERED`, `DEAD_LETTER` and `HELD`, and `ATTEMPTS`, `NEXT_ATTEMPT_AT` and `CREATED_AT`; the store counts rows per status and reads the age of the oldest.
- `OutboxStore.enqueuePending` skips a row that exists for the same kind, owner and correlation, so the extension inserts with a random suffix, or with its own query.
- An owner such as `user:<id>` uses the owner index for the check of `R-SPI-76`.
- The extension compiles against 26.6.4, so the outbox classes need stubs as in `D-41`, or a table of the extension's own through `JpaEntityProvider`.

## Open questions

None.
