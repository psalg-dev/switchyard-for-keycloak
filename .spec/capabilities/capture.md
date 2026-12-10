# Capture

Status: living; moved from the specs 001 to 006, 009, 011, 023, 026 and 029 (`D-278`).

This is the current contract of how the Switchyard extension records the changes on the cluster where they happen and sends them to the proxy or, on the direct route, to the other cluster: the capture state and the per-node reports, the capture context of a transaction and its dispatch after the commit, the race guard, and what the extension captures from events, from the wrapped user provider, its user models and federated storage, from the single-use store, the revoked tokens and the event store.
Its code home is the module `switchyard-spi`: the packages `org.keycloak.switchyard.spi.capture` (the capture context, the capture switch, the dispatcher, the guard, the node reporter and the listener for session rows), `org.keycloak.switchyard.spi.user`, `org.keycloak.switchyard.spi.singleuse` and `org.keycloak.switchyard.spi.events` (the wrappers), and the entry point `org.keycloak.switchyard.spi` (the event listener's factory and the configuration); the proxy's side of the capture state is its `CaptureMonitor` and its node reports in `switchyard-proxy`.
It collects the capture requirements (`R-CAP-*`, and the `R-SPI-*` that record and dispatch) of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [009](../specs/009-hardening/spec.md), [011](../specs/011-metrics/spec.md), [023](../specs/023-review-findings/spec.md), [026](../specs/026-durable-replication/spec.md) and [029](../specs/029-node-departure/spec.md), as they hold now, with the latest restatement of each, and `R-SML-3` of 009.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-SPI-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Every change to users, sessions, single-use records, revoked tokens and stored events that a cluster commits while Switchyard records reaches the proxy before the client sees the answer, in the order in which the cluster committed it, and nothing else does.
A cluster that sleeps captures nothing and keeps nothing of Switchyard in its database, so an operator wakes Switchyard for a migration and lets it sleep afterwards.
The capture never changes what Keycloak does: a failed dispatch costs the request nothing but an outbox entry that a relay sends later, or, on Keycloak 26.6, a `WARN` line with the resync that repairs it.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who wakes Switchyard before cloning a database, the [on-call SRE](../personas.md#on-call-sre), who reads a failed dispatch's `WARN` line, and the [team with custom extensions](../personas.md#team-with-custom-extensions), whose providers the wrappers must not change.

## Scope

In scope: the capture state of the extension and the proxy and the per-node reports, the configuration the capture needs, the capture context and its dispatch, the race guard, the capture from events, from the wrapped user provider, its user models and the wrapped federated storage, from the single-use store, the revoked tokens and the event store, the contents of the user and session items the extension reads, and the encryption of the items it sends; the failure outbox with its relay and its dead letters, and the direct route with the node's check of the other cluster and its counts of direct sends.

Out of scope:

- The envelope, the item types and their fields as they travel, which [Wire format](wire-format.md) holds.
- The apply of a batch on the target and the resync, which belong to the apply and the resync (`R-APL-*`, `R-RSY-*`).
- The metrics and the traces of the capture, which [Observability](observability.md) holds, including the dispatch failure's counter (`R-SPI-12`, `R-MET-6`).
- The ingestion, ordering and delivery of a batch in the proxy (`R-ING-*`, `R-DLV-*`).
- Login failures, which wait for Keycloak (`L-38`, `KF-16`, `D-208`); [016](../specs/016-login-failures/spec.md) is a draft.
- Structural edits, such as clients, which Switchyard freezes (`C-14`); their capture is a later idea (`D-105`).

## Requirements

### Capture state (extension)

- **R-CAP-1** (restated, 009) WHEN the extension receives an authenticated request on its capture endpoint with a capture state that differs from the stored one, THE extension SHALL store `RECORDING` with the current time as the capture record in `SERVER_CONFIG`, or remove the record for `SLEEPING`, notify the other nodes of its cluster, and respond with its capture report.
  Why remove it: a sleeping cluster then keeps nothing of Switchyard in its database, and removing Switchyard is to let it sleep and take the extension out; a `SLEEPING` record of an earlier release stays until the next wake replaces it and the next sleep removes it.
  Why one record without an epoch: the last write wins, as the proxy runs as a single instance and a restarted proxy adopts what the clusters report (`D-71`); one capture state for both clusters under a key that names no cluster, so a cluster started on a clone of a recording cluster records from its first request (`D-72`).
  Rejected: an epoch with compare-and-set, and a capture state per cluster with the clone starting asleep (`D-14`).
  Revisit: if several proxies or writers appear.
  Why the notification: the node notifies its cluster with Keycloak's `ClearCacheEvent` under the task key `switchyard-capture`, and each node re-reads the record, which stays the only source, because Keycloak 26 gives providers no supported way to register a schema for cluster events (`D-74`).
  Rejected: an event type of Switchyard's own; the refresh interval alone, which is too slow to wake.
  Revisit: if Keycloak lets providers register cluster event types, or stops registering `ClearCacheEvent`.
- **R-CAP-2** WHEN a node starts, THE SPI SHALL read the capture record before Keycloak serves requests; WHEN it receives the notification of `R-CAP-1`, it SHALL read the record again; and it SHALL read it again at least every capture refresh interval.
- **R-CAP-3** WHILE a node's capture state is `SLEEPING`, THE SPI SHALL capture nothing, send no batches and take no guard, and still apply the batches it receives.
  Why: the node keeps its capture state in one volatile field that the `Dispatcher` exposes as `recording()`, and every capture entry point returns at once while it is `false`, since every capture path already takes the dispatcher; the listener factory reads the record in `postInit` with `ServerConfigStorageProvider` and `ClusterProvider` in `dependsOn`, which runs the schema update first (`D-75`).
  Rejected: a check per listener and wrapper; a read on `PostMigrationEvent`.
  Revisit: when a capture path is added that does not take the dispatcher.
- **R-CAP-4** (restated, 009) WHEN the database has no capture record, THE extension SHALL sleep, so a new installation sleeps until the proxy wakes it.
- **R-CAP-5** (restated, 009) WHEN the extension receives an authenticated `GET` on its capture endpoint, THE extension SHALL respond with its capture report, where the age of a stored record is measured by the node's own clock, and a sleeping cluster reports no record and no age.
  Why the endpoint: `GET` and `POST /realms/master/switchyard/capture` on the existing realm resource, with the apply endpoint's bearer secret, and other realms answer `404`, because the state is installation-wide, `master` always exists, and the resource brings the authentication and the proxy's public block of `/realms/*/switchyard*` (`D-73`).
  Rejected: a path under every realm; a management-interface endpoint, for which Keycloak has no SPI.
  Revisit: if Keycloak offers provider endpoints on its management interface.
- **R-CAP-6** IF a capture request has a missing or wrong secret, THEN THE SPI SHALL respond `401` (`C-11`).
- **R-CAP-12** WHEN a node acts on a capture state, at its start, after the cluster event of a change and at each capture refresh interval, THE extension SHALL send to the proxy's management interface, authenticated with the shared secret, its per-node report: its node name, its capture state, the name of its cache cluster, its view of the cache cluster with the view's ID and its members, the cache clusters that share its database with their members, and the facts of `R-PRE-7`, with its clock at sending.
  Why: a node follows a change within a second, but nothing shows it today, so the guides ask the operator to wait a full capture refresh interval to cover a lost event; the views name the nodes to expect, which the reported states alone cannot.
  Why each node pushes: the proxy reaches only one node per request behind a cluster's load balancer (`D-171`).
  Rejected: the proxy polling each node, which needs each node's address; one node collecting the reports through Keycloak's cluster, which fails in a split.
  Revisit: if the reports' load on the proxy shows in its metrics.
- **R-CAP-13** THE extension SHALL take the node name from Keycloak's node info and the view from the transport of its embedded cache manager, whose members carry the same names; WHERE a node has no transport, with the local caches of a single node or only an external Infinispan, it SHALL report itself as the only member, and the advice falls back to waiting one capture refresh interval.
- **R-CAP-14** THE extension SHALL read the cache clusters that share its database, and their members, from Keycloak's membership table `JGROUPS_PING`, read-only, ignoring rows older than 60 seconds; WHERE the table has no column `last_update`, as in 26.6, or no rows, as with a discovery other than JDBC_PING, it SHALL report only its own cache cluster.
  Why the table: with multi-cluster v2 (the feature `stateless`), several Keycloak clusters, each with its own cache cluster, share one database, and `BLUE` or `GREEN` is then all of them behind the one URL the proxy knows; no Keycloak API lists the other cache clusters.
- **R-CAP-19** WHEN a configured Keycloak process shuts down orderly, THE extension SHALL attempt to notify the proxy of that process's departure, including when the process has no cache cluster.
  The attempt SHALL be bounded and a failure SHALL NOT prevent Keycloak from shutting down.
  Why: an import process can report independently of the serving node and then exit, leaving no shared cache view that can report its departure.
- **R-CAP-21** WHEN sending an orderly departure, THE extension SHALL make a bounded best-effort attempt to let in-flight work and earlier node-report requests finish, and SHALL still attempt the departure if they have not finished within that bound.
  Why: node reports are periodic, not a transactional record of work, so the maintainer accepts a departure concurrent with either request rather than requiring an indefinite wait (`D-310`, user input).
  An earlier report may arrive after the departure and temporarily reappear; a later report from another process or the existing silent-node and removal rules address it.
  Rejected: indefinite waiting; an immediate departure without a chance to finish; tombstones and persistent ordering for arbitrarily late messages.
  Revisit: if a deployment observes delayed reports after departure or needs a stronger guarantee.

### Capture state and node reports (proxy)

- **R-CAP-6719** WHEN the proxy answers a node's report later than 1 second after the node stamped its clock, THE extension SHALL send its report once more at once, but not again after that second report.
  Why: the proxy cannot tell a report that waited in its socket while it stalled, such as in a long garbage collection, from a node whose clock is behind, so it reads the wait as a clock difference and refuses the preflight check, a wake and a cutover with `CLOCK_DIFFERS` until the next report, a capture refresh interval later; 1 second is half the proxy's tolerance, and the second report reaches a proxy that answers again (the `CLOCK_DIFFERS` of `PreflightIT` on CI after `CaptureIT` paused the proxy).
  Rejected: a test that only refreshes the reports after it pauses the proxy, which leaves operators the wait; a wider tolerance, which hides real clock differences; the proxy stamping a report when it reaches its socket, which a stalled proxy cannot do.
- **R-CAP-7** WHEN the proxy receives an authenticated `POST /q/switchyard/capture` with a capture state, THE PROXY SHALL write it as the desired capture state to the state file (`R-PRX-31`), send it to the capture endpoints of both clusters, and respond with the capture status of both clusters.
- **R-CAP-8** WHILE a cluster reports a capture state that differs from the desired one, or cannot be reached, THE PROXY SHALL send the desired capture state to the cluster again with backoff until the cluster stores it, so a cluster that starts later receives it.
- **R-CAP-9** THE PROXY SHALL read each cluster's capture report when it starts, after each capture change, and at least every capture refresh interval.
  Why: the proxy's `CaptureMonitor` reads each cluster's capture report on the readiness monitor's tick, posts the desired state with the delivery's backoff while a cluster differs or does not answer, and the capture change posts to both clusters at once; the report comes from memory, so the request is cheap, and the cutover checks readiness and capture state equally fresh without a new option (`D-78`).
  Rejected: polling at the reported refresh interval.
  Revisit: if the requests show up in Keycloak's load.
- **R-CAP-10** IF a capture change is requested while the mode is draining, THEN THE PROXY SHALL reject it with `409` and the reason.
- **R-CAP-11** (restated, 009) IF a cutover is requested and a cluster does not report `RECORDING`, or a member of a reported view of either cluster does not report `RECORDING` or has not reported, THEN THE proxy SHALL refuse it with `409`, naming the cluster and the nodes (`C-9`); a cutover with a cluster that sleeps is refused too, because nothing was captured for the other one (as `CutoverCheck` does; before this, the text said "while Switchyard records"); today it refuses only while the node that answers the capture report does not record.
- **R-CAP-15** (restated, 029) WHEN the proxy receives a per-node report, THE proxy SHALL keep it in memory until a newer one of the node replaces it, an orderly departure removes it (`R-CAP-20`), or the rules of `R-STA-26` remove it, and count a node whose last report is older than two capture refresh intervals as not reporting; IF the report has a missing or wrong secret, THEN it SHALL answer `401` and keep nothing.
- **R-CAP-16** THE status SHALL show per cluster, grouped by cache cluster, how many nodes record out of all the members of the reported views, and a cache cluster that shares the database but from which no node has reported as not reporting; THE authenticated status JSON SHALL name the members that have not reported or report another state.
  Why the names only in the status JSON: node names can be internal host names, and the page needs no credentials (`D-84`).
- **R-CAP-17** WHEN the nodes of one cache cluster report different views, THE status SHALL show that cache cluster as split, the status JSON with the nodes of each view, and the advice SHALL say not to clone or switch until it has merged; different views of different cache clusters are expected.
- **R-CAP-18** THE proxy SHALL keep in its state file when the capture state last changed, and the status SHALL show it as recording or sleeping since that time; after a wake, the advice SHALL say to clone a cluster's database once all its members record, or, without views, once one capture refresh interval has passed; after a sleep, it SHALL say that removing the proxy is safe once Keycloak's login timeout has passed since then.
- **R-CAP-20** WHEN the proxy receives an authenticated orderly departure, THE proxy SHALL promptly remove the node report only if it belongs to the departing process, from the status and from the checks that use node reports, without changing the accumulated direct-send totals of `R-STA-34`.
  A node that another live report still names as a member SHALL remain subject to the existing checks for an expected node that has not reported.
  The departure is a marked node report with the process UUID on the existing authenticated endpoint (`D-309`).
  The proxy incorporates the final counts under the existing sequence and checkpoint rules before removing a matching report; a duplicate or mismatched departure does not count them again.
- **R-CAP-22** IF a departure is not received, THEN THE proxy SHALL retain the existing treatment of a node that stops reporting, including the silent-node timeout and removal by the rules of `R-CAP-16` and `R-STA-26`.
  IF a departure has a missing or wrong secret, THEN THE proxy SHALL reject it and change no node report.

### Configuration

- **R-SPI-16** (restated, 009) IF the extension has no shared secret, no cluster name or no proxy URL configured, THEN THE extension SHALL capture nothing, reject every apply request and log one `WARN` at startup that names the missing options (`C-11`, `R-CFG-3`); `R-CFG-8` covers the encryption key.

### Capture context and dispatch

- **R-SPI-8** (restated, 023) THE SPI SHALL only record capture targets during the triggering transaction, and read the model data and serialize the batch after the commit, in the transaction of the race guard (`R-SPI-28`, `CA-8`); only the user ID of a session that an administrator removes is read before the commit, from the session's stored row (`R-SPI-21`, `D-21`).
  Why: the restatement in 009 left out the lookup of `D-21`, which the code and the architecture guide keep, as the row is gone after the commit.
- **R-SPI-9** WHEN the same entity is captured more than once within one transaction, THE SPI SHALL keep one item with the latest state at the position of its first capture, and keep each `USER_UPSERT` ahead of any `SESSION_SYNC` for the same user (`C-4`).
- **R-SPI-10** WHEN the triggering transaction commits and the batch is not empty, THE SPI SHALL send the batch as one HTTP `POST` to the proxy's ingestion endpoint synchronously, before the client receives the response, with the configured dispatch timeout (default `300ms`).
  Why: Keycloak commits before it writes the response, verified in `CloseSessionFilter` (`D-5`), and answers only after the after-completion callbacks have run (`A-63`).
- **R-SPI-11** WHEN the triggering transaction rolls back, THE SPI SHALL discard the batch without sending it.
- `R-SPI-12`: a dispatch that fails, times out or is rejected lets the request complete, logs one `WARN` line and is counted; [Observability](observability.md#extension) holds its text, next to the counter of `R-MET-6`.
- **R-SPI-25** (restated, 005) WHEN a dispatch fails (`R-SPI-12`), THE SPI SHALL include in its `WARN` line the request body of a resync (`R-RSY-1`, `R-RSY-5`, `R-RSY-6`) that covers every user, session, revoked token and stored event of the batch, and the single-use key hashes and expiry times of its single-use records, without credential material, single-use keys, notes, or the details, IP addresses or representations of stored events.
- **R-SPI-45** WHEN the SPI builds a batch, including a resync batch, THE SPI SHALL set `sourceVersion` to the Keycloak version of its node (`D-65`).
  Why: the SPI that applies the batch can then decide on conversions between versions, like the one for single-use objects, while only the proxy saw the source's version before; the header `Switchyard-Keycloak-Version` stays for the proxy's status (`D-65`).
  Rejected: the proxy forwarding the header on delivery, which ties the version to the transport instead of the batch, and is lost for a batch that a later JDBC queue stores.
- **R-SPI-4**, **R-SPI-5** and **R-SPI-59**, the guard that keeps an apply from being captured again (`C-7`), live in the [apply and resync capability](apply-and-resync.md).
- **R-SPI-13** (withdrawn) WHEN the SPI prepares a batch, THE SPI SHALL take a JVM-local lock for each of the batch's user IDs, in a fixed order, before reading any snapshot, and release them only after the proxy has acknowledged the batch, the dispatch has failed or timed out, or the transaction has rolled back (`C-3`).
  Removed in 003: the guard replaces the JVM-local user locks (`D-31`).
- **R-SPI-14** (withdrawn) WHEN two transactions on the same node capture the same user, THE SPI SHALL send their batches in the order in which they read their snapshots, so that the later snapshot receives the higher `seqId` (`C-3`, `C-4`).
  Withdrawn in 009: the row locks of the race guard replace the lock per user on one node (`D-31`).
- **R-SPI-15** (withdrawn) IF a capture waits longer than the dispatch timeout for a user lock, THEN THE SPI SHALL proceed without the lock, log one `WARN` and increment a lock-timeout counter (`C-5`).
  Withdrawn in 009: `R-SPI-31` covers a lock that times out (`D-31`).

### Race guard

- **R-SPI-28** (restated, 006) WHEN the transaction that captured a batch has committed, THE SPI SHALL start a new transaction, lock the stored rows of the batch's users, first the rows in `USER_ENTITY` in ID order, then, for users without import, the federated user rows in ID order, and then those of its online and offline sessions in ID order, without waiting (`D-38`), read the users' and sessions' snapshots in that transaction, send the batch, and end the transaction only after the dispatch has completed, failed or timed out (`CA-8`, `D-29`, `D-99`, `D-116`).
  Why a lock of the rows: the spike measured the race, a password change racing a profile update differed in 50 of 50 runs and a logout racing a refresh in 2 of 50, and the prototype removed every difference (`D-29`).
  Why always on: production clusters with one node are rare, and the row lock also orders the batches of one node, so one mechanism is simpler than two, and the guard replaces the JVM-local user locks of `D-6` (`D-31`).
  Rejected: off by default as an option for clusters with more than one node; a switch with a measurement of the cost; keeping the JVM-local locks for unguarded batches (`L-18`).
  Revisit: with a switch if users report that the guard slows logins or refreshes.
  Why the federated user row: `JpaUserFederatedStorageProvider.createIndex` inserts the row of `FEDERATED_USER` before every write to federated storage, and Keycloak deletes it only with the user, the provider or the realm, so one row per user serializes only that user's changes and needs nothing that Switchyard creates; a `USER_DELETE` whose row is already gone is guarded like a stored user's delete (`D-99`, `A-49`).
  Rejected: a fixed set of lock rows in `SERVER_CONFIG`; a table of Switchyard's own; the user's session rows with a fallback to the provider's `COMPONENT` row; the `FED_USER_*` and `BROKER_LINK` tables, which hold several rows per user or none.
  Revisit: if a write to federated storage reaches a snapshot without creating the row, or when `FederatedUser` or `JpaUserFederatedStorageProvider.createIndex` change (`C-2`).
  Why this order: locks that do not wait cannot deadlock across the groups, and the existing query stays unchanged (`D-116`).
  Rejected: one ordered sequence across both tables.
  Revisit: if the locks start to wait (`D-38`).
  Why the session provider first: before it enlists its after-completion step, the SPI creates Keycloak's user session provider (`session.sessions()`), so the `InfinispanTransactionProvider` that writes persistent sessions commits first, and the guard never reads a session before Keycloak has written it (`D-62`, `A-35`).
  Rejected: relying on the order of the flows, which already touched the session provider first.
- **R-SPI-29** WHEN none of a batch's users and sessions has a stored row, THE SPI SHALL send it unguarded with the `unguarded` flag and count it.
  This happens for users of a user federation without import, which have no stored row (`A-33`), when the batch names none of their live sessions.
- **R-SPI-30** THE SPI SHALL take the lock through JPA with a pessimistic write lock that does not wait, and retry it with backoff and jitter until the dispatch timeout has passed since the commit.
  Why: the guard runs after the commit in a new transaction per attempt and locks with a JPQL pessimistic write lock that does not wait, retried with backoff and full jitter; NOWAIT never blocks a Keycloak thread and cannot deadlock, and JPQL is portable across Keycloak's databases (`D-38`).
  Rejected: a lock timeout above zero, which is not portable; the spike's native SQL.
- **R-SPI-31** IF the SPI cannot take the lock before the dispatch timeout, THEN THE SPI SHALL read the snapshots and send the batch without the lock, set the `unguarded` flag, log one `WARN` line with the identifiers and the resync request body of `R-SPI-25`, and count it (`C-5`).
- **R-SPI-32** WHEN the SPI reads a snapshot under the guard and the user or session no longer exists, THE SPI SHALL drop that item, unless the item records a removal that the capturing transaction made, which it sends as captured.
- **R-SPI-43** (restated, 005) WHEN all items of a batch are single-use records, revoked tokens or stored events, THE SPI SHALL send it without a lock and without the `unguarded` flag, because it carries only the state that its transaction captured and names no user or session, and a stored event is immutable once Keycloak writes it, so no later write can overtake it; a batch with a removal or a logout takes the lock, so it is sent after every snapshot read before its commit (`A-34`, `D-37`, `CA-17`).

### Sessions from events

- **R-SPI-1** (restated, 006) WHEN a `LOGIN` or `CODE_TO_TOKEN` event succeeds in any realm, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch, and no user item (`D-100`).
  Why events: the SPI captures from user and admin events into the transaction's `CaptureContext` (`D-20`); the listener is global (`isGlobal()`), so Keycloak sends it the events of every realm, because the proxy routes every realm and a realm left out would lose its sessions at the switch; realms must not list `switchyard`, as Keycloak rejects a realm's events configuration that names a global listener (`D-27`).
  Rejected: enablement per realm; an option that excludes realms.
  Revisit: if an operator needs to exclude a realm.
  Why no user item: the wrapped user provider, the wrapped federated storage and their user models sit under every local write, so the other user capture paths only repeated what they capture; events stay for sessions, single-use records, revoked tokens and stored events, with fewer and smaller batches, no user row lock at a login or refresh and less credential material in transit (`D-100`).
  Trade-off: a login no longer heals a lost user change; the dispatch failure's `WARN` line names its resync.
  Rejected: keeping the event paths as a safety net, which keeps their cost and their internal wrapper.
  Revisit: if a check finds writes outside the proxies.
- **R-SPI-2** WHEN a `REFRESH_TOKEN` event succeeds, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch.
- **R-SPI-3** WHEN a `LOGOUT` event succeeds, THE SPI SHALL add a `SESSION_LOGOUT` for the event's session ID and user ID to the current transaction's batch.
- **R-SPI-23** WHEN a `CODE_TO_TOKEN` or `REFRESH_TOKEN` event succeeds for an offline token, THE SPI SHALL add a `SESSION_SYNC` with the offline flag for the event's offline session, in addition to what `R-SPI-1` and `R-SPI-2` capture for the online session, and a `SESSION_LOGOUT` for the online session instead if it no longer exists (`A-23`).
- **R-SPI-20** (restated, 006) WHEN an administrator signs a user out of all sessions, THE SPI SHALL add a `USER_LOGOUT` for that user to the current transaction's batch; the new not-before time reaches the batch through `R-SPI-56` or `R-SPI-61`.
- **R-SPI-21** WHEN an administrator removes a single user session, online or offline, THE SPI SHALL add a `SESSION_LOGOUT` with that session's ID and offline flag to the current transaction's batch, and the session's user ID if the SPI can find it.
  The admin event names only the session, so the SPI reads the user ID from the session's stored row, which still exists until the commit (`A-20`); with online sessions kept only in memory there is no such row, and the batch is ordered by the session ID alone (`C-8`).
  Why: the user ID is resolved from the stored row before the commit and left empty when there is none, and the batch always declares the session ID (`D-21`).
- **R-SPI-22** (restated, 006) WHEN a grant is revoked, by the user with `REVOKE_GRANT` from the account console or by an administrator who removes a user's consent, THE SPI SHALL add a `GRANT_REVOKE` with the user ID and client ID to the current transaction's batch, with the `online` flag of the 002 spec; the removed consent reaches the batch through `R-SPI-56` or `R-SPI-61`.
  The `GRANT_REVOKE` carries an `online` flag when, at the end of the transaction, no online user session of the user has a client session of that client, because Keycloak then also signed the user out of that client (002).
- **R-SPI-26** WHEN a `REVOKE_GRANT` event succeeds for a revoked token, which the event's refresh token ID tells apart from a revoked grant, THE SPI SHALL add for the event's session, in both its online and its offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`.
- **R-SPI-27** WHEN a `LOGOUT` event with the `revoked_client` detail succeeds, which ends a user's sessions of one application in the account console, THE SPI SHALL add for the event's session, in both its online and its offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, because the event does not say the form and Keycloak may only have detached the client (`L-10`, `KF-11`).
- **R-SPI-33** WHEN a `REFRESH_TOKEN` error event reports a refresh token that exceeded its allowed reuse, THE SPI SHALL add a `SESSION_SYNC` for the event's session, in the form of the refresh token, to a batch of its own, and send it as for a successful event (`L-9`, `KF-12`).
  Why: the error event commits before the request ends and before Keycloak's after-rollback detach, so the listener hands the session target to the request's listener provider through a per-thread list, and that provider sends it under the guard from `close()`, after the detach (`D-44`).
  Rejected: capturing in the event's transaction, which sends the state before the detach; a timer, which keeps no order.
- **R-SPI-51** WHEN a `CLIENT_LOGIN` event succeeds and Keycloak stores its user session, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch, as the capture of `REFRESH_TOKEN` already does for its later refreshes (`D-86`).
  Why: the capture of `REFRESH_TOKEN` already replicates these sessions after their first refresh, so closing the gap before it costs little; the user snapshot carries no service-account link (`D-86`, `A-44`).
  Rejected: dropping the support as a limitation, which leaves a first refresh token failing after a switch; carrying the service-account link in the snapshot, which matters only when the target lacks the user, and `C-14` freezes the clients that own these users.
  Revisit: when Keycloak removes the setting that stores these sessions; the capture then becomes dead code.
  Why the detail: the SPI captures a `CLIENT_LOGIN` only when the event has the detail `refresh_token_type`, because Keycloak issues a refresh token exactly when it stores the session, so transient tokens create no capture context and take no lock (`D-91`).
  Rejected: the client's setting; reading the session after the commit.
- **R-SPI-52** WHEN a `CLIENT_LOGIN` event succeeds and its user session is transient, THE SPI SHALL add nothing for it.
- **R-SML-3** WHEN a request changes the state or the notes of a user session that Keycloak stores in its database, or the action of one of its client sessions, THE extension SHALL send the user session with its state after the request's transaction and before the response, unless the request's batch already sends it, so a logout started on one cluster continues on the other, also after draining ends.
  Why: Keycloak fires no event when a front-channel or brokered logout starts (`KF-17`), so a Hibernate listener that the extension adds to Keycloak's persistence unit sees each update of a user session's row and its client sessions' rows, and Switchyard's event listener sends a `SESSION_SYNC` in a batch of its own when the request's Keycloak session closes; the apply marks its thread so its writes are not sent back (`C-7`, `D-184`).
  Rejected: a wrapped `UserSessionProvider`, as Keycloak casts the default session provider to its own class (`KF-16`); proxies of the session models as for users, as Keycloak casts them to its own adapter; comparing timestamps too, which change with every refresh.
  Sessions kept only in memory have no rows and keep `L-34`.
  Revisit: with the replication of authentication sessions (`D-133`), `KF-16` or `KF-17`.
- **R-SPI-17** (withdrawn) WHEN an admin event succeeds that creates, updates or acts on a user, or changes a user's credentials, role mappings, group memberships, organization memberships, organization group memberships, identity provider links or consents, or WHEN Keycloak publishes a model event for a user that joins or leaves a group or an organization, is granted or loses a role, or gains or loses an identity provider link, THE SPI SHALL add a `USER_UPSERT` for that user to the current transaction's batch.
  Withdrawn in 006: the SPI no longer adds user items for admin events or model events (`D-100`).
- **R-SPI-18** (withdrawn) WHEN one of the user events `REGISTER`, `UPDATE_PROFILE`, `UPDATE_EMAIL`, `VERIFY_EMAIL`, `VERIFY_PROFILE`, `UPDATE_PASSWORD`, `UPDATE_TOTP`, `REMOVE_TOTP`, `UPDATE_CREDENTIAL`, `REMOVE_CREDENTIAL`, `RESET_PASSWORD`, `FEDERATED_IDENTITY_LINK`, `REMOVE_FEDERATED_IDENTITY`, `FEDERATED_IDENTITY_OVERRIDE_LINK`, `IDENTITY_PROVIDER_LINK_ACCOUNT`, `GRANT_CONSENT`, `UPDATE_CONSENT`, `CUSTOM_REQUIRED_ACTION`, `EXECUTE_ACTION_TOKEN` or `USER_DISABLED_BY_PERMANENT_LOCKOUT` succeeds, THE SPI SHALL add a `USER_UPSERT` for the event's user to the current transaction's batch.
  Withdrawn in 006: the SPI no longer adds user items for user events (`D-100`).
- **R-SPI-42** (withdrawn) WHERE Keycloak's user cache is disabled, which is always the case with the `stateless` feature (`A-32`), WHEN a `REFRESH_TOKEN` event occurs, THE SPI SHALL add a `USER_UPSERT` for the user before the `SESSION_SYNC`, as a stop-gap where invalidations are missing (`D-35`).
  Withdrawn in 006: the SPI no longer adds user items for refreshes (`D-35`, `D-45`, `D-100`).

### Item contents

- **R-SPI-6** WHEN the SPI builds a `USER_UPSERT`, THE SPI SHALL include the user ID, username, email, email-verified flag, first name, last name, enabled flag, creation timestamp, not-before time, federation link, all stored attributes, required actions, all stored credentials in the user's order (ID, type, user label, created date, `secretData`, `credentialData`), identity provider links (alias, user ID, username, stored token), the names of directly assigned realm roles, directly assigned client roles by client ID and role name, group memberships by group path without organization groups, organization memberships by organization alias with the membership type (managed or unmanaged), organization group memberships by organization alias and group path within the organization, and consents by client ID with their granted client scope names.
- **R-SPI-7** WHEN the SPI builds a `SESSION_SYNC`, THE SPI SHALL include the session ID, user ID, login username, IP address, auth method, remember-me flag, user session start time, last refresh time, user session notes, and for each client session the client ID (not UUID), redirect URI, action, start time, timestamp and notes.
- **R-SPI-71** WHEN the SPI reads a user's consents, THE SPI SHALL tell a client from a client scope by the kind of the stored grant, not by its name, so a client whose ID equals a scope's name replicates as a client.
  Why: the consent snapshot carries the client's own grant as a flag instead of the client's ID among the scopes, as a string list cannot tell the client from a scope of the same name (`D-267`).
  Rejected: a prefix on the client's entry, as a scope's name may contain it.

### Users through the user provider and its user models

- **R-SPI-56** (restated, 006) WHEN a Keycloak transaction writes through the wrapped user provider (`R-SPI-47`) a change to a user with a stored row, for example adding the user, an identity provider link, a consent or the not-before time, and the write takes effect, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch, which the race guard sends after the commit with the user's snapshot (`R-SPI-28`).
  The plan lists the write methods per supported Keycloak version.
  Why: Keycloak sends no invalidations without the user cache, so these changes otherwise reach the other cluster only with the user's next login, refresh or a resync (`L-21`), and the same handler covers them; the proxy adds a reflective call per method, far below a database round trip (`D-98`).
  Rejected: accepting `L-21` for these writes.
  Revisit: if Keycloak casts the user model to its JPA adapter, which the proxy would break.
  Why the lists: every method of the wrapped `UserProvider`, `UserModel` and federated storage is listed per version as a read, a write naming the user, or a structural write that captures nothing; the provider proxies capture only listed writes and log one startup `WARN` per method in none of the lists, so a new version's methods show before a test misses them (`D-109`).
  Rejected: capturing every unlisted provider method with a `UserModel` argument.
  Revisit: with each new supported version, by reading its `WARN` lines.
- **R-SPI-57** THE SPI SHALL wrap each `UserModel` that the wrapped user provider returns, alone or in a stream or collection, in a user model proxy that implements every interface the returned model implements, including those of its superclasses, and delegates every call to it, so its own implementation runs, its exceptions pass through unchanged, and equality, hash code and every cast to an interface behave as without the proxy (`A-46`).
  Why: `UserProviderProxy` wraps each returned `UserModel`, alone or in a `Stream`, `List`, `Set` or `Collection`; `equals`, `hashCode` and `toString` delegate, proxies are not wrapped twice, arguments pass unchanged, and a write is recorded only after the delegate returns, so a write that throws leaves no target; the cache, federation providers and `UserManager` all receive these models, and delegating `equals` keeps the JPA adapter's ID equality symmetric (`D-110`).
  Rejected: unwrapping arguments; wrapping only `getUserById`, which misses the admin console's searches.
  Revisit: if `A-46` breaks.
- **R-SPI-58** WHEN a Keycloak transaction calls a method of a user model proxy that the plan does not list as a read, for example a setter, `setAttribute`, `addRequiredAction`, `grantRole`, `joinGroup` or their removals, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch; a method that a later Keycloak version adds counts as a write until the plan lists it as a read.
  Why: the user model proxy treats every method that is not a read as a write (`D-98`, `D-109`).
- **R-SPI-19** (restated, 006) WHEN a Keycloak transaction removes a user through the wrapped user provider, or calls `preRemove(realm, user)` of federated storage (`R-SPI-62`), THE SPI SHALL add a `USER_DELETE` for the user ID to that transaction's batch, and drop any other item for that user from the batch.
- **R-SPI-46** WHEN a Keycloak transaction makes a credential write for a user with a stored row and the write takes effect, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch, which the race guard sends after the commit with the user's snapshot (`R-SPI-28`, `D-54`).
  Why: Keycloak writes a used HOTP or recovery code and a WebAuthn signature counter when it validates them, so in a login that the user abandons or fails no event follows, and without the user cache no invalidation either (`L-21`); the wrapper also covers a credential's label and position (`L-8`) (`D-54`).
  Rejected: a Hibernate entity listener as in Keycloak's `AsyncCommitIntegrator`, which sees all entity writes but not bulk queries, depends on Hibernate's internal event API, and needs the echo guard for the apply's own writes; keeping `L-21` accepted.
  Revisit: if Keycloak emits `UPDATE_CREDENTIAL` for these writes (`KF-13`).
- **R-SPI-47** THE SPI SHALL capture credential writes by wrapping the user provider that Keycloak would otherwise select, without changing that provider's behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that makes the write, including sessions that Keycloak opens with `runJobInTransaction`.
  Why: `SwitchyardUserProviderFactory` wraps Keycloak's user provider through `Wrapping`, created per session, so the capture enlists in the writing session, including `runJobInTransaction` (`D-89`).
- **R-SPI-48** THE SPI SHALL wrap the user provider in a dynamic proxy that implements every interface the wrapped provider implements, including those of its superclasses, and delegates every call to the wrapped provider, so its own implementation runs, default methods included, and every cast of the user provider to an interface behaves as without the wrapper; exceptions of the wrapped provider pass through unchanged (`A-41`).
  Why: every cast to an interface behaves as without the wrapper, including casts that a later Keycloak version or an extension adds, and Keycloak casts the user provider to no class; the proxy is the plain JDK `Proxy`, as a reflective call costs nanoseconds next to the database or cache behind each call (`D-54`); it unwraps `InvocationTargetException`, answers `equals`, `hashCode` and `toString` itself and makes `close` a no-op (`D-89`).
  Rejected: a generated delegate with Byte Buddy, which would need shading; a hand-written delegate with the proxy as a fallback.
  Revisit: if tracing shows the proxy's cost.
- **R-SPI-49** WHERE the wrapped user provider offers the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)`, THE SPI SHALL delegate it and capture the write only when it returns `true` (`D-61`).
  Why: otherwise the interface's non-atomic default runs on versions that have the method, which loses the atomicity that keycloak/keycloak#55030 adds for the password re-hash, and on 27.0, where the default goes, Keycloak cannot call the wrapper (`D-61`); the proxy captures it by its name, four parameters and a `Boolean.TRUE` result, with no compile-time reference, at the cost of one condition (`D-90`).
  Rejected: parking the capture until a release ships the method.
  Revisit: add it to the end-to-end scenario once 26.8.3 or later ships it.
- **R-SPI-50** (restated, 009) THE SPI SHALL wrap the user provider that Keycloak would otherwise select also when it does not implement `UserCredentialStore`, because every user capture goes through the wrapper (`D-100`).
- **R-SPI-37** (withdrawn) WHEN Keycloak's user cache on a node of the source cluster sends an invalidation for a user to the other nodes of its cluster, and the same Keycloak transaction's batch has no `USER_UPSERT` or `USER_DELETE` for that user, THE SPI SHALL send a batch with a `USER_UPSERT` for that user, or a `USER_DELETE` if it no longer exists, read and sent under `R-SPI-28` (`L-13`).
  Withdrawn in 006: the SPI no longer adds user items for user cache invalidations (`D-34`, `D-57`, `D-100`).
- **R-SPI-38** (withdrawn) THE SPI SHALL see these invalidations by wrapping the `ClusterProvider` that Keycloak would otherwise select, so it sees only the invalidations that the node itself sends, once per change and cluster, with an embedded or an external Infinispan; it SHALL not track invalidations sent while applying a batch (`C-7`, `D-34`).
  Withdrawn in 006: the SPI no longer wraps the `ClusterProvider` (`D-100`).
- **R-SPI-39** (withdrawn) Removed in 003 by `D-57`: the SPI ignores an invalidation of all cached users of a realm or of all realms, which follows only a cache clear or a frozen structural change.
- **R-SPI-40** (withdrawn) WHERE Keycloak's user cache is disabled, THE SPI SHALL log one `INFO` line at startup that user changes without events reach the other cluster only with the user's next login or refresh (`L-21`).
  Withdrawn in 006: the message about refreshes no longer holds (`D-100`).
- **R-SPI-65** (withdrawn) BEFORE the withdrawn paths are removed, THE test suite SHALL run the end-to-end tests with a test-only check that fails when one of those paths would add a user item for a user whose change none of `R-SPI-56`, `R-SPI-58`, `R-SPI-61` and `R-SPI-62` captured in the same transaction; the check is removed with the paths.
  Withdrawn in 009: the check ran until the withdrawn paths were removed, and went with them.

### Users without import

- **R-SPI-24** (restated, 006) WHEN the user of a capture has no row in `USER_ENTITY`, THE SPI SHALL send a `FEDERATED_USER_UPSERT` for that user if it has a federated user row, and no user item otherwise, because the user then has no local data (`D-99`); it SHALL capture the user's sessions as for any other user.
  Why no item without the row: a write that reaches only the federation, such as an LDAP attribute, never passes the proxies, and a removal does not create the row, so an unguarded empty snapshot could arrive after another node's first write (`D-99`).
  Why one capture kind: the read in the guard's transaction picks `USER_UPSERT`, `FEDERATED_USER_UPSERT` or no user item, because `UserStorageManager` routes by user ID, so the wrapper that sees a write does not know which snapshot is needed (`D-112`).
  Rejected: a kind per wrapper.
  Revisit: if a user with a `USER_ENTITY` row can also have federated data.
- **R-SPI-60** THE SPI SHALL wrap the federated storage that Keycloak would otherwise select in a dynamic proxy that implements every interface the wrapped provider implements and delegates every call to it, without changing its behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that makes the write, including sessions that Keycloak opens with `runJobInTransaction` (`A-47`).
  Why: `SwitchyardFederatedStorageProviderFactory` wraps the `userFederatedStorage` SPI with the same mechanism and startup check as the user provider, `UserCredentialStore` included, joining the calling session's `CaptureContext` (`D-111`).
  Rejected: a subclass of `JpaUserFederatedStorageProvider`.
  Revisit: if Keycloak casts federated storage to its JPA class.
- **R-SPI-61** WHEN a Keycloak transaction writes a user's attributes, required actions, role mappings, group memberships, credentials, identity provider links, consents or not-before time to federated storage, or removes one of them, and the write takes effect, THE SPI SHALL add a `FEDERATED_USER_UPSERT` for that user to that transaction's batch; WHERE federated storage offers the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)`, THE SPI SHALL capture it only when it returns `true` (`D-61`).
- **R-SPI-62** WHEN a Keycloak transaction calls `preRemove(realm, user)` of federated storage, which Keycloak does when it removes a user without import, THE SPI SHALL add a `USER_DELETE` for that user to that transaction's batch and drop any other item for that user from the batch (`R-SPI-19`).
- **R-SPI-63** THE SPI SHALL capture nothing for the other `preRemove` methods of federated storage, which follow frozen structural edits (`C-14`, `CA-14`).
- **R-SPI-64** WHEN the SPI builds a `FEDERATED_USER_UPSERT`, THE SPI SHALL read every field from the source's federated storage, not through the user federation provider, so building it never calls the federation, for example LDAP.

### Verifiable credentials

- **R-SPI-68** WHERE the source's Keycloak version stores verifiable credentials, WHEN the SPI builds a `USER_UPSERT` or a `FEDERATED_USER_UPSERT`, THE SPI SHALL include the user's verifiable credentials (ID, client scope ID, revision, created and updated dates, user attributes) and the credentials issued from them (ID, verifiable credential ID, client ID, revision, issued and expiry times); WHERE it does not, THE SPI SHALL leave both fields out of the item.
  Why: the feature is a preview in 26.8.2, but an operator who reads that Switchyard replicates a user's credentials assumes all of them, and both wrappers already see these writes (`D-103`).
  Rejected: leaving them out as a known limitation; rejecting the item on a target that cannot store them, which would block a rollback to an earlier version.
  Revisit: when the feature changes its storage or becomes supported.
- **R-SPI-69** WHEN a Keycloak transaction adds, updates or removes a user's verifiable credential, or adds or removes an issued credential, through the wrapped user provider or the wrapped federated storage, and the write takes effect, THE SPI SHALL add a `USER_UPSERT` or a `FEDERATED_USER_UPSERT` for the credential's user to that transaction's batch, also when the call names only the issued credential's ID; the plan says how the SPI finds that credential's user (`A-52`).
  Why: `VerifiableCredentials` reaches the 26.8.2 methods and entities by reflection, resolved once at startup, because the SPI compiles against 26.6.4; a removal by issued credential ID first reads the user with JPQL by entity name (`D-113`).
  Rejected: a second module compiled against 26.8.2 for one class.
  Revisit: with a 26.7 baseline, `KF-15`, or a second version-specific API, which moves to modules per Keycloak minor version packaged into one provider JAR.
- **R-SPI-70** THE SPI SHALL capture nothing for the removal of expired issued credentials, which each cluster's scheduled task runs on its own.

### Single-use records and revoked tokens

- **R-SPI-34** WHEN a Keycloak transaction writes a single-use record with `put`, `putIfAbsent` or `replace` and the write takes effect, THE SPI SHALL add a `SINGLE_USE_PUT` with the record's state after the write to that transaction's batch, and WHEN it removes a record, a `SINGLE_USE_REMOVE`, except for records whose key starts with `code:` or `refreshLock:` (`A-30`, `D-32`); a record whose key ends with `.revoked` becomes a `TOKEN_REVOKE` of the ID before the suffix instead (`A-31`, `D-40`); the item names a pushed authorization request by `par:<key>`, without the realm ID that 26.8 adds to the key (`D-51`).
  Why the exceptions: the code marker keeps a code's redemption on its issuing cluster, where a missing record rejects the code, and a refresh lock matters for 15 seconds on one cluster only (`D-32`).
  Rejected: replicating all records, which adds an item to every login and refresh; an allow list of key formats, which needs an update for every new Keycloak flow.
  Revisit: when Keycloak adds records that matter on one cluster only.
  Why the realm: single-use and revoked-token items join the batch of the context's realm, or of the admin realm without one, because the apply endpoint is per realm while both stores are global (`D-43`).
  The name `par:<key>` is part of the wire format, where [Wire format](wire-format.md) holds `D-51`.
- **R-SPI-35** THE SPI SHALL capture single-use records by wrapping the provider that Keycloak would otherwise select, without changing that provider's behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that writes the record, including sessions that Keycloak opens with `runJobInTransaction`.
  Why: wrapper factories with ID `switchyard` and an order above Keycloak's wrap the single-use and revoked-token providers, and later the user provider, the federated storage and the event store, delegate to the supported factory with the highest order, and log a `WARN` line if Keycloak selects another provider, because Keycloak picks the highest order as default and no Keycloak code casts these providers (`D-39`, `A-25`).
  Rejected: replacing Keycloak's factories, which breaks across versions.
- **R-SPI-41** WHEN a Keycloak transaction adds an entry to `RevokedTokenProvider` and the entry is new, THE SPI SHALL add a `TOKEN_REVOKE` with the entry's ID and expiry time to that transaction's batch, by wrapping the provider that Keycloak would otherwise select, where Keycloak has `RevokedTokenProvider`; a batch holds one `TOKEN_REVOKE` per token ID, also when both this wrapper and `R-SPI-34` see the revocation (`A-31`, `D-33`, `D-40`).
  Why: with Keycloak's `stateless` feature, revoked tokens bypass the single-use store, and capturing them at one place covers both modes (`D-33`); 26.6.4 and 26.8 without `stateless` keep revoked tokens in the single-use store only, so keys ending with `.revoked` become `TOKEN_REVOKE` too, and the batch keeps one item per token ID (`D-40`, revising `D-33`).
  Rejected: capturing them only in the single-use store, which misses the `stateless` feature; reading the table `REVOKED_TOKEN`, which needs native SQL and has no event.
  Revisit: if Keycloak adds another writer of `.revoked` keys.
  Why stubs: the SPI compiles its revoked-token wrapper against stub copies of `RevokedTokenProvider` and its factory, which the shaded JAR leaves out, so it keeps compiling against 26.6.4 (`D-41`, `D-1`).
  Rejected: compiling against 26.8.2; a separate module.
- **R-SPI-44** WHEN a Keycloak transaction rolls back after it wrote single-use records with `putIfAbsent`, `replace` or `remove`, which Keycloak applies at once and the rollback leaves in place, THE SPI SHALL send a batch with the last of these writes per key, as `R-SPI-34` maps them, and nothing else (`CA-11`, `D-52`).
  Why: Keycloak applies these writes at once, so the rollback leaves them in place; the `CaptureContext` keeps the last of them per key and sends them unguarded (`D-52`).

### Stored events

- **R-SPI-53** WHEN a Keycloak transaction writes a user event to the event store, a success or an error event, THE SPI SHALL add a `STORED_EVENT` with the event as written to that transaction's batch, and WHEN it writes an admin event, a `STORED_ADMIN_EVENT` with the event as written and the representation only if Keycloak stores it.
  Why without an option: the realm's event settings alone decide which events Keycloak stores and so which ones reach the other cluster, and what Switchyard replicates is not configurable elsewhere (`D-87`).
  Rejected: an option, enabled by default, for operators who store many error events, for example during an attack on passwords, as each error event is a batch of its own.
  Revisit: if the volume of error events during an attack overloads the queue.
- **R-SPI-54** THE SPI SHALL capture stored events by wrapping the event store that Keycloak would otherwise select, without changing its behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that writes the event, including the transaction of its own in which Keycloak stores an error event immediately (`A-42`).
  Why: `SwitchyardEventStoreProviderFactory` wraps Keycloak's JPA store with a subclass of `JpaEventStoreProvider`, and any other store with a delegating class, both overriding only the two `onEvent` methods, which write first and then capture a copy, because `JpaEventStoreProviderFactory.invalidate` casts the session's event store to `JpaEventStoreProvider` to clear expired admin events (`D-92`).
  Rejected: a plain wrapper; a dynamic proxy; an event listener.
  Revisit: when Keycloak drops the cast (`KF-14`).
- **R-SPI-55** THE SPI SHALL not add the user ID or session ID of a stored event to the envelope's `userIds` or `sessionIds`, so a stored event neither orders nor holds anything (`R-PRX-19`).

### Encryption on send

- **R-SPI-66** WHEN the SPI sends a batch, THE SPI SHALL encrypt each item's body with AES-256-GCM under the configured key, with a fresh random 96-bit nonce per item and the authenticated data of `R-WIRE-16`, and set the batch's `keyId` to the ID of that key.
  [Wire format](wire-format.md) holds the decision on the encryption (`D-97`).
- **R-SPI-67** THE SPI SHALL derive a key's ID from the key with a one-way function, so the ID names the key without revealing it, and never send the key to the proxy.

### The failure outbox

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
  Why one entity per transaction (`D-302`): one transaction holds the race guard's lock for one entity only, so a user's request waits at most for one send, and the claimed entries collapse into one send.
  Rejected: a batch of entities per transaction, which holds several locks during several sends.
  Revisit: if the entries of an outage drain too slowly.
- **R-SPI-78** WHEN the entity of an outbox entry no longer exists at the time of the send, THE outbox relay SHALL send a user as a removal and a session as a sign-out, as the resync does (`R-RSY-1`).
  Why: the other cluster may still hold it, and a terminal item is safe to apply late or twice.
- **R-SPI-79** THE outbox relay SHALL read a user, including one of a user federation without import, through the user provider by its ID, and a session through the session provider, so any node of the cluster can send any entry of it.
- **R-SPI-80** THE outbox relay of each node SHALL claim due entries without waiting for rows that another node holds, send them to the destination the node uses at that time, the other cluster or the proxy, retry with a backoff from `100ms`, doubling, up to `1m`, and send nothing while that destination is not ready.
  A cluster is ready when its capture report answers `200`, as the proxy decides it today, and the proxy is ready when it answers the extension's calls; `/health/ready` is not used, as it is served on Keycloak's management port, which a load balancer or Kubernetes probes and the extension may not reach.
- **R-SPI-81** IF an outbox entry keeps failing for `--spi-events-listener--switchyard--outbox-max-retry-time`, `1h` by default, while its destination is ready, THEN THE extension SHALL mark it as a dead letter and log it at `WARN` with the entity and the reason; THE outbox relay SHALL restart that time for its entries whenever it finds the destination not ready.
  Why: the time counts only while a send could succeed; a restart is simpler than a pause, and a destination that flaps without end never dead-letters, which is accepted.
  Why in memory (`D-303`): the time counts from the later of the entry's creation and the time the node last found the destination ready, which the node keeps in memory, so the relay writes nothing per round, and a node that restarts only counts more leniently.
  Rejected: a time stored in the row, which needs a write for each entry whenever the destination goes down.
  Revisit: if nodes disagree visibly on dead letters.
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
  Why (`D-306`): the relay reads its counts every ten seconds, and the outbox is the cluster's, so any node can count it; an outbox the proxy does not see would let a cutover through.
  The maintainer accepted a query per poll, every second by default, and that a slow database makes the cluster look not ready.
  Rejected: counting only when the cutover asks, which leaves the status ten seconds behind and needs two report paths; a shorter interval of the relay's read, which narrows the gap but keeps it.
  Revisit: if the count loads the database during a long outage, or a slow database stops delivery too often.

### Direct sending

- **R-SPI-88** WHILE the direct route is on and the capture state is `RECORDING`, THE extension SHALL send its batches to the other cluster's apply endpoint, with the shared secret, instead of the proxy, and SHALL send to the proxy otherwise.
- **R-SPI-89** THE extension SHALL send the header `Switchyard-Apply-By` with every direct send, the send's time plus `--spi-events-listener--switchyard--direct-apply-window`, `5s` by default, while the user's request waits only for the dispatch timeout (`CA-22`).
  Why: the target's fence then covers the send (`architecture.md`, the apply's fence); a larger window only pushes the next attempt later.
- **R-SPI-90** WHEN a direct send fails without an answer, a timeout or a reset connection among them, THE extension SHALL write the outbox entries with the next attempt no earlier than the send's `Apply-By` plus the fence's margin.
  Why: the first request may still run in the target and must not apply after a newer snapshot.
- **R-SPI-91** IF a direct send fails, THEN THE extension SHALL NOT send the batch to the proxy.
  Why: the proxy's queue could hold an older snapshot of the entity that would overtake a newer direct send.
- **R-SPI-92** THE node report SHALL show the route each node uses and whether the node reaches the other cluster's apply endpoint, which the node checks when the route changes and while it records.
  Why the capture report (`D-305`): the node checks the other cluster with that cluster's capture report, which shows both reachability and readiness, with the shared secret that the apply also checks.
  Rejected: `/health/ready`, which may be on the management port.
  Revisit: none.
- **R-SPI-94** THE node report SHALL distinguish a configured peer URL from an absent one, independently of whether a peer check has run or succeeded.
- **R-SPI-95** THE extension SHALL count direct batch send attempts on each node by origin, live capture, outbox relay or resync, and by outcome, acknowledged, rejected, timeout or other failure, and SHALL include the counts in its node reports even when Keycloak metrics are off.
  Each count SHALL start at zero when the node starts and SHALL count attempts, not distinct batches or entries.
  A timeout SHALL NOT claim that the peer did or did not apply the batch.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-80` The test environments and the sandbox wake Switchyard through the proxy right after `BLUE` starts and before they clone its database, and keep the report that showed `BLUE` asleep without a record.
  Why: the push and the clone's inheritance run in every test run, and existing tests keep their batches.
  Rejected: the SPI default `RECORDING` in tests.
  Revisit: if the sandbox should start asleep like a new installation.
- `D-96` Users of a user federation without import (`L-24`) got their own milestone, 2e, after 2d: a snapshot and an apply through `UserFederatedStorageProvider`, the dynamic proxy of `D-89` around it for credential writes without events, their resync and their removal.
  Why: `L-24` weakened security guarantees, so it had to close before Milestone 2 ended, and it needed its own spec, a second wrapper and a user federation in the test environment.
  Rejected: adding it to 2d, which reopens an approved spec mid-implementation; after the former 2e, which leaves a security limitation behind work that can wait.
- `D-105` Capturing structural edits, starting with clients, through wrapped providers and model proxies as 2e does for users, gets a future milestone of its own, not scheduled.
  Why: Keycloak reaches clients through `session.clients()` and `ClientModel`, so wrappers would see every write, and fewer frozen edits shorten the migration window; open for that milestone are the references of clients, the migration of clients at startup by a newer Keycloak, and the order of a new client role before the mappings that use it.
  Rejected: adding it to Milestone 2e, which closes the gaps for users.
  Revisit: once the user model proxies prove reliable, or when users keep the migration window open longer and ask for more entities, such as clients and groups, to be replicated.
- `D-176` The closing step of a drain relies on Keycloak answering a request only after the extension's post-commit dispatch (`A-63`).
  Why: it ends a drain without a grace period.
  Rejected: waiting one dispatch timeout after the last request in flight, which lengthens every switch and stays the fallback.
  Revisit: if an endpoint answers before the dispatch.

## Assumptions

- **A-2** Persistent user sessions (the default in Keycloak 26) are enabled on both clusters.
  The operations guide tells operators to keep online sessions in the database during the migration window: with sessions only in memory, the clone holds no online sessions, and an administrator's removal of one session names no user, so the race guard does not protect the session.
- **A-3** Success events reach event listeners inline, in the request's transaction; only error events run in a separate transaction by default (`EventBuilder` in 26.8.2).
  `R-SPI-1` … `R-SPI-3` capture only success events.
- **A-9** The plan implements the user locks of `R-SPI-13` with a fixed number of lock stripes selected by user ID, so memory stays bounded; a stripe collision only adds contention.
  The locks are not owned by a thread, because the prepare hook and the post-commit step are not guaranteed to run on the same thread.
  It applied to the withdrawn `R-SPI-13`.
- **A-12** Admin events reach the event listeners of the administered realm whether or not the realm stores admin events (`AdminEventBuilder.send` in 26.8.2), and they run in the request's transaction, so `C-3` holds for them as for user events (`A-3`).
- **A-13** An administrator signing a user out removes the user's online sessions with `backchannelLogout`, which emits no `LOGOUT` event (`UserResource.logout` in 26.8.2); only the admin event names the user, so `R-SPI-20` sends one `USER_LOGOUT` instead of a `SESSION_LOGOUT` per session.
- **A-14** Keycloak creates an offline session with the ID of the online session it comes from (`PersistentUserSessionProvider.createOfflineUserSession` in 26.8.2).
- **A-20** Keycloak removes a session in the transaction's change log and writes the removal to the cache and the database only at the commit, while admin event listeners run before the commit (`PersistentSessionsChangelogBasedTransaction` and `RealmAdminResource.deleteSession` in 26.6.4 and 26.8.2).
  The session's stored row is readable with `UserSessionPersisterProvider.loadUserSession` until the commit; the end-to-end test verifies this.
- **A-21** Keycloak publishes model events synchronously in the request's transaction (`KeycloakSessionFactory.publish`), so `C-3` holds for them as for user events.
- **A-22** Some user changes have no event that names them; [Keycloak follow-ups](../keycloak-follow-ups.md) lists them with the improvements that would let the SPI capture them.
- **A-23** When a login was made only to get an offline token, Keycloak removes the online session in the same code exchange, and the `CODE_TO_TOKEN` event does not say so (`FIRST_OFFLINE_ACCESS` in `OAuth2GrantTypeBase` in 26.6.4 and 26.8.2, `KF-10`).
  The `LOGIN` event's batch has already created the online session on the target, so the code exchange's batch removes it again (`R-SPI-23`).
- **A-24** Each write to `SingleUseObjectProvider` that matters across clusters runs in a Keycloak transaction, and the provider's own write takes effect only at the commit (`InfinispanSingleUseObjectProviderFactory`, `RemoteInfinispanSingleUseObjectProviderFactory`, `JpaSingleUseObjectProvider` in 26.8.2).
- **A-25** Keycloak resolves the single-use store through `session.getProvider(SingleUseObjectProvider.class)` (`DefaultDatastoreProvider` in 26.8.2), so a provider of higher order can wrap the provider that would otherwise be selected.
- **A-26** `UserCacheSession` sends its invalidations from its `commit()`, after the database commit, with one call to `session.getProvider(ClusterProvider.class).notify(…)` on the node that made the change (`UserCacheSession` and `CacheManager` in 26.8.2); this holds for the embedded and the external Infinispan, so a provider of higher order can wrap it as in `A-25`.
  It also sends them after a rollback, which is harmless, because the SPI reads the current state.
  It applied to the withdrawn `R-SPI-37` and `R-SPI-38`.
- **A-27** (withdrawn) A periodic user federation sync invalidates each user it changes by ID, not the whole realm; verified for LDAP in 26.6.4 (`LDAPStorageProviderFactory` evicts each updated or removed user from the user cache), and `R-SPI-39` covers the other case.
  Withdrawn in 006: the SPI no longer reads the user cache's invalidations (`D-100`, which superseded `D-34` and `D-57`); a sync's changes to imported users go through the wrapped user provider and its user models, which capture them like any other write (`R-SPI-56`, `R-SPI-58`), and removing or unlinking the imported users of a user federation is frozen (`CA-14`).
- **A-29** The guard's lock waits behind Keycloak's own writes to the same user row, including its deletes, so a snapshot read under the guard includes every change that committed before it.
- **A-30** Two kinds of single-use records matter only on the cluster that wrote them (`OAuth2CodeParser` and `AbstractRefreshTokenProvider` in 26.8.2):
  - `code:` records hold an authorization code's data; the code marker routes its redemption to the issuing cluster while draining (`R-PRX-7`), and a cluster without the record rejects the code, so not replicating it allows no replay;
  - `refreshLock:` records serialize concurrent refreshes of one client session on one cluster for at most 15 seconds, and Keycloak removes them in a transaction of their own.
- **A-31** From 26.7, Keycloak records revoked tokens and used action tokens through `RevokedTokenProvider` (`TokenRevocationEndpoint`, `AuthenticationManager.finishedRequiredActions` and `Organizations` in 26.8.2), which `session.getProvider(RevokedTokenProvider.class)` resolves (`DefaultDatastoreProvider`), so a provider of higher order can wrap it as in `A-25`.
  Without the `stateless` feature, its provider stores them in the single-use store as `putIfAbsent(<id>.revoked, …)` (`InfinispanRevokedTokenProvider`); 26.6.4 has no `RevokedTokenProvider` and writes the same keys to the single-use store directly (verified).
  Without the `stateless` feature, its provider stores each entry in the single-use store with the key suffix `.revoked` (`InfinispanRevokedTokenProvider`); with it, a JPA provider writes the entry to the table `REVOKED_TOKEN` and bypasses the single-use store (`JpaRevokedTokenProvider`).
  No other Keycloak code writes keys with the suffix `.revoked`, so capturing at `RevokedTokenProvider` covers both modes once.
- **A-32** The `stateless` feature disables Keycloak's user cache, and enabling the user cache with it is an invalid configuration, so with `stateless` there are never user invalidations (user statement).
- **A-33** A user of a user federation without import, for example LDAP with import off, has no row in Keycloak's user table, while a live user session has a row in the session table, because persistent user sessions are enabled (`A-2`).
- **A-34** Keycloak never reuses the ID of an online session, and Keycloak's delete of a session row, by a local logout or by an applied one, waits for a pessimistic lock that another transaction holds on that row; so a snapshot read under the guard is either sent before the logout's batch or finds the session gone.
  An offline session takes the ID of the online session it comes from (`UserSessionManager.createOrUpdateOfflineSession`), so a new offline grant from the same online session after a revoke reuses the ID; a logout of it then errs on the safe side, removing or dropping the new offline session, whose user grants it again (added in the review of [018](../specs/018-queue-spill/spec.md)).
- **A-35** Keycloak commits the after-completion steps of a transaction in the order they were enlisted, and its user session provider enlists the step that writes persistent sessions when it is created; verified in 26.6.4 and 26.8.2 (`DefaultKeycloakTransactionManager`, `DefaultInfinispanTransactionProviderFactory`, `D-62`).
- **A-36** Keycloak's `ServerConfigStorageProvider` stores a value in the database that survives a restart of the cluster, and a clone of the database carries it (available since 26.2, `D-14`).
- **A-38** A provider factory's `postInit` runs before Keycloak serves requests, so a node reads its capture record before it captures anything (`R-CAP-2`).
- **A-40** Keycloak writes the stored credentials of a user with a stored row only through the `UserCredentialStore` of the user provider (`UserCredentialManager.getStoreForUser`), verified in 26.6.4 and 26.8.2; a user's credentials removed with the user (`removeUser`) need no capture, as the `USER_DELETE` removes them on the target.
- **A-41** Keycloak casts the user provider only to interfaces, not to a class, verified in 26.6.4 and 26.8.2: to `UserCredentialStore` (`UserCredentialManager`) and to `PartialEvaluationStorageProvider` (`GroupAdapter`, and `JpaOrganizationProvider` in 26.8.2); the experimental SCIM of 26.6.4 asks for the JPA provider by its ID and only reads through it.
  Extensions of the operator do not cast the user provider to a class, such as `JpaUserProvider`, which the dynamic proxy cannot offer.
- **A-42** Keycloak writes a success user event and an admin event to the event store in the transaction of the request, and an error user event immediately in a transaction of its own (`EventBuilder.send`, `AdminEventBuilder`), and the event store keeps the event's ID and time (`JpaEventStoreProvider`), verified in 26.6.4 and 26.8.2.
- **A-44** The client credentials grant stores its user session only when the client enables refresh tokens for the grant (`ClientCredentialsGrantType`, verified in 26.6.4 and 26.8.2); the service-account user and its client exist on both clusters, as the database clone copies them and `C-14` freezes clients.
  The admin console's help for the setting cites RFC 6749 section 4.4.3, which says a refresh token should not be issued for this grant; 26.8.2 also logs a warning for each such token request that the setting is deprecated and will be removed ([`ClientCredentialsGrantType`](https://github.com/keycloak/keycloak/blob/26.8.2/services/src/main/java/org/keycloak/protocol/oidc/grants/ClientCredentialsGrantType.java#L121-L124)), 26.6.4 does not.
- **A-46** Keycloak casts the user models that the user provider returns only to interfaces, not to a class, verified in 26.6.4 and 26.8.2: the JPA `UserAdapter` implements `UserModel` and `JpaModel<UserEntity>`, and no code casts to it or to `JpaModel`, or checks for them; the casts to `CachedUserModel`, the cache's `UserAdapter` and `LightweightUserAdapter` apply to models that the user provider does not return.
  Extensions of the operator do not cast a user model to `org.keycloak.models.jpa.UserAdapter`.
- **A-47** Keycloak reaches federated storage only through `session.getProvider(UserFederatedStorageProvider.class)`, verified in 26.6.4 and 26.8.2: `DefaultDatastoreProvider.userFederatedStorage`, `UserStorageUtil.userFederatedStorage` (used by `UserStorageManager` and `AbstractUserAdapterFederatedStorage`) and `ExportUtils`; `UserCredentialManager.getStoreForUser` writes the credentials of a user without import there.
- **A-49** `JpaUserFederatedStorageProvider.createIndex` inserts the federated user row before every write to federated storage and not for removals, and Keycloak deletes it only with the user, its provider or its realm, verified in 26.6.4 and 26.8.2 (`D-99`).
- **A-50** The bulk JPQL writes of `JpaUserProvider` and `JpaUserFederatedStorageProvider` that bypass the wrappers' per-user methods, for example `grantToAllUsers` and the `preRemove` methods for realms, roles, clients, groups and components, run only in database migrations or frozen structural edits (`C-14`, `CA-14`); the plan verifies them per supported version.
- **A-51** A first-login import of a federated user and a first broker login add the user through the wrapped user provider before the `LOGIN` event, so the batch carries the user's `USER_UPSERT` before its `SESSION_SYNC`; the plan verifies this per supported version.
- **A-52** In 26.8.2, Keycloak writes verifiable credentials only through the `UserProvider` and `UserVerifiableCredentialFederatedStorage` methods that name the user or the issued credential, and removes expired issued credentials only through `removeExpiredIssuedVerifiableCredentials`; a verifiable credential's client scope is a structural object that the freeze covers (`C-14`); the plan verifies this per supported version.
- **A-63** Keycloak sends a request's response only after the transaction's after-completion callbacks have run, so the extension's dispatch completes before the client sees the answer; the plan verifies this per supported version (`R-PRX-44`).
- **A-65** The node name of Keycloak's node info is the transport's `localNodeName()`, the string of the node's own address, so it matches the members of the transport's view, also with `jboss.node.name` set and with any JGroups stack, verified in 26.6.4 to 26.8.2 with Infinispan 16.0.
- **A-66** Keycloak's table `JGROUPS_PING` names each member with its cache cluster, and from 26.7 its last update; it is Keycloak's internal schema, so the extension's tests cover it on each supported version.
- **A-82** The rows of one entity grow while a destination is down for days, one for each change, which is expected and ends when the relay sends them.
- **A-83** Concurrent failures for one entity are rare, so several nodes writing the entries of one entity do not contend in practice.
- **A-85** A first version favours a correct result over speed: a send of an entity that has an entry waits for the relay, and a relay that holds a lock delays the next send.
- **A-86** Keycloak's own drainer, its retention purges and its cleanup act only on rows of their own `ENTRY_KIND`.
  Verified by: the source of 26.8 (`OutboxStore.lockDueForDrain`, `promoteStaleQueuedToDeadLetter` and the purges take the kind), and a run of 26.8.2 with the shared signals feature on (the plan's investigation 2); `OutboxIT` keeps it tested.
- **A-87** Keycloak calls the extension's shutdown lifecycle for both a serving node and a separate import process.
  Verified by: `NodeDepartureIT` observes both processes report and depart on Keycloak 26.6.4 and 26.8.2, with each import running alongside a serving process while Switchyard sleeps.

## Verification

| Requirements | Verified by |
|---|---|
| `R-CAP-1` … `R-CAP-6` | `CaptureStateTest`, `OperatingIT` steps 1–3, `ApplyIT` |
| `R-CAP-7` … `R-CAP-11` | `CaptureMonitorTest`, `CutoverTest`, `CaptureAdoptionTest` |
| `R-CAP-12` … `R-CAP-17` | `NodeReportsTest`, `NodeReporterTest`, `MultiNodeIT` step 2, `StatelessIT` |
| `R-CAP-6719` | `NodeReporterTest` (a report answered late is sent once more); `CaptureIT` pauses the proxy before `PreflightIT` |
| `R-CAP-18` | `StatusTest`, `StatusPageTest`, `StateFileTest`, `AdviceTest`, `OperatingIT` |
| `R-CAP-19`, `R-CAP-21`, `A-87` | `NodeReporterTest`, `OutboxRelayTest`, `WireContractTest`, `NodeDepartureIT` (serving and import processes on both supported versions) |
| `R-CAP-20`, `R-CAP-22`, `R-CAP-15` | `NodeReportsTest` (matching, absent and mismatched departures, final counts, authentication and the silent fallback), `RouteRoutesTest`, `NodeDepartureIT` |
| `R-SPI-16` | `SwitchyardConfigTest` |
| `R-SPI-8` … `R-SPI-11` | `CaptureIT`, `CaptureContextTest`, `DispatcherTest`, `GuardIT` |
| `R-SPI-25` | `ResyncIT`, `ShutdownReportTest`, `DispatcherTest`, `WireContractTest` |
| `R-SPI-45` | `CaptureContextTest`, `ResyncTest` |
| `R-SPI-4`, `R-SPI-5`, `R-SPI-59` | `ApplyIT`, `OperatingIT` step 5 |
| `R-SPI-28` … `R-SPI-32`, `R-SPI-43` | `GuardTest`, `GuardIT`, `MultiNodeIT`, `CaptureContextTest` |
| `R-SPI-1` … `R-SPI-3`, `R-SPI-9`, `R-SPI-19` … `R-SPI-23`, `R-SPI-26`, `R-SPI-27` | `CaptureIT`, `CaptureContextTest`, `FullFidelityIT` steps 4–7, `CompletenessIT`, `FederatedUsersIT` step 6 |
| `R-SPI-33` | `FlowsIT` step 1, `CaptureContextTest` |
| `R-SPI-51`, `R-SPI-52` | `CaptureContextTest`, `CompletenessIT` steps 3–4 |
| `R-SML-3` | `SamlIT`, `CaptureIT` |
| `R-SPI-6`, `R-SPI-7`, `R-SPI-71` | `FullFidelityIT`, `CaptureIT`, `ApplyIT` |
| `R-SPI-46` … `R-SPI-50` | `UserProviderProxyTest`, `CompletenessIT` steps 1–2, `StatelessIT`, `FlowsIT` |
| `R-SPI-56` … `R-SPI-58` | `UserProviderProxyTest`, `UserModelProxyTest`, `FederatedUsersIT` step 5, `StatelessIT` |
| `R-SPI-24`, `R-SPI-60` … `R-SPI-64` | `FederatedStorageProxyTest`, `CaptureContextTest`, `FederatedUsersIT` steps 1–4 and 8, `LdapIT` |
| `R-SPI-68` … `R-SPI-70` | `VerifiableCredentialsIT`, `FederatedUsersIT` step 7 |
| `R-SPI-34`, `R-SPI-35`, `R-SPI-41`, `R-SPI-44` | `FlowsIT` steps 2–3, `StatelessIT`, `CaptureContextTest` |
| `R-SPI-53` … `R-SPI-55` | `CaptureContextTest`, `CompletenessIT` step 5 |
| `R-SPI-66`, `R-SPI-67` | `ItemCipherTest`, `CaptureContextTest`, `FederatedUsersIT` steps 10–11 |
| `R-SPI-72`, `R-SPI-76`, `R-SPI-84` | `CaptureContextTest`, `OutboxIT` step 1 |
| `R-SPI-73` … `R-SPI-75`, `R-SPI-77` … `R-SPI-79` | `OutboxRelayTest`, `OutboxIT` step 2 |
| `R-SPI-80` … `R-SPI-83` | `OutboxTimingTest`, `OutboxRelayTest`, `OutboxIT` step 3 |
| `R-SPI-85` … `R-SPI-87` | `OutboxIT` step 4, `CloneIT` |
| `R-SPI-88` … `R-SPI-92` | `DirectRouteIT`, `DispatcherTest` |
| `R-SPI-93` | `ApplyResourceTest` |
| `R-SPI-94`, `R-SPI-95` | `PeerProbeTest`, `NodeReporterTest`, `DispatcherTest`, `OutboxRelayTest` |
| `A-86` | `OutboxIT` with the shared signals feature on |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the capture of logins, refreshes and logouts, the capture context and the dispatch (`R-SPI-1` to `R-SPI-16`), with `D-5`; the JVM-local user locks (`R-SPI-13` to `R-SPI-15`, `D-6`) went with the race guard.
- [002](../specs/002-single-upgrade/spec.md) added the full user snapshot and the capture from admin, user and model events (`R-SPI-6`, `R-SPI-17` to `R-SPI-27`), with `D-20`, `D-21` and `D-27`.
- [003](../specs/003-multi-node/spec.md) added the race guard (`R-SPI-28` to `R-SPI-32`, removing `R-SPI-13`), single-use records and revoked tokens (`R-SPI-33` to `R-SPI-35`, `R-SPI-41`, `R-SPI-43`, `R-SPI-44`) and the capture of user cache invalidations (`R-SPI-37` to `R-SPI-40`, `R-SPI-42`), with `D-29`, `D-31` to `D-33`, `D-38` to `D-41`, `D-43`, `D-44`, `D-51`, `D-52` and `D-62`.
- [004](../specs/004-operating/spec.md) added the capture state (`R-CAP-1` to `R-CAP-11`) and the source version (`R-SPI-45`), with `D-65`, `D-71` to `D-75`, `D-78` and `D-80`.
- [005](../specs/005-completeness/spec.md) added credential writes through the wrapped user provider, service-account sessions and stored events (`R-SPI-46` to `R-SPI-55`), and restated `R-SPI-25` and `R-SPI-43`, with `D-54`, `D-61`, `D-86`, `D-87` and `D-89` to `D-92`.
- [006](../specs/006-federated-users/spec.md) added the user provider's writes and the user model proxies, users without import, verifiable credentials and the encryption (`R-SPI-56` to `R-SPI-70`), restated `R-SPI-1`, `R-SPI-19`, `R-SPI-20`, `R-SPI-22`, `R-SPI-24` and `R-SPI-28`, and withdrew the event, invalidation and refresh paths (`R-SPI-17`, `R-SPI-18`, `R-SPI-37`, `R-SPI-38`, `R-SPI-40`, `R-SPI-42`), with `D-96`, `D-98` to `D-100`, `D-103`, `D-105`, `D-109` to `D-113` and `D-116`.
- [009](../specs/009-hardening/spec.md) added the per-node reports (`R-CAP-12` to `R-CAP-18`) and the capture of a session's state without an event (`R-SML-3`), restated `R-CAP-1`, `R-CAP-4`, `R-CAP-5`, `R-CAP-11`, `R-SPI-8`, `R-SPI-16` and `R-SPI-50`, and withdrew `R-SPI-14`, `R-SPI-15` and `R-SPI-65`, with `D-171`, `D-176` and `D-184`.
- [011](../specs/011-metrics/spec.md) restated `R-SPI-12`, which [Observability](observability.md) holds.
- [023](../specs/023-review-findings/spec.md) added `R-SPI-71` and restated `R-SPI-8`, with `D-267`.
- [026](../specs/026-durable-replication/spec.md) added the failure outbox and the direct route (`R-SPI-72` to `R-SPI-95`), with `D-302`, `D-303`, `D-305` and `D-306`, and restated `R-SPI-12`, which [Observability](observability.md) holds.
- [029](../specs/029-node-departure/spec.md) added orderly node departure (`R-CAP-19` to `R-CAP-22`, `A-87`), with `D-309` and `D-310`, and restated `R-CAP-15`.
