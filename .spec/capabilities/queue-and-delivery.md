# Queue and delivery

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of how the Switchyard proxy keeps the batches it accepted for each target cluster and delivers them: the queue per target, its order by user, session and single-use key, its limit, its indexes and the futures that holds wait on, the spill of a target's queue to disk, the delivery with its retries and its log lines, the purge, and what a shutdown loses.
It collects the requirements `R-DLV-*` and `R-PRX-*` of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [009](../specs/009-hardening/spec.md), [018](../specs/018-queue-spill/spec.md), [019](../specs/019-queue-complexity/spec.md), [023](../specs/023-review-findings/spec.md), [024](../specs/024-security-review/spec.md) and [026](../specs/026-durable-replication/spec.md) that concern the queue and the delivery, as they hold now.
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-proxy`, in the package `org.keycloak.switchyard.proxy.queue`: the store's seam `SwitchyardEventStore` and its implementation `InMemoryEventStore` with `FailedBatch` and `TargetStats`; the delivery in `Deliverer` and `DeliveryWorker`; the spill in `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload` and `SpillCorruptException`, and the resync of parked keys in `ParkedKeyResync`; and the shutdown's lines in `ShutdownReport`.
`QueuedBatch` sits in `….proxy.common`, and the purge's endpoint in `ManagementRoutes` in the root package ([code map](../../docs/development/code-map.md)).
`InMemoryEventStore` also applies the rules at ingestion, which [Ingestion and nodes](ingestion-and-nodes.md) holds, and `ParkedKeyResync` is shared with [Apply and resync](apply-and-resync.md).

## Goal

Every batch the proxy accepts for a cluster reaches that cluster's extension, in the order its source committed it for each user, session and single-use record, however long the cluster is away, unless an operator purges it, the cluster rejects it, or it fails for longer than the maximum retry time; each batch the proxy loses is named with the resync that repairs it.
Batches that share nothing are delivered in parallel, and one target that is down does not hold up the other.
The heap that the queue takes stays below a fixed number of bytes per target, and a target that takes no batches for hours costs disk instead of heap, so operators size the heap from one option and the disk from another.
Each operation on the queue costs the same whether it holds ten batches or tens of thousands.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who sizes the heap and the disk, the [on-call SRE](../personas.md#on-call-sre), who watches the queue while one cluster takes no batches, resyncs from a `WARN` line and purges the queue of a cluster that will not return, and the [security reviewer](../personas.md#security-reviewer), who checks what the spill files reveal.

## Scope

In scope: the per-target queue and its order, the delivery to the apply endpoint with its answers, retries, maximum retry time and log lines, the delivery's connection pool, the queue's limit, what the proxy keeps in memory of a batch that left the queue, the purge, the clearing of the failed batches, the line a graceful shutdown logs for what it loses, the spill of a target's queue to segment files and the key file of parked keys with the summary of the spill the proxy keeps in memory, and the queue's indexes, running counts and futures.

Out of scope:

- The ingestion endpoint, the `seqId`, the readiness of a cluster (`R-DLV-11`), and the rules applied when a batch is ingested: the logout rules, the echo of logouts and the parking of a cluster behind its spill (`R-ING-*`, `R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-82` … `R-PRX-84`), which [Ingestion and nodes](ingestion-and-nodes.md) holds.
- The cutover's entry step and closing step, which deliver before answering (`R-DLV-12`, `R-DLV-13`, `R-DLV-19`, `R-PRX-44`, `R-PRX-45`), the hold of public requests while draining (`R-PRX-19` … `R-PRX-22`, `R-PRX-64` … `R-PRX-67`), the refusal of a cutover with a spill (`R-PRX-12`), and the maximum lifetime of a pooled connection (`R-PRX-48`), which [Routing and cutover](routing-and-cutover.md) holds.
- The status JSON and page, the spill's state in them (`R-STA-23`), the bounded list of failed batches (`R-STA-25`) and the advice, which [State and status](state-and-status.md) holds.
- The options `switchyard.queue.*` and `switchyard.delivery.*` (`R-CFG-16`), which [Configuration](configuration.md) holds, and the preflight's check of the spill's space (`R-PRE-16`), which [Preflight and hardening](preflight-and-hardening.md) holds.
- The apply on the target, its fence with `Switchyard-Apply-By` (`D-265`), and the resync of parked keys (`R-RSY-7` … `R-RSY-9`), which [Apply and resync](apply-and-resync.md) holds.
- The queue's metrics and traces (`R-MET-10` … `R-MET-13`, `R-MET-23`, `R-MET-24`, `R-TRC-7`, `R-TRC-8`), which [Observability](observability.md) holds.

## Requirements

### The queue and its order

- **R-DLV-1** WHILE a target cluster is not ready (`R-DLV-11`), THE PROXY SHALL not send batches to that cluster and SHALL keep them queued.
- **R-DLV-2** WHILE a target cluster is ready, THE PROXY SHALL send its queued batches to the SPI apply endpoint of the batch's realm such that batches sharing a user ID, a session ID or a single-use key hash are delivered one at a time in increasing `seqId` order, while batches that share none are delivered concurrently up to the configured concurrency limit (`C-8`, `CA-9`).
  (As restated by 003; the 001 text ordered by user ID only, and 002 added the session ID.)
  The store keys a batch by `u:<userId>`, `s:<sessionId>` and `k:<hash>` (`D-25`, `CA-9`); the key `r:<realm>` of a batch with single-use keys serves only the hold of a CIBA poll and does not order deliveries (`D-210`); a batch with no key shares nothing and is ready as soon as it is queued.
  Why one at a time per key: a later snapshot of a user or session must not be overtaken by an earlier one, and the writes of one single-use record, such as a device code and its approval, must apply in order, while the hash does not reveal the key (`CA-9`).
  A single user's capture rate is thus bounded by the target's apply latency (`L-1`).
  The first store walked the queue in `seqId` order with a set of blocked users, those of the batches in delivery and of every batch it skipped, and claimed a batch none of whose users was blocked (`D-8`).
  Why then: one ordered queue with a set of blocked users was simple to get right, kept the store's seam independent of the scheduling, and mapped to a database query for the planned JDBC store; it was linear in the queue's length, fine for the skeleton, to be revisited if long queues made the drain slow.
  [019](../specs/019-queue-complexity/spec.md) did revisit it: the indexes of `R-PRX-91` replace the walk and keep the same order.
- **R-DLV-6** WHILE delivery to one target is blocked, THE PROXY SHALL continue delivery to the other target.
- **R-DLV-7** WHEN a cluster that was not ready at startup becomes ready, THE PROXY SHALL deliver every batch queued for it while it was not ready, without operator action.
- **R-PRX-36** THE proxy SHALL not discard queued batches when the capture state or the mode changes, or while their target cluster is unreachable or gone; it removes a batch only when the target acknowledges it, when `R-PRX-24` drops it, when `R-DLV-5` gives it up after the maximum retry time and counts it as failed, or on an explicit purge (`R-PRX-37`).
  (As restated by 009; the 004 text had no maximum retry time.)
  The ends that 018 and 019 added are the same kind: a batch whose write to the spill fails (`R-PRX-79`), the batches lost with an unreadable spill (`R-PRX-80`), and a batch that the logout rules emptied (`R-PRX-94`); a rejection with `422` counts as an answer of the target (`R-DLV-4`).
- **R-PRX-108** WHEN a batch leaves its target's queue, in any way, such as applied, failed, purged, emptied by a logout, ended by a sleep or lost with its spill, THE proxy SHALL keep nothing of it in memory but its counters and, for a failed batch, its entry in the list of failed batches (`R-STA-25`); the number of its failed attempts, which sets its backoff (`R-DLV-5`), SHALL leave with it.
  Why: data per batch outside the queue needs a removal on each way out, and a new way out forgets it; the delivery kept the failed attempts in a map of its own that only a `204`, a `422` or the expiry cleared, so a purged, emptied or dropped batch left its count behind.
  The store's entry counts the failed attempts of its batch, and the claimed batch carries the count to the delivery, which keeps the backoff's policy (`D-287`).
  Why: the entry already leaves the queue on every way out, so the count needs no removal of its own.
  Rejected: removing the delivery's map entry on the purge, the logout, the sleep and the lost spill, as each new way out would need one more removal.
- **R-PRX-109** THE proxy SHALL keep its queue and its spill (018) for the proxy-only route and the drain.

### Delivery

- **R-DLV-3** WHEN the target responds with success, THE PROXY SHALL mark the batch delivered and continue with the next one.
- **R-DLV-4** WHEN the target responds with a not-applicable rejection, THE PROXY SHALL mark the batch failed with the rejection reason, keep it visible in the status, and continue with the next one.
- **R-DLV-5** IF the delivery fails in any other way, THEN THE proxy SHALL keep the batch queued and retry it with bounded exponential backoff before sending any later batch that shares a user ID, a session ID or a single-use key hash with it, until the batch has failed for longer than a maximum retry time, 5 minutes by default and set by an option, counting only the time while the target is ready; THEN it SHALL stop retrying it, count it as failed, and log a `WARN` line with the resync body of its users and sessions, as for `R-DLV-16`.
  (As restated by 009; the 001 text ordered by user ID only and retried without end, 002 added the session ID, and 003 the single-use key hash.)
  The backoff starts at `switchyard.delivery.initial-backoff`, `100ms`, and doubles per attempt up to `switchyard.delivery.max-backoff`, `10s`; the maximum retry time is `switchyard.delivery.max-retry-time`.
  Why the maximum retry time: a batch that always fails, for example with a `500` from a bug in the apply, would otherwise block the later batches of its users and sessions for good, and a drain would never end; 5 minutes is longer than a node's restart behind a ready load balancer (`CA-22`).
- **R-DLV-18** WHEN a delivery times out, THE system SHALL ensure that the timed-out apply does not commit on the target after a later batch of the same user or session, so the batches of a user or session still apply in `seqId` order (`R-DLV-2`).
  A batch that has only a single-use key is not fenced (`L-43`): it relies on one check of the deadline before the work.
  The proxy sends each attempt with the header `Switchyard-Apply-By`, the time in epoch milliseconds after which the target must not apply the batch: the send time plus `switchyard.delivery.request-timeout`, minus 5 seconds for the clocks and the commit, or minus half the timeout when it is shorter than 10 seconds.
  It treats the target's `503` with the code `apply_too_late` as a failed attempt, which it retries under `R-DLV-5`.
  The target locks the rows of the batch's users and sessions before it applies, and refuses the batch once the time has passed, so a later batch of the same user or session waits until the earlier apply has committed or rolled back ([Apply and resync](apply-and-resync.md), `D-265`).
  The time is absolute, so the clocks of the proxy and the clusters must agree within the 5 seconds; a node whose clock differs by more than 2 seconds blocks the wake and the cutover ([Preflight and hardening](preflight-and-hardening.md), `R-PRE-17`, `D-276`).
  Why: a delivery that timed out left its apply running on the target, which could commit after the next batch of the same user, and overwrite it silently.
- **R-DLV-17** THE maximum retry time of `R-DLV-5` SHALL start to count for a spilled batch only once it is read back and tried, and count only the time while the target is ready, so a target that takes no batches for hours fails no spilled batch.
- **R-DLV-8** WHILE the mode is `BLUE` or `GREEN`, WHEN the proxy accepts a batch, THE proxy SHALL answer the extension once it has queued the batch, and deliver it under `R-DLV-2` … `R-DLV-5` in the background; WHILE draining, in the closing step and in the entry step, it SHALL deliver the batch before it answers, and answer with outcome `queued` once the forward timeout (default `200ms`) expires (`CA-22`, `D-67`).
  (As restated by 009; the 001 text delivered before answering in every mode.)
  Why: the dispatch timeout then covers only the way to the proxy, not the target's database, its JVM and the batches queued before it, so a slow or busy target no longer costs a change when the timeout runs out; while draining, both clusters serve traffic, and delivering before answering keeps a fresh login after a password change, bearer-token and admin REST calls and single-use records causal without widening the hold.
  [Routing and cutover](routing-and-cutover.md) says when the entry step starts delivering before answering (`R-DLV-12`, `R-DLV-19`).
- **R-DLV-14** THE proxy's connection pool for deliveries to each cluster SHALL hold as many connections as the delivery concurrency allows batches in flight.
  Why: the deliverer used Vert.x's default pool of 5 connections per host, so a concurrency above 5 had no effect.
- **R-DLV-15** WHEN a delivery to a cluster fails with a status other than `204` or `422`, or times out, THE proxy SHALL log a `WARN` line with the cluster, the status and the `seqId`, at most once per cluster and status per minute (`D-178`).
- **R-DLV-16** WHEN the target's extension rejects a batch with `422`, THE proxy SHALL log in its `WARN` line, with the reason, the user IDs and the user session IDs of the batch's items, read from their clear fields (`R-WIRE-16`), as a resync body, and keep them with the rejected batch in the authenticated status JSON.
  Why the IDs: Keycloak's user and session IDs are usually random UUIDs that identify no one without the database, though a user of a federation without import has an ID `f:<provider>:<external ID>`, whose external ID can be the LDAP username; they are the only way to find the users to resync, and usernames, emails and other attributes stay out of the log, the status page and the traces.
- **R-DLV-20** WHEN the proxy gives up on a batch after `switchyard.delivery.max-retry-time`, or fails to write it to its spill, THE proxy SHALL ask the source cluster's extension to resync the batch's user and session keys with the flag `outbox` (`R-RSY-11`), and SHALL still log the batch.
  Why: the extension's outbox then takes over a change that the proxy dropped; single-use records stay out, as for parked keys (`D-179`).

### The queue's limit and what a shutdown loses

- **R-DLV-10** IF a batch would take the bytes of the batches still queued or being delivered for a target cluster beyond its limit in force, THEN THE PROXY SHALL not store it, respond `503` with the reason, count each rejected batch as `rejected` for that target in the status, and log one `WARN` line when the target's queue becomes full and one `INFO` line when it accepts batches again; the SPI's line of `R-SPI-25` is the only log line per rejected batch (`D-30`).
  (As restated by 018; the 002 text had one limit, the configured maximum, for the batches' JSON in memory; 024 restated the rationale of the lost batches for the shutdown's counts.)
  The bytes are those of the batches' ingested JSON in memory and those the spill takes on disk, its records with the 64 bytes each adds, the records read back from segments not yet deleted, and the key file; the proxy SHALL write no record to the spill that would take them beyond the limit, whatever it reserved at admission, and fails such a write as a write to a full disk (`R-PRX-79`), so the files never take more than `switchyard.queue.max-size` (`D-233`).
  The limit in force is `switchyard.queue.max-size`, `2G` by default, for the unserved cluster while the spill is on; and `switchyard.queue.memory-size`, `64M` by default, for the serving cluster, for both targets while draining, as neither spills then, and for both when the spill is off (`R-PRX-75`).
  While a target may spill, the admission also keeps room for one batch of the largest size, 16 MiB, plus a record's 64 bytes, so it rejects a batch that much before `switchyard.queue.max-size` (`D-273`).
  Why the reserve: the reader must refill memory before a segment can be deleted, and a reservation at the admission costs operators under 1% of a 2 GiB volume; `R-PRX-105` states the bound during the read-back.
  Why a bound in bytes and a refusal (`D-30`): an unbounded queue ends in an out-of-memory error, and the restarted proxy loses every queued batch and starts in its initial mode, so the administrator has to restart the migration; refusing new batches keeps the order of the stored ones.
  Each lost batch is logged with its resync body by exactly one side, the one that held it: the extension for a batch the proxy refused (`R-SPI-25`), the proxy for a batch it gave up (`R-DLV-5`); the batches a shutdown discards are counted per target (`R-DLV-9`); the proxy logs only when a queue becomes full and when it has room again, as two lines per batch would confuse administrators.
  Rejected: evicting old batches to make room for new ones.
  Why two limits: a bound of `switchyard.queue.max-size` in memory would let the default `2G` reach the heap; the serving cluster's queue refuses batches at `64M`, as before the spill.
- **R-DLV-9** WHEN the proxy shuts down gracefully, THE PROXY SHALL log, for each target with batches in memory, in delivery or in the spill, or with parked keys, one `WARN` line with the number of batches in memory, of those in delivery and of those spilled, their bytes, the range of their `seqId` values, the time the oldest was queued, the number of parked keys, and the remedy: a new clone of the cluster's database or a resync of the users who changed since then (`L-4`), without reading the spill files; then it SHALL delete the spill files and the key file.
  (As restated by 024; 002 added it for users and sessions, 003 added revoked tokens and left out single-use keys and notes, 005 added stored events, and 018 the spill's line; until 024, the proxy logged a line with the resync body of each batch in memory or in delivery.)
  A batch in delivery may have arrived; the remedy covers it as well.
  Why counters only (`D-286`): a line per batch needs a list of the batches that `R-PRX-106` removes for the spill, a full queue in memory would write tens of thousands of lines, and a crash loses the same batches without any line, so operators need the remedy of a crash anyway.
  Rejected: a line with the resync body per batch in memory, as before, which gave an exact resync after a graceful stop only.
  Revisit: if operators cannot find the users to resync after a graceful stop while `GREEN` serves.
  The store keeps no list of `seqId`s for the report, and neither does the oracle of `EventStoreEquivalenceTest`, which tracks its claims itself (`D-281`).
  Why: no main code read the pending `seqId`s, and the report was the only reader of those in delivery; listing the spilled batches needs the data per batch that `R-PRX-106` removes, or a read of the files.
  Rejected: listing only the batches in memory and those handed to the writer, as a partial list misleads its next caller.
  The remedy does not cover the parked keys, the changes that a cluster behind its spill made itself: a resync from that cluster would send its stale state and could overwrite newer changes of the serving cluster, so the operations guide advises not to change that cluster directly while it is behind its spill (024's closing review).

### Purge and the failed batches

- **R-PRX-37** WHEN the proxy receives an authenticated `POST /q/switchyard/queue/purge` that names a target cluster, THE PROXY SHALL remove every batch queued for that cluster that is not in delivery, delete its spill files and the key file, empty its list of failed batches and its omitted count (`R-STA-25`), log an `INFO` line with the number of batches, their `seqId` range, the number of parked keys and the number of failed batches cleared, and respond with the same.
  (As restated by 024; the 004 text logged a `WARN` and had no spill, which 018 added.)
  The body is `{"target":"BLUE"}` or `{"target":"GREEN"}`; a missing or unknown target answers `400`.
  Why `INFO`: the operator asked for the purge and its answer reports the same, so the line records an action and asks for none.
  Why no resync bodies for the keys: a purge or a lost spill leaves that cluster without the other cluster's changes, so the operator clones it again from the serving cluster or resyncs it from there (`L-4`), which replaces the changes the keys stood for anyway; a resync from that cluster would send stale state.
  Why it empties the list of failed batches: a purge precedes a new clone of that cluster, which holds the changes of its failed batches, so they need no resync.
- **R-PRX-38** IF a purge is requested while the mode is draining, for the cluster that the mode routes to, or for a cluster that is ready (`R-DLV-1`), THEN THE PROXY SHALL reject it with `409` and the reason, with the codes `PURGE_WHILE_DRAINING`, `PURGE_ROUTED_TARGET` or `PURGE_READY_TARGET`.
  The readiness is the `ReadinessMonitor`'s last tick (`D-83`).
  Why: the purge is an escape hatch for a cluster that will not return, for example when the queue of a stopped `BLUE` fills up before its clone starts; a cluster that answers ready still serves or may serve users, and the purged batches would be missing there for good.
  Rejected: no check, so an operator could purge a running rollback target by mistake; a check that the cluster is unreachable, so a cluster that is up but fails its readiness, for example because its database is down, could not be purged; a confirmation parameter, which an operator sends by habit; a fresh readiness probe per purge, slower with the same answer.
  Accepted risk: a cluster that is starting, such as a fresh clone before it is ready, can be purged, which drops the batches it needs since waking; the operations guide warns against it.
  Revisit: when operators report a purge they needed while the cluster was ready, or a purge that dropped a starting clone's batches.
- **R-PRX-107** WHEN the proxy receives an authenticated `POST /q/switchyard/queue/failed/clear` whose body names a target cluster, THE proxy SHALL empty that cluster's list of failed batches and its omitted count, keep `failed`, log an `INFO` line with the caller's address and the number of batches cleared, and respond with the same.
  The body is that of the purge, and a missing or unknown target answers `400`.
  Why: once the operator has resynced the failed batches or decided not to, the status and its verdict show what is still open, without a restart that loses the queue.
  The clearing is refused in no mode, and answers `200` with `0` when nothing is open (`D-285`).
  Why: it changes no queue, delivery or route, only what the status reports.
  Rejected: a resync that clears the failed batches it covers, as whether a resync covers a batch, and whether the target applied it, is not reliable to tell, so the operator clears them.

### Spill

- **R-PRX-68** WHILE the mode is `BLUE` or `GREEN`, WHEN the batches in memory for the unserved cluster pass `switchyard.queue.memory-size`, as their JSON bytes, THE proxy SHALL append each further batch for that target as one record to the target's current segment file, without forcing it to disk, and keep appending until it has read every segment back; then it SHALL delete them and queue in memory again.
  A record is a header in clear, with the batch's `seqId`, its size, its time of acceptance and the length of the rest, followed by the nonce, the batch's trace context (`R-TRC-7`) and the batch serialised again as the JSON of the wire format, both encrypted (`R-PRX-76`), and the tag; the proxy serialises the batch it holds after parsing and after the rules of `R-PRX-24` and `R-PRX-25`, as it does not keep the bytes it received, and parses the record again when it reads it back.
  The files are binary, not JSON lines, so a record adds only 64 bytes to the batch's JSON: 36 for the header, 12 for the nonce and 16 for the tag, and no encoding of the encrypted bytes; the items' bodies stay encrypted end to end and keep their own encoding inside the JSON.
  (024 added the size and the time of acceptance to the header, `R-PRX-106`; the 018 header held the `seqId` and the length, and a record added 44 bytes.)
  The segments, of 64 MiB each, and the disk bound are `R-PRX-71`.
  Why a spill (`D-131`, `D-206`): operators size storage for a queue more readily than heap, so memory stays fixed and only the disk grows while a cluster is away, which is mostly planned work: the new cluster is built, its database cloned and migrated, or the old one stopped and kept for a rollback; disk is cheaper than heap, appending and reading in order needs no search, and the bodies stay encrypted with a key the proxy never holds (`D-97`).
  Why an overflow of memory only (`D-206`): the goal is to save memory and to make the sizing simple, one option in bytes for the heap and one for the disk; the proxy empties the files when it starts, so a restart, graceful or not, loses the queue as before (`L-4`), which drops the save at a graceful stop, the read-back at startup, `seqId` values above the spilled ones and a torn last record.
  Why only the unserved cluster's queue: a logout ingested from a cluster changes the queue for that same cluster, the batches of the other cluster waiting to be applied there (`R-PRX-24`, `R-PRX-25`); a spilled batch there would be neither visible to the second rule nor rewritable by the first, and that queue is normally empty, as the other cluster takes no traffic; the queue for the unserved cluster holds the serving cluster's own changes in order, which the ordering keys keep and no rule rewrites.
  Why not while draining (`D-131`): a spill while draining needs the logouts of spilled batches in memory, or a hold that answers `503` after its timeout while a spill exists; instead the cutover into draining is refused while a target spills (`R-PRX-12`).
  Why inside the store (`D-222`): the spill lives inside `InMemoryEventStore` as a source that refills memory in `seqId` order, not as a second `SwitchyardEventStore`, as the claims, the logout rules and the accounting all work on batches in memory and the spill only defers when a batch becomes one.
  Rejected: an embedded H2 or PostgreSQL queue, or a `JdbcSwitchyardEventStore` (`C-12`, `CA-1`); keeping the files across a graceful stop, as `D-131` planned, for a restart that already interrupts traffic; a threshold in batches, which does not translate into heap; forcing each record to disk, which adds latency for a crash that loses the batches in memory anyway; an index of the spilled batches' keys in memory; a flag on session snapshots so the target skips an update of a missing session, which changes the wire format and loses the healing of sessions; a separate store that wraps the memory store, which the rules would have to look through.
  Revisit: if operators need the queue across a restart or a crash.
- **R-PRX-71** (restated, 023) THE proxy SHALL write the spill as segment files of 64 MiB each, a constant and no option, and delete a segment once every record in it is read back, so delivered batches free the disk during a catch-up; a target's queue in memory and its spill files together stay within `switchyard.queue.max-size` (`D-233`).
  (The 018 text bounded the disk by `switchyard.queue.max-size` plus at most two segments and 44 bytes per batch.)
  The admission counts each spilled batch as its record and the bytes on disk not yet freed, plus the incoming batch, and the writer refuses a record that would pass the maximum (`R-DLV-10`).
  Why (`D-233`): operators size the volume from the option alone, and the proxy never writes more; the record the proxy serialises can be larger than the ingested batch, and echoes and parked keys take no reservation, so only the writer can guarantee the bound.
  Rejected: counting the ingested bytes only, which needed a margin of two segments and about 2% on the volume.
- **R-PRX-69** THE proxy SHALL NOT block the event loop on the spill files: it SHALL read and write them with non-blocking file I/O where its platform offers one, and otherwise on a thread of its own per target, not Vert.x's shared worker pool; that writer appends the batches in `seqId` order, each write completes or fails for its own batch, with no buffer of the proxy's own across batches, as the operating system buffers them already.
  Each target has one writer thread and one reader thread, `switchyard-spill-writer-BLUE` and so on, started at its first spill (`D-224`).
  Why: a write or read can block on the disk, and a blocked event loop stalls all public traffic; without a buffer across batches, an error such as a full disk surfaces at the write of the batch concerned and not at a flush of several, so the proxy knows which batch it failed (`R-PRX-79`).
  Why threads of their own: on Linux, only io_uring does file I/O without blocking, and Quarkus 3.40 ships Netty 4.1, which has none for files; Vert.x's `AsyncFile` opens an `AsynchronousFileChannel` on the shared worker pool, whose blocking writes would hold up the other blocking work there, such as the capture monitor and the management routes; only the unserved cluster spills, but either can be it, and a reader that reads a segment does not delay a write, so the batches waiting for the writer stay below their bound (`R-PRX-86`).
  Rejected: one thread for both targets; an executor shared with other work; `AsyncFile` on the shared worker pool, which blocks a worker as a thread of its own would.
  Revisit: when the platform ships io_uring for files.
- **R-PRX-86** WHEN the proxy spills a batch, THE proxy SHALL assign its `seqId` and hand it to the target's writer under the queue's lock, keep it in memory until the writer has written it, without forcing it to disk, and answer the extension with `202` and its `seqId` (`R-ING-1`) once it is handed over, without waiting for the write; IF 10,000 batches already wait for the target's writer, THEN THE proxy SHALL reject the batch as one beyond the queue's maximum (`R-DLV-10`), with the reason that the spill's disk is behind.
  Why at the hand-off: the disk leaves the extension's request path, so a slow write, such as a stall of a disk in a container short of memory, does not make the extension log a resync body for a batch that the proxy then writes and delivers; a batch in the hand-off waits in memory as one in the queue does, and is lost on a restart as they are, so the answer promises no more than it does for a batch in memory; a failed write is the rare case, and the proxy's log names its resync body (`R-PRX-79`).
  Why a bound: without one, a stalled disk lets the waiting batches grow in the heap without limit while Keycloak keeps sending; 10,000 batches of about 4 KB are about 40 MB per target, a constant and no option, which the heap holds and a disk that keeps up never reaches; the refused batch costs a resync as a full queue does.
  Rejected: answering once the record is written, so a failed write reaches the extension and its log, as a disk slower than the dispatch timeout then logs a resync body although the proxy delivers the batch.
- **R-PRX-70** THE proxy SHALL read records back into memory only once the batches in memory for the target fall below half of `switchyard.queue.memory-size`, and then up to it, SHALL read only up to the end of the last completed write, which the writer publishes in memory, so it never meets a partial record, and SHALL switch back to memory only under the queue's lock, after it read every record written, so no batch passes another.
  Why half: refilling after each delivered batch would read one record at a time; a fixed low-water mark needs no option.
- **R-PRX-106** WHILE a target's queue spills, THE proxy SHALL keep in memory a summary of the spill, not data per spilled batch, and keep in each batch's record what the read-back and the accounting need, such as its size and its time of acceptance, so the heap that the spill takes does not grow with the number of spilled batches.
  The status's counts of `R-STA-23`, the oldest batch's age, and the purge's number of batches and `seqId` range (`R-PRX-37`) SHALL stay exact.
  Why: the proxy kept a few hundred bytes of heap for each spilled batch, so a long spill of small batches could exhaust the heap that the spill exists to save.
  Rejected: a bound on the number of spilled batches, a second limit that operators would size, while the data in memory is not needed.
  The spill keeps counters, the metadata of its first unread record and of the record after it when the writer wrote it second, and the reader peeks at the next record's header (`D-279`).
  Why: the counts, the oldest batch, the purge's range and the read-back's bound need only the first unread record and the totals; the record after it covers the one race, a record written between the reader's peek and its lock.
  Rejected: a summary per segment, as it still needs the first unread record within its segment and adds state; reading the next record ahead whole, as it holds a batch of up to 16 MiB outside the queue's accounting; peeking under the lock, as a slow disk would then block the ingestion.
  The header of a record carries the batch's size and its time of acceptance next to its `seqId`, in clear and authenticated as the encryption's associated data (`R-PRX-68`, `R-PRX-76`, `D-280`).
  Why: the reader reads them without decrypting the record, and they tell no more than the record's length and the file's times already do; the header grew by 20 bytes, which the queue's maximum counts, 1% for refresh batches of 2 KB.
  Rejected: the size and the time in the encrypted payload, as the peek would then read and decrypt the whole record.
- **R-PRX-105** THE proxy SHALL keep a target's queue in memory and its spill files together within `switchyard.queue.max-size` also while it reads the spill back, and keep a segment's bytes in the count until its file is deleted, retrying a delete that failed.
  The reader refills memory only while the queue's counted bytes plus the next record stay within the maximum, and the reserve that the admission keeps while a target may spill leaves room for one batch of the largest size (`R-DLV-10`, `D-273`).
  A segment whose delete fails stays in the count and among the segments to delete; the writer retries the delete at each rollover to a new segment, and the proxy logs one `WARN` line per such segment.
  Why: the read-back counted a batch in memory before its segment left the disk, so the queue could pass its limit by about one segment, and a segment whose delete failed left the count while it stayed on disk.
  Rejected: counting a batch read back in memory only once its segment is deleted, which would stall the read-back until a whole segment was read.
- **R-PRX-72** THE proxy SHALL write the spill files to a directory of their own, `switchyard.queue.spill-directory`, apart from the state file's (`switchyard.state.directory`, `R-PRX-28`), and the container image SHALL set it to a directory of its own as it does for the state file.
  The default is `spill`, relative to the proxy's working directory, and `/home/build/spill` in the container image.
  Why: operators can give it a volume of their own, sized from `switchyard.queue.max-size`; it needs no persistence, as the proxy empties it when it starts, so a Kubernetes `emptyDir` with a size limit suffices, while the state file needs a persistent volume.
- **R-PRX-73** IF the spill directory cannot be created, emptied or written when the proxy starts, THEN THE proxy SHALL refuse to start and name the directory and the cause.
  Why: the default `switchyard.queue.max-size` of `2G` is safe only with a disk behind it; a proxy that starts without one could take up to `2G` of its heap for a queue and run out of memory while the other cluster is built, which is what the queue is for.
- **R-PRX-74** WHEN the proxy starts with the spill on, IF the free space of the spill directory is below `switchyard.queue.max-size`, THEN THE proxy SHALL log a `WARN` line with the free space and the space needed, and start.
  Why: a disk that fills while the other cluster is built refuses batches, which costs a resync, and operators expect that least; the check is a hint, not a refusal, as other files may share the volume and free space changes; the preflight checks it again later (`R-PRE-16`).
- **R-PRX-75** WHERE the operator sets `switchyard.queue.spill-directory` to an empty value, THE proxy SHALL NOT spill, SHALL bound the queue by `switchyard.queue.memory-size` and ignore `switchyard.queue.max-size`, and SHALL log at its start which of the two it uses.
  Why: an operator with no disk, or one who prefers the loss and the resync to the disk, runs the queue in memory as before the spill.
- **R-PRX-76** THE proxy SHALL encrypt and authenticate each record of a spill file with AES-GCM under a random key it generates once per process and keeps only in memory, never written or configured, with a nonce from a counter that never repeats under that key, and the record's header with the batch's `seqId` as the associated data, so a record cannot be swapped for another and its header cannot be changed.
  (024 extended the associated data from the `seqId` to the whole header, `D-280`.)
  The key is AES-256, generated at the process's first spill or parked key and shared by both targets and the key files; the nonce is 4 random bytes chosen with the key and an 8-byte counter that all of them share (`D-225`).
  Why encrypt: the bodies are already encrypted end to end (`D-97`), but the clear fields of a spill of gigabytes are a bulk record of which users signed in to which clients and when, which can reach volume snapshots, backups or a reused disk; as the proxy empties the files when it starts, a key that lives as long as the process suffices, so there is nothing to configure, rotate or store, and a copied volume or the files left by a crash stay unreadable.
  Why a counter: it never repeats under one key, while random 96-bit nonces would need a bound on the number of records; the random prefix keeps two processes on a copied volume apart, though their keys differ anyway.
  Rejected: encrypting only the clear fields, as encrypting the whole record is simpler and needs no knowledge of the batch's fields; random nonces per record.
- **R-PRX-77** THE proxy SHALL create the spill files and the key file readable and writable only by its own user.
  Why: the records are encrypted, but the files' sizes and times still show the traffic, and a narrow mode costs nothing.
- **R-PRX-78** THE proxy SHALL keep the order of each user's and session's batches across the change from memory to file and back, and claim spilled batches under the same rules as the others (`D-25`).
- **R-PRX-79** WHEN a write to a spill file fails, for example because the disk is full, THE proxy SHALL cut the segment back to the end of its last complete record, drop the batch, count it as failed and log a `WARN` line with its resync body, as for a delivery that gives up (`R-DLV-5`).
  Why: the proxy has answered the extension already (`R-PRX-86`), so the operator resyncs from the proxy's log, as for any batch the proxy fails after it took it.
- **R-PRX-80** WHEN a record cannot be read, decrypted or parsed, THE proxy SHALL delete the target's spill files, count its unread batches as lost, log one `ERROR` line with their number, and show in the status that the target lost batches and needs a new clone, until the operator purges its queue or Switchyard sleeps.
  Why the whole spill: with the rules above and the files emptied at each start, only a bug, a faulty disk or tampering leaves such a record, so the simplest handling suffices, and the remedy, a new clone, is the same whether one batch or all are lost.
  Rejected: skipping the record and continuing, as AES-GCM authenticates every other record.
  Revisit: if such records occur.
- **R-PRX-81** WHEN the proxy starts, THE proxy SHALL delete the spill files and the key file left in the spill directory, and, when it finds any, log one `WARN` line with their number and the number of parked keys in the key file, read from the records' headers, without reading the spill files.
- **R-PRX-85** THE proxy SHALL append the parked keys (`R-PRX-82`) as records to a key file of their own in the spill directory, encrypted and authenticated as the spill's records (`R-PRX-76`), read them back in order for the resync (`R-RSY-7`), skipping keys already in the same request, and delete the file once every request is answered; the key file's bytes count towards `switchyard.queue.max-size` together with the spill, as only one cluster spills at a time; and IF a key cannot be written, THEN THE proxy SHALL count it as lost.
  A key also counts as lost when 10,000 writes already wait for the cluster's writer (`R-PRX-86`), and the keys of a key file that cannot be read are lost with an `ERROR` line.
  Why a file: a workflow or a client writing on that cluster during hours behind its spill can park more keys than the heap should hold, and the spill's disk and encryption are already there.

### Indexes and waiting without polling

- **R-PRX-91** THE proxy SHALL index every batch queued in memory per target by its ordering keys: a chain per key and a ready set, so a claim takes the lowest `seqId` of the ready set in O(log n) up to the limit of batches in delivery, and the end of a batch removes it from its k chains and adds each successor that now heads all its chains to the ready set in O(k log n).
  The indexes cover the waiting batches too, not only those in delivery, as a completion would otherwise scan to find the next batch to release; they cover the batches in memory only, so their size follows `switchyard.queue.memory-size` and not `switchyard.queue.max-size` (`A-79`).
  A batch that a batch before it blocks is not looked at until that batch ends; a batch that shares no key with it is in the ready set from the start and passes the waiting ones.
  The indexes are chains per hold key, a ready set, a map of the batches in backoff, a set of the failing batches and running counts, kept in the store under its lock (`D-256`).
  Why: the least that gives each operation its cost, with nothing a second thread must keep consistent; batches enter memory in `seqId` order, so a chain needs no sorting; with n batches and the walk of `D-8`, draining a backlog cost O(n²).
  Rejected: a map of futures with a compare-and-set; a graph of dependencies; Kahn's counts of open predecessors per batch.
  Revisit: Kahn's counts are the fallback if the scaling test shows that the wakes cost more.
- **R-PRX-92** THE proxy SHALL keep per target running counts of the pending, in-flight and failing batches and their bytes, take the oldest batch from the head of the queue, and expire only the failing batches, so the status, the metrics and the advice cost O(1), the expiry O(failing), and the ingest's check whether a batch of the target waits for delivery (`R-MET-11`) O(1).
  A batch waits when the ready set holds one or a batch is in backoff; a batch that waits behind one in delivery does not count (`D-263`).
  The oldest accepted time is the first batch's in the queue, as the oldest `seqId` is its key (`D-259`).
  Why: batches are accepted in `seqId` order, and a spilled batch keeps its time while it is read back before any later batch enters memory; a clock that steps back shows a smaller age for a moment.
  Rejected: a second index by accepted time.
- **R-PRX-93** THE proxy SHALL find the batches that `R-PRX-24` and `R-PRX-25` compare through the chains of the user and the session and an index of the queued logouts and deletions by user and session, so the rules cost O(items of the batch × the queued batches that name the same user or session) and no longer scan the source cluster's queue.
- **R-PRX-94** WHEN `R-PRX-24` drops items from a queued batch that is not in delivery, THE proxy SHALL leave the batch in the chains of its original keys, and SHALL end the batch at once, completing its futures, when no item is left.
  Why: a batch that keeps its keys delivers a smaller body and ends sooner, and its successors wait a short time for a key it no longer needs, which is rare and costs less than rebuilding the chains; a batch with no item has nothing to deliver, and a wait on it would end only at its next poll.
- **R-PRX-26** (restated, 023) WHEN the proxy drops all items of a queued batch, THE proxy SHALL end the batch at once without delivering it (`R-PRX-94`), and count the dropped items per target cluster in the status.
  (The 003 text kept such a batch in the queue with its `seqId` and delivered it empty; 019 ends it instead.)
  The proxy counts the items that `R-PRX-24` drops from queued batches and those that `R-PRX-25` drops from an ingested batch as `droppedItems`; an ingested batch that `R-PRX-25` leaves without items is never queued, as for `R-PRX-84` ([Ingestion and nodes](ingestion-and-nodes.md)).
- **R-PRX-95** THE proxy SHALL give each queued batch in memory a future that completes with its end, and find for each hold key the latest queued batch with that key, which the ingest replaces and whose end does not clear a newer batch's entry.
  A held request (`R-PRX-19`), or a batch whose key a batch before it still holds, waits on one future only, of a batch that blocks it; when that completes, it checks its keys again and waits on the next blocking batch, or goes on.
  The hold asks the store for the future of the latest queued batch that names its keys, and the store completes it outside its lock (`D-257`).
  Why one future: waiting on all keys at once needs a join that costs O(k) per wake and can wait on futures that a later ingest replaced; one future at a time stays simple and still ends, as each wake follows the end of one batch.
  Why the store: it knows the batches and their ends; one future per batch costs an object per queued batch, which the heap holds.
  Rejected: a callback registered with the store, which would run under its lock; a future created only when a hold asks.
- **R-PRX-96** THE future of a batch SHALL complete only with the end of the batch, not with a failed attempt: while a batch retries, its successors that share a key stay blocked, and the order holds (`D-25`).
  A batch whose attempt failed leaves the ready set until its backoff has passed, and a timer then rechecks whether its target is ready: if it is, the batch rejoins the ready set; if not, it waits for the target's ready event, not for another timer, so a long outage costs no wake.
  THE proxy SHALL count the time that a batch has failed only while its target is ready (`R-DLV-5`) from the start of the batch's current ready stretch, without a scan of the queue.
  The store promotes the batches whose backoff has passed when it claims, and has no timer of its own (`D-260`).
  Why: the deliverer's timer and the delivery worker's tick call the claim already.
  Rejected: a scheduler per target.
- **R-PRX-97** THE proxy SHALL always make progress: each future completes on every end of its batch; nothing waits while holding the queue's lock or on a batch after itself in `seqId` order, so no cycle of waits forms; and a hold keeps its timeout and its bound of 1,000 held requests, so a missed event costs a timeout, not a stuck request.
  The futures complete on the Vert.x context of their waiter, so no callback runs on the writer's or the reader's thread of the spill or blocks the event loop.
  Every attempt of a delivery ends within `switchyard.delivery.request-timeout` with `complete` or `release` (`Deliverer`), and the store has no lease of its own, so a claim never outlives its attempt and needs no further end event.
  Every end of a queued batch, a delivery, a rejection, a give-up, a purge, the loss of the spill, a drop as superseded or emptied, goes through one method that removes it from all indexes and collects its future (`D-258`).
  Why: the indexes stay consistent, and every future completes, only if no path forgets one.
- **R-PRX-98** WHEN a hold times out or its request is cancelled, THE proxy SHALL mark its waiter as cancelled, which the future skips when it completes, and SHALL NOT remove it from the future at once.
  Why: the waiters that a future holds are bounded by the 1,000 held requests, each waiting on one future, and vanish when the future completes, so the lazy cleanup does not leak.
  Revisit: removing a cancelled waiter at once is an optimization for later, with its own list per batch.
- **R-PRX-99** A batch read back from the spill SHALL join the chains, the ready set and the map as it enters memory, and wait only on the entries there, never on a batch still on disk: memory holds the lowest `seqId`s of the target, so a batch on disk never comes before one in memory.
  The echoes of `R-PRX-27` and `R-PRX-83` and the batches for a cluster behind its spill (`R-PRX-82`) take their place in the chains as any batch queued after the batches already there, and the parked keys of `R-PRX-82` are not batches and join no chain.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-264` The store keeps its one lock for both targets until a measurement shows a cost.
  Why: with the indexes, each critical section is short, and a lock per target changes the operations that reach the other target's queue.
  Revisit: after the scaling test and a run with the spill's threads.
