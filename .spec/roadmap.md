# Roadmap

The milestones of Switchyard and the ideas for later ones, with the decisions behind them.
A feature's spec decides its scope; this page says what comes when, so work on one milestone does not implement anything from a later one.
Update it when a spec or decision adds, moves or completes a milestone (`R-DEV-11`).

## Done

- Milestone 1, the walking skeleton ([001](specs/001-walking-skeleton/spec.md)).
- Milestone 2a to 2e: correct for one real upgrade ([002](specs/002-single-upgrade/spec.md)), high risk ([003](specs/003-multi-node/spec.md)), operating ([004](specs/004-operating/spec.md)), completeness ([005](specs/005-completeness/spec.md)), and federated users and closing gaps ([006](specs/006-federated-users/spec.md)).
- Milestone 2f, security gaps: the proxy enforces the freeze on structural edits and on UMA permissions while Switchyard records ([015](specs/015-security-gaps/spec.md)).
- Milestone 2g, completeness: the proxy sends the forwarding headers of Keycloak's type, so it fits into existing setups and can be taken out again without reconfiguring Keycloak, and holds device and CIBA polls, bearer requests and requests to the admin APIs for a user ([013](specs/013-completeness/spec.md)).
- Milestone 2h, metrics: the items each node sends per type and capture state, also while asleep, and the size of each batch, on Keycloak's metrics endpoint, and the proxy's queue, delivery and replication lag on its management interface, with a dashboard and example alerts ([011](specs/011-metrics/spec.md)).
- Milestone 2i, queue spill: the queue of the cluster that serves no traffic spills to encrypted files beyond its memory, as scratch space, not persistence, and the writes of a cluster behind its spill are forwarded, parked for a resync or dropped by their kind ([018](specs/018-queue-spill/spec.md)).
- Queue complexity: indexes in the proxy's queue and a hold released by events instead of polling, so each operation costs O(1) or O(log n) with tens of thousands of batches in memory, and a span per hold that links to the batches it waits for ([019](specs/019-queue-complexity/spec.md)).

- Release: CI on every commit, and releases of the extension and the proxy as files and a container image, with checksums, signatures, SBOMs and provenance ([007](specs/007-release/spec.md)).
- Adoption: the user docs give each reader what they need to judge and use Switchyard without the code, the tests or the specs ([008](specs/008-adoption/spec.md)).
- Hardening: a preflight check before Switchyard acts, an actionable status page, logging and audit, a switch in one request and a forced rollback ([009](specs/009-hardening/spec.md)).
- A developer guide for contributors without the history ([014](specs/014-developer-guide/spec.md)).
- Slides as code for developer relations: a 3-minute elevator pitch, a 13-minute deck for decision makers and a 26-minute conference talk with a live demo, in the logo's style, built and exported in CI ([020](specs/020-slides/spec.md)).
- The cutover takes its values in a JSON body, as the capture and purge calls do; release 1.0 removes the query parameters, which log a warning until then (`R-PRX-89`, [022](specs/022-cutover-body/spec.md)).
- The findings of a code review: the target applies one user's batches in the proxy's order, a snapshot clears what the source cleared, the clocks gate the wake and the cutover, and one cutover request runs at a time ([023](specs/023-review-findings/spec.md)).
- The findings of a security review: the proxy's memory stays bounded by its options during a long spill, many failed batches and nodes that restart under new names, and its shutdown counts the batches it loses instead of listing them ([024](specs/024-security-review/spec.md)).
- Proxy packages by capability: the proxy's classes sit in one package per capability, so the code shows the boundaries of `.spec/capabilities/`, and a test refuses an import between them that the code map does not allow ([025](specs/025-proxy-packages/spec.md)).
- Durable replication: a failed send leaves an outbox entry in the cluster's own database that a relay sends later, on Keycloak 26.7 and later, and the clusters may send to each other directly while healthy, so the proxy carries no replication in the steady state ([026](specs/026-durable-replication/spec.md)).
- Orderly node departure: a Keycloak process that exits cleanly attempts to remove its report from the proxy, so it need not hold a switch or a direct route back ([029](specs/029-node-departure/spec.md)).
- Keycloak on a context path: the proxy takes Keycloak's relative path from the cluster URLs and reads a request's path below it, so logins by authorization code, the freeze, the blocked extension endpoints and the holds work when an ingress shares a host and passes the path on ([67026](specs/67026-context-path/spec.md)).

## Milestone 2, hardening: remaining parts

In this order, named by their specs rather than letters, so a change of order renames nothing (`D-209`, `D-235`):

- Login failures: brute-force detection replicated on Keycloak 26.8 and later, merged in the style of a CRDT (`L-38`, [016](specs/016-login-failures/spec.md)).
- Hold by requests in flight: a request waits while one for the same user or session is in flight to the other cluster (`L-37`, [017](specs/017-in-flight-hold/spec.md)).

## Not scheduled

Milestones:

- An outbox entry for every change, written in the transaction that makes it, so a node that dies between the commit and the dispatch loses nothing (`L-31`); it builds on the failure outbox of [026](specs/026-durable-replication/spec.md), which writes an entry only when a send fails.
- Proxy high availability: a data plane of several instances for the public traffic, and one instance for the control plane and the sequencer, with the data plane failing open to the drained-to cluster when that instance is lost during a drain ([027](specs/027-proxy-high-availability/spec.md)).
- A queue that survives the loss of the proxy's sequencer, and a highly available control plane, the step after [027](specs/027-proxy-high-availability/spec.md), for when an operator cannot accept losing the queue during a drain.
  The options for the queue are to replicate it to a follower, to have the extensions resend what the proxy had not acknowledged, or to accept that the drain fails and starts again.
  The control plane's leader is elected on the shared volume with atomic file operations (an atomic create or rename) and a heartbeat, never file locks, which are unreliable on network volumes, and its lease carries an epoch that the leader increments, as the clocks of the nodes and the volume differ.
  A first version states the shared volume as a precondition (ReadWriteMany on Kubernetes); later, each send carries the instance ID and the epoch, an extension that sees two instances with the same epoch reports it so the preflight check fails, and rejecting an older epoch (fencing) prevents two instances from sequencing at once.
  An outbox entry for a batch that the sequencer answered `queued` is probably not part of it: the relay sends the entity's state as it reads it later, which can overwrite a newer change that the sequencer would have ordered (`L-37`, `L-50`).
- Canary routing, where the proxy sends chosen traffic to the cluster that does not serve the rest, by client IP address, a cookie, a user ID or chosen session IDs, so a new version can be tried before the switch (`D-129`, [012](specs/012-canary/spec.md)).
- Capture of structural edits, one kind at a time, the first chosen by the answers on the [feedback page](../docs/feedback.md), for example clients or roles and groups, through wrapped providers and model proxies as in 2e, to shorten the freeze on structural realm, client, role and group edits (`C-14`, `D-105`).
  Clients are a good first kind: a new application, a changed redirect URI and a rotated client secret are edits that cannot wait for a window, and Keycloak writes a client's secret expiry itself at a login, which the freeze cannot refuse (`L-44`).
- A rehearsal of the migration on production data, which records `BLUE` and delivers to `GREEN` but never switches, with the freeze only reporting what it would refuse, so an operator de-risks the first switch without the users noticing ([028](specs/028-rehearsal/spec.md)).
- Superseded snapshots skipped in the queue, so it holds less and a target catches up faster after a spill ([018](specs/018-queue-spill/spec.md)): a `SESSION_SYNC` or `USER_UPSERT` is a full snapshot, and a later one of the same session in the same form, or of the same user, read under the race guard, supersedes the earlier ones for the same target.
  At ingest, the proxy drops the earlier snapshot from a queued batch not yet in delivery, as `R-PRX-24` does for logouts, so the memory fills later; on reading back from the spill, it skips a snapshot older than the latest queued for that session or user, kept in a map in memory of about 100 bytes per session or user, so a session refreshed every 5 minutes for 2 hours is delivered once instead of about 25 times; the spill's disk does not shrink, as segments are only appended.
  It needs a check that applying a snapshot loses nothing that an intermediate one carried, such as a removed client session, and a counter of superseded items for 011's metrics; a buffer of the last batches helps little, as a session's updates are minutes apart (user input).
- Phase 2, differential token and HTTP analysis: before the switch, the proxy shows where the new version behaves differently for the deployment's own realms, clients and mappers, so an operator finds a changed claim, a changed default or a changed error response before a user does.
  For token analysis, the proxy compares the claims of the tokens that both clusters issue for the same user and client, and ignores those that always differ, such as `iat`, `exp`, `jti` and the signature; for HTTP analysis, it sends a copy of a request to the cluster that does not serve and compares the responses, which it does not return to anyone.
  A copy may only go to requests that change nothing, such as userinfo, introspection and discovery, as the standby cluster gets its state through replication alone, and a login or a token request would create a session there.
  It complements canary routing: the comparison finds differences without involving users, and a canary lets chosen users find what a comparison cannot, such as a broken page in an application.
  Leave room for it, but do not implement it (`C-13`, user input).