- `D-284` The oracle of `EventStoreEquivalenceTest` takes the bound of the failed batches and their clearing (`R-STA-25`, `R-PRX-107`).
  Why: they change what the store returns, not how it indexes, and the oracle compares behaviour (`D-261`).
- `D-290` The proxy drops the state and the methods that only tests read: the map of batches under synchronous delivery became a count per target, and the store's `hasOpen` went; the oracle keeps its own as a private method of its `blocking`.
  Why: the same rule as `D-281`, found by a scan for main methods that only tests call; the map was bounded by the batches in flight, so this simplifies and fixes no growth.
  Kept: the extension's counters of failed dispatches and guard timeouts, which its debug log reads, and accessors and hooks of a line each.

## Assumptions

- **A-77** The spill directory's disk writes and reads faster than the proxy ingests batches, so the reader catches up once the target takes batches again.
- **A-79** The indexes' memory, a few hundred bytes per batch and per key, is not counted in `switchyard.queue.memory-size`, which counts the batches' JSON bytes; it follows the number of batches in memory, so it stays small beside the batches at the default and is no concern at the small values that tests set.
- **A-81** The spill is scratch space that a restart of the proxy discards (`D-206`), so the format of its records may change without a migration.

## Verification

| Requirements | Verified by |
|---|---|
| `R-DLV-1` … `R-DLV-8` | `DeliveryTest`, `InMemoryEventStoreTest`; `R-DLV-2` and `R-DLV-5` with shared user IDs, session IDs and single-use key hashes |
| `R-DLV-5`, `R-DLV-15`, `R-DLV-16` | `DeliveryTest` (the maximum retry time counted only while ready, the rate limit, the resync body), `DrainingIT` step 7 |
| `R-DLV-9` | `ShutdownReportTest` (the counts per target and no line per batch), `FederatedUsersIT` (the line counts the discarded batches and a resync by the user's ID restores the password on `GREEN`) |
| `R-DLV-10` | `InMemoryEventStoreTest` (a batch that would pass the limit), `DeliveryTest`, `SpillTest` (the limits in force per target, the writer's bound on the files) |
| `R-DLV-14` | `DeliveryTest` (as many deliveries in flight as the concurrency) |
| `R-DLV-17`, `R-PRX-78` | `SpillTest` (order across memory, spill and back; claims), `DeliveryTest` (the retry time of a read-back batch) |
| `R-DLV-18` | `DeliveryTest` (the header is set and a `503` `apply_too_late` is retried), `ApplyIT` (a batch past its time while the user's row is locked answers `503` and changes nothing; the user's next batch applies) |
| `R-PRX-26` | `InMemoryEventStoreTest` |
| `R-PRX-36` … `R-PRX-38` | `InMemoryEventStoreTest`, `PurgeTest`, `OperatingIT` step 6 |
| `R-PRX-68`, `R-PRX-70`, `R-PRX-71`, `R-PRX-76`, `R-PRX-77`, `R-PRX-79`, `R-PRX-80` | `SegmentFilesTest` (record layout, segments of a small size, read up to the published end, delete after read, next segment created ahead, truncate after a failed write, tampered and swapped records, file modes), `SpillTest` (a store with a memory size of a few batches) |
| `R-PRX-69`, `R-PRX-86` | `SpillTest` (the writer's thread, the answer at the hand-off, a failed write counted as failed with its resync body, the 10,000 bound with a blocked writer), `IngestionTest` (the answer at the hand-off) |
| `R-PRX-72` … `R-PRX-75`, `R-PRX-81` | `SpillStartTest` (an unwritable directory refuses the start, leftover files deleted with the line, the free-space warning, the spill off) |
| `R-PRX-85` | `BehindSpillTest` (the key file and lost keys) |
| `R-PRX-106` | `SpillTest` (exact counts, oldest batch and purge range while spilling and reading back, and the peek's race), `SegmentFilesTest` (the peek and the authenticated header) |
| `R-PRX-105` | `SpillTest` (a full spill reads back without the counted bytes passing the maximum), `SegmentFilesTest` (a failed delete keeps the bytes counted and is retried) |
| `R-PRX-37` for the spill and the failed batches | `PurgeTest`, `ManagementLogTest` (the log line) |
| `R-PRX-107` | `FailedClearTest` (the token, the refusals, the answer, the log line and the verdict after the clearing) |
| `R-PRX-108` | `DeliveryTest` (the backoff from the count the claimed batch carries), `InMemoryEventStoreTest` (the count, and nothing left after a purge or a logout that empties the batch) |
| `R-PRX-91`, `R-PRX-92`, `R-PRX-94`, `R-PRX-99` | `InMemoryEventStoreTest`, `EventStoreEquivalenceTest` |
| `R-PRX-93` | `EventStoreEquivalenceTest` (logouts), `InMemoryEventStoreTest` |
| `R-PRX-95` … `R-PRX-98` | `InMemoryEventStoreTest`, `RequestHoldTest`, `DeliveryTest` |
| The cost of `R-PRX-91` … `R-PRX-93` | `EventStoreScalingTest` (`R-TST-10`) |
| The spill end to end | `SpillIT` (`R-TST-8`) |
| `R-DLV-20` | `DelivererTest`, `ResyncResourceTest` |
| `R-PRX-109` | `RouteRoutesTest` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the queue and the delivery (`R-DLV-1` to `R-DLV-8`), with `D-8`.
- [002](../specs/002-single-upgrade/spec.md) restated `R-DLV-2` and `R-DLV-5` for sessions, and added the shutdown's lines and the queue's limit (`R-DLV-9`, `R-DLV-10`), with `D-25` and `D-30`.
- [003](../specs/003-multi-node/spec.md) restated `R-DLV-2`, `R-DLV-5` and `R-DLV-9` for single-use records and revoked tokens (`CA-9`), and added the batch whose items were all dropped (`R-PRX-26`).
- [004](../specs/004-operating/spec.md) added the purge (`R-PRX-36` to `R-PRX-38`), with `D-83`.
- [005](../specs/005-completeness/spec.md) restated `R-DLV-9` for stored events.
- [009](../specs/009-hardening/spec.md) restated `R-DLV-5`, `R-DLV-8` and `R-PRX-36` for the maximum retry time and the answer after queueing (`CA-22`, `D-67`), and added the delivery's pool and log lines (`R-DLV-14` to `R-DLV-16`).
- [018](../specs/018-queue-spill/spec.md) added the spill (`R-PRX-68` to `R-PRX-81`, `R-PRX-85`, `R-PRX-86`, `R-DLV-17`) and restated `R-DLV-9`, `R-DLV-10` and `R-PRX-37`, with `D-131`, `D-206`, `D-222`, `D-224`, `D-225` and `D-233`.
- [019](../specs/019-queue-complexity/spec.md) added the indexes and the futures (`R-PRX-91` to `R-PRX-99`), with `D-256` to `D-260` and `D-264`.
- [023](../specs/023-review-findings/spec.md) added the fence of a timed-out apply and the bound during the read-back (`R-DLV-18`, `R-PRX-105`), and restated `R-PRX-26` and `R-PRX-71`, with `D-273`; the apply's side of the fence is `D-265` in [Apply and resync](apply-and-resync.md).
- [024](../specs/024-security-review/spec.md) added the summary of the spill, the clearing of the failed batches and the batch that leaves nothing behind (`R-PRX-106` to `R-PRX-108`), and restated `R-DLV-9`, `R-DLV-10` and `R-PRX-37` for the shutdown's counts and the bounded list of failed batches, with `D-279` to `D-281`, `D-284` to `D-287` and `D-290`.
- [026](../specs/026-durable-replication/spec.md) kept the queue for the proxy route and the drain, and handed a batch the proxy gives up to the source's outbox (`R-PRX-109`, `R-DLV-20`).