Enhancements:

- A review of the user docs, the PRFAQ and the README against their semantic anchors (`D-239`), before, with or after the move to Antora in [010](specs/010-public/spec.md) ([021](specs/021-docs-review/spec.md)).
- Markers signed with an HMAC under a key the proxy keeps in memory, so a client cannot forge a route to the drained-from cluster (`D-132`, `TM-5`).
- User capture at a finer grain, per changed field or relation, to send less data, once the proxies of 2e prove reliable (`D-101`).
- `switchyard.*` options for every Quarkus property an operator needs, such as ports, TLS and tracing, so Switchyard can set opinionated defaults and validate them (`D-79`).

Ideas:

- Replication of authentication sessions and authorization codes, so a switch needs no draining; a spike decides first (`D-133`).
  Only one cluster serves at any time, so this would retire the drain's routing by markers, the protocol steps, signed markers (`D-132`), echoed sign-outs (`R-PRX-27`) and the holds of [013](specs/013-completeness/spec.md), and with them `L-16`, `L-34` and `L-37`.
  At the switch the proxy holds a new request only if it names a user, a session or an authentication session that a request in flight to the old cluster names, until that request has finished and its batches are applied, as the hold of [017](specs/017-in-flight-hold/spec.md) does, within the hold's timeout; other requests go on at once, so a long-running request delays only those for the same user or session, and neither cluster changes a user or session the other has just changed.
  The costs: a wrapped authentication session provider, which waits for the `unwrap` method of `KF-16`; a batch with a synchronous send for every step of every login; notes and authenticator state that may differ between Keycloak versions, so an unknown note restarts the flow; and replication that runs for a session's lifespan before a switch, as a login started before Switchyard woke has nothing replicated (user input).
- Routing fields encrypted deterministically under the item key, so single-use records can be resynced and the proxy's log holds no clear IDs (`D-179`); this also lets a cluster behind its spill park its changes of single-use records instead of dropping them (`L-40`).
- An endpoint that marks a proxy instance not ready, so an operator narrows several instances to one at the load balancer before waking Switchyard (`D-180`).
- Separate secrets for the extension and the proxy and for operators on the proxy's management interface, as they grant different capabilities (`D-181`).
- Replication of the state of Keycloak's workflows (`WORKFLOW_STATE`), with due steps run only on the cluster that serves, so a step neither runs twice nor goes missing after a switch (`L-28`).
- Replication of UMA permission tickets in steps, so sharing and approving need no freeze while Switchyard records: first the pending requests, created only and applied idempotently by resource, scope and requester, then approvals, then revocations; resources and user-managed policies stay frozen (`L-26`).
  Capture needs a wrapped permission ticket store, as the authorization store fires no events, and Keycloak creates a request in its own transaction after the grant's has rolled back; both are unverified.
- A proxy that merges an SSF poll from both clusters while the other one runs: it sends the poll's acknowledgments to both, which ignore the IDs they do not hold, and merges the two maps of security event tokens up to the receiver's maximum, since a token left out stays pending; each token keeps its own signature (`L-36`).
- The binding of an authentication session to its user, which the extension reports to the proxy while a switch runs, so the holds of [013](specs/013-completeness/spec.md) and [017](specs/017-in-flight-hold/spec.md) also cover login flows, such as a required action that changes the user while an administrator changes it on the other cluster.
  It needs a wrapped authentication session provider, and Switchyard wraps no further providers until Keycloak offers the `unwrap` method of `KF-16` (user input).
- Convergence of concurrent changes by `seqId`, so both clusters keep the same state when they change one user or session at once while draining (`L-37`): each cluster stores the `seqId` of the state it holds, the source after the proxy's answer under the race guard's lock, and the apply skips an older batch under the same lock.
  It needs a table of the extension's own with a schema migration, a `seqId` that never goes back after a restart of the proxy, and one more write per batch; the effort is large for what it brings, as Keycloak itself lets the last write win (user input).
- Convergence of concurrent user changes in the proxy, a cheaper step towards the above (`L-37`, `L-41`): when the proxy ingests a `USER_UPSERT` from one cluster while a `USER_UPSERT` or `USER_DELETE` of the same user from the other cluster is queued or in delivery for it, it drops the snapshot, as the race guard's lock shows it was read before the other change landed, so both clusters end with the change ingested first; a `USER_DELETE` is never dropped; the proxy counts and logs each drop with the resync line, as the dropped change is lost (review of [018](specs/018-queue-spill/spec.md)).
- Merging concurrent changes instead of replacing state, in the manner of CRDTs, for the data where a merge has a clear meaning, so both clusters keep both changes made while draining (`L-37`) or after a forced cutover (`L-32`); outside these windows only one cluster writes and the proxy orders the batches, so replacing state stays correct (user input).
  Single-use records, revoked tokens and stored events already merge as sets that only grow, and a logout wins over an older session snapshot without tombstones: the proxy drops a snapshot that a logout still in its queue supersedes, and while draining sends the logout back to its origin as well (`D-37`, `D-55`); a session's state cannot serve as a tombstone, as Keycloak deletes the row when the logout ends and a login into the session sets `LOGGED_IN` again.
  - Login failures, once replicated on 26.8 ([016](specs/016-login-failures/spec.md)): a wrapper of the model sends each transaction's calls as one change: the increments of failures, temporary lockouts and secondary failures as additions, `failedLoginNotBefore` and `lastFailure` as the larger value, the IP with the latest failure, and each clear or removal as a reset of the counts it read, so a failure that the other cluster recorded meanwhile survives; the model's interface needs no change.
    A merge does not run the brute-force protector's decisions again, so a merged count above the threshold locks only at the user's next failure, which decides from the merged counts.
    `clearFailures` stands both for a successful login and for a failure after the realm's maximum delta, which both merge as a reset.
  - User fields per field rather than per user, as the finer capture (`D-101`) sends them, so an administrator's change of the email and a user's required action on the other cluster both remain.
  - Role, group and required action memberships as sets whose additions and removals merge, instead of one cluster's list replacing the other's.
  - The client sessions of a user session merged by client, so a client session added on each cluster while draining remains, with `lastSessionRefresh` as the larger value.
  - Counters that only rise, the HOTP counter and the WebAuthn signature counter, as the larger value, so an older snapshot cannot lower them and let an old code or signature pass again.
  - Not a fit: a password or a secret, where the last write wins, and whether a user is enabled, where a disable should win by rule.
  The cost: Keycloak stores state, not operations, so each item needs the changes in the capture or a value per cluster, and a read, merge and write on apply under the row lock (`D-99`).
- A small load script for the sandbox, `dev/Load.java`, run with `java` as a single file: it logs users in and out, or refreshes their tokens, through the proxy at a given rate per second, and prints the rate, the errors and the 50th and 99th percentiles of the latency, so a contributor sees the spill, the delivery and the hold under steady traffic (user input).
  It uses about ten users of the sandbox by default, as the hold and the per-key ordering serialize one user's requests, and `--users 1` shows that worst case; the load driver of `keycloak-benchmark` remains the tool for real load tests.
- Queue options sized as heap, so the number an operator sets is the heap the proxy uses, without the operations guide's 1.6 times the JSON plus 40 MB per cluster (`R-DOC-52`), and a check at start against the JVM's maximum heap (user input).
  The batches waiting for the spill's writer need room of their own, as the memory of a cluster that spills stays full while it takes no batches; today they are bounded by 10,000 batches (`R-PRX-86`), not by bytes, while a batch may have up to 16 MB.
  Unknown: how much room the writer needs, as 018 measured stalls of up to 215 ms, a backlog of about 70 KB at the guide's example rate; whether a large window in memory helps a cluster that spills, as only `switchyard.delivery.concurrency` batches are in flight; and how long a cluster that does not spill should ride out an outage with its `switchyard.queue.memory-size`.
  Gauges of the largest bytes in memory and waiting for the writer per target, read in the sandbox's load runs and from early users, would give the numbers first; whether it becomes a feature of its own or a step of the queue's capability is open.
- The public repository's ideas ([010](specs/010-public/spec.md)).

## Not planned

Rolling updates of the proxy and several proxy instances while Switchyard records; the proxy runs as a single instance then, and is replaced, or runs as several instances, only while Switchyard sleeps (`D-60`, `D-130`).
