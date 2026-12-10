# Known limitations

The current list of limitations across all milestones, grouped by whom they affect.
IDs are never reused; removed limitations are listed at the end, with what removed them.
Requirement and assumption IDs refer to the spec named in the entry's source.
Improvements to Keycloak that would remove a limitation are in [Keycloak follow-ups](keycloak-follow-ups.md).
`docs/operations.md` describes the open ones in the operator's words and in full, without their status or plans, because operators find them only there (`R-DOC-1`); `docs/applications.md` describes those that applications notice.

Each entry's status says:

- whether it is accepted, which means Switchyard keeps it by design, or not accepted, which means it is to be removed;
- whether a milestone is planned to remove it, and which one.

Goal: no limitation that weakens Keycloak's security guarantees is open without a decision.
Each entry in that group is accepted by decision or planned for removal by a scheduled milestone.

## Security guarantees

A revocation, sign-out or disabled account that holds on one cluster does not hold on the other, or a single-use item can be used again.

- **L-17** A single-use record of a batch that the SPI or the proxy could not deliver is not resynced: its key can be a bearer secret, for example a device code, so the logs carry only its hash, and the store cannot find a record by its hash (`D-36`); the item encryption does not change this, because the records expire before a resync could help (`D-127`).
  Until the record's short lifespan ends, the other cluster accepts the record's token, code or proof once more, or lacks a device authorization or pushed request that the record held (`R-SPI-25`).
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now; not planned; a future idea would remove it (`D-179`).
- **L-26** A UMA share cannot be revoked while Switchyard records: Keycloak keeps user-managed access (UMA) in the authorization store, not with the user, so Switchyard does not replicate the resources that users own, the permission tickets with which they share them, the permission requests they receive or the user-managed policies.
  To keep a revoke from being undone by a switch, the proxy refuses these writes during the window (`D-185`, [015](specs/015-security-gaps/spec.md) `R-PRX-55`), so an owner who revokes a share gets an error, and the requesting party keeps access until Switchyard sleeps or the operator makes the revoke on both clusters as an urgent edit; a resource server that creates resources or shares as part of normal use gets errors too.
  A permission request that a UMA grant at the token endpoint stores with `submit_request` is not refused: one made during the window is missing on the other cluster after a switch, which grants no access and only drops the request until the requesting party asks again.
  - Source: [006 spec](specs/006-federated-users/spec.md), narrowed by the [015 spec](specs/015-security-gaps/spec.md); status: accepted; replicating them may follow if users ask for it.
- **L-36** SSF's security event tokens (SETs) are not replicated: Keycloak keeps a SET in the outbox of the cluster where the change happened, which pushes it or answers a poll with it.
  After a switch, a poll receiver misses the SETs still pending on the other cluster, and a cluster stopped before its outbox is empty loses them; the preflight check warns about each stream that delivers by poll (`R-PRE-14`).
  - Source: [015 spec](specs/015-security-gaps/spec.md); status: accepted; a proxy that merges a poll from both clusters is an idea on the [roadmap](roadmap.md#not-scheduled).
- **L-28** Keycloak's workflows, enabled by default, are not replicated: the state of each running workflow (`WORKFLOW_STATE`, with the step that is due next and when) stays on the cluster where an event started it, and the scheduled task that runs due steps runs on both clusters.
  A step that is due may run twice, once on each cluster, for example an email sent twice or a user disabled on both clusters, or not at all after a switch, because the serving cluster lacks the workflow's state; a workflow that an event starts directly runs once, on the serving cluster.
  - Source: walkthrough of `keycloak/keycloak#50802`; status: accepted for now; the operator judges how to handle it in their environment, for example by planning the window so that no scheduled step falls due in it, or by accepting a step that runs twice or not at all; the preflight check warns about each enabled workflow ([009](specs/009-hardening/spec.md), `R-PRE-5`), and replicating the workflows' state is an idea on the [roadmap](roadmap.md#not-scheduled); disabling workflows alone does not help, because a disabled workflow still lacks its state on the other cluster after a switch.
- **L-38** Brute-force detection is not replicated: each cluster counts failed logins and keeps temporary lockouts and unlocks for itself, as the [002 spec](specs/002-single-upgrade/spec.md#scope) scoped it.
  On Keycloak 26.6 and 26.7 the state is in memory only, so `GREEN` starts without it and a switch loses it; on 26.8 and later, persistent login failures (`LOGIN_FAILURES_V2`) are the default, so the clone copies the state and the clusters diverge from then on.
  After a switch, a user locked out temporarily can try again with a new count, and a user whom an administrator unlocked on one cluster may still be locked out on the other, for example after a rollback; a permanent lockout disables the user, which is replicated.
  - Source: review of the clone with the feature `stateless`; status: accepted on Keycloak 26.6 and 26.7, where the state is in memory only; not accepted on 26.8 and later, planned for removal there by Milestone 2's remaining part Login failures ([016](specs/016-login-failures/spec.md), a draft).
    It widens the 002 spec's scope, which kept the start simple, and its plan records this as a decision.

## Users

Users see an error, log in again, or see outdated data.

- **L-25** A cluster on a Keycloak version that does not store verifiable credentials of the OID4VC feature, for example 26.6 after a rollback, receives them in the user's items but does not store them, so a user cannot use them there; the cluster on the newer version keeps them, and they are back after the next switch to it (`R-APL-27`, `D-103`).
  - Source: [006 spec](specs/006-federated-users/spec.md); status: accepted.
- **L-16** An action token that is bound to an authentication session (`asid`) reaches the cluster that holds that session only if the browser carries that cluster's `AUTH_SESSION_ID` marker while draining.
  Otherwise, for example in another browser, after a newer flow in the same browser, or after the draining ended, it reaches a cluster without that session.
  There, a password reset, an email verification or required actions start a fresh flow and complete, and the user logs in again (`LoginActionsService.handleActionToken` in 26.8.2).
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made, because the handler needs the original session (`IdpVerifyAccountLinkActionTokenHandler`); the user starts the login with the identity provider again.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-37** While draining, when both clusters change the same user or session at the same moment, for example an administrator on the drained-to cluster and a required action of a login on the drained-from cluster, each cluster applies the other's state over its own, as the last write wins, so each ends with the other's state and they disagree until the next change of that user or a resync.
  The holds of [013](specs/013-completeness/spec.md), by the paths of the admin API, the admin console's extensions, the admin API v2 and SCIM, and by bearer tokens, hold such a request until the batches of that user reach its cluster, which leaves login flows, whose user the proxy cannot tell, and requests in flight to the other cluster, which [017](specs/017-in-flight-hold/spec.md) would hold.
  - Source: the architecture guide's review of consistency and availability; status: narrowed by 013; accepted; planned to be narrowed further by Milestone 2's remaining part Hold by requests in flight ([017](specs/017-in-flight-hold/spec.md), a draft); reporting the binding of an authentication session to its user and convergence by `seqId` are ideas on the [roadmap](roadmap.md#not-scheduled).
- **L-30** After a switch between different Keycloak versions, an Admin Console or Account Console that is open in a browser can fail: the React application of the other version has different chunks, so loading one fails, and the other version may refuse tokens that the open console holds.
  For example, the fix for CVE-2026-19688 makes the Admin API require the `kc-admin-api` scope and audience, which tokens from a version without the fix lack; this is one example of such incompatibilities between Keycloak versions, not a complete list.
  The administrator or user reloads the console, stays logged in, and gets new tokens; applications that Keycloak serves are not affected.
  - Source: Keycloak's consoles and its upgrade notes; status: accepted, inherent in Keycloak's consoles; not planned.

- **L-39** Keycloak's experimental feature `transient-users`, which keeps users who log in through an identity provider only in their session and not in the database, is not supported: Switchyard has no user to send for them, and after a switch their sessions may not work on the other cluster, so they log in again.
  - Source: user decision (`D-209`); status: accepted, not planned; the user docs leave it out, as the feature is experimental, until the community raises it.
- **L-40** While a cluster is behind its spill, the proxy drops its changes of single-use records, such as the approval of a device code, so they never reach the other cluster (`R-PRX-82`, `D-179`); their removals reach it at once.
  In a planned upgrade, nothing calls the unserved cluster, so nothing is lost; a device flow that a client polls on that cluster directly fails after a switch, and the user starts it again.
  - Source: [018 spec](specs/018-queue-spill/spec.md); status: accepted until single-use records can be resynced, as their keys reach the proxy only hashed (roadmap).
- **L-41** While a cluster is behind its spill, its other changes of users and sessions reach the serving cluster only with the resync of their parked keys after its catch-up, and a change of the same user or session from the serving cluster in the spill overwrites its own, as the last write wins (`R-PRX-82`, `R-RSY-7`).
  Its sign-outs, revokes and deleted users reach the serving cluster at once, so a workflow that deletes users it finds inactive on a cluster hours behind deletes users who logged in meanwhile on the serving cluster (`L-28`).
  Operators pause Keycloak's workflows on that cluster and keep clients from calling it directly (`R-DOC-53`); the proxy counts these writes and the example alerts warn about them (`R-MET-24`, `R-MET-26`).
  - Source: [018 spec](specs/018-queue-spill/spec.md); status: accepted, as in a planned upgrade nothing writes to the unserved cluster (`D-221`).

## Operators and administrators

Operators plan around a constraint or do extra work.

- **L-1** The proxy applies one user's batches one at a time, in order, so a single user's capture rate is bounded by the target's apply latency, and total throughput by the concurrency limit.
  Outside a switch the proxy answers once a batch is queued; while a switch drains, batches that exceed the forward timeout queue up and are delivered later, with the freshness gap that queueing implies (`R-DLV-8`).
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: accepted, inherent in ordered per-user delivery; not planned.
- **L-44** A client with a secret rotation policy gets its secret's expiry stamped by Keycloak at its first authorization or token request, on the cluster that serves that request, so the expiry of the secret can differ between the clusters, and a secret and its rotated one expire at different moments on each; the proxy cannot refuse it, as Keycloak writes it while it serves a login, and a rotation itself happens only on a client update or a registration, which the freeze refuses (`R-PRX-55`, `D-126`).
  The operator's way around: let every client with a policy authenticate once before the window, so the expiry exists on the cloned database, or leave the policy off during the window.
  - Source: the question on client secret rotation in the freeze; status: accepted until structural edits are captured (roadmap); not planned otherwise.
- **L-4** The proxy runs as a single instance and is not stateless: it keeps the `seqId` counter, the queue and in-flight deliveries in memory, and its mode and the desired capture state in its state file (`R-PRX-28`).
  It cannot run as a cluster, so it is a single point of failure for public traffic during the migration window.
  With the direct route, the clusters send their changes to each other without the proxy while they record, so a restart of the proxy in that steady state, with its queue empty, loses no change; public traffic still stops until it runs again, and the drain and the proxy route send every change through the proxy (`R-SPI-88`, `R-PRX-111`).
  A restart loses queued batches, in memory and in the spill files, which the proxy deletes when it starts; it keeps the mode from the state file, and starts in the configured initial mode (`R-PRX-15`) only without one.
  A graceful stop logs one line per cluster with the number of its batches in memory, in delivery and spilled, their `seqId` range, the time the oldest was queued and its parked keys, and no resync request (`R-DLV-9`); a crash or forced kill does not, so a sign-out or revocation in a lost batch does not hold on the other cluster, and no log line names it.
  While `BLUE` is active, the operator restores the guarantee by stopping `GREEN`, cloning `BLUE`'s database again and starting `GREEN` on the new clone; while `GREEN` is active, Keycloak cannot downgrade a database, so the operator resyncs the users who changed since the crash.
  The single instance while Switchyard records is by design: several proxy instances and rolling updates while it records are not planned, and the proxy is replaced, or runs as several instances, only while Switchyard sleeps (`D-60`, `D-130`, `L-33`).
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: single instance while recording accepted (`D-60`, `D-130`); a restart that loses the queue accepted, as the spill only saves memory (`D-206`, [018](specs/018-queue-spill/spec.md)); narrowed to the drain and the proxy route by the direct route ([026](specs/026-durable-replication/spec.md)).
- **L-6** A resync sends the current state, so it heals lost changes, but it would overwrite a newer change on the target and remove sessions the source does not have (`D-28`); `R-RSY-3` restricts resyncs to the case where the target cannot have one.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, by design and bounded by `R-RSY-3`; not planned.
- **L-15** One shared secret guards every endpoint of the proxy's `/q/switchyard/` paths and of the extension's `switchyard` paths, such as the ingestion, apply, capture, status, cutover and purge, in both directions and, with the direct route, on the calls between the clusters (`C-11`, `CA-27`), and changing the secret needs a restart of the proxy and of every Keycloak node.
  Each item's body is encrypted and authenticated end to end, with the batch header and the item's envelope as associated data, so the proxy and a holder of the secret alone can neither read nor forge one (`D-97`); a holder of the secret can still post a recorded item again, switch the traffic, put Switchyard to sleep and purge a queue ([threat model](../docs/threat-model.md) `TM-1`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, user decision; not planned.
- **L-23** A node that misses the cluster notification of a capture change (`R-CAP-1`) and every refresh after it (`R-CAP-2`), for example because its database is unreachable, captures in its previous state until it reads the record again.
  Waiting one capture refresh interval before cloning a cluster's database covers a missed notification, not a longer outage, so the operator clones only while all the cluster's nodes are healthy.
  - Source: [004 spec](specs/004-operating/spec.md); status: accepted, bounded by the refresh interval; not planned.
- **L-31** A Keycloak node that dies between a transaction's commit and the dispatch of its batch loses that batch without a log line, so the other cluster misses the change until the operator resyncs the users it touched.
  A dispatch that fails or times out leaves outbox entries on Keycloak 26.7 and later, which the outbox relay sends later, and is logged with the users and sessions to resync on Keycloak 26.6 (`R-SPI-72`, `R-SPI-84`, `R-SPI-12`); a crash leaves neither an entry nor a log line behind.
  Where the operator cannot tell which users the node touched, they restart the migration: while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone, as after a crash of the proxy (`L-4`).
  - Source: [008 spec](specs/008-adoption/spec.md); status: accepted, inherent in a dispatch after the commit (`C-3`); not closed by the outbox of [026](specs/026-durable-replication/spec.md), which writes an entry only for a send that fails; revisit with an outbox entry for every change (roadmap).
- **L-32** After a forced cutover, a batch that the proxy delivers to the new active cluster after the switch can overwrite a change that this cluster made to the same user since.
  The forced cutover logs the users and sessions of the pending batches, so the operator can purge the queue and resync them instead (`R-PRX-46`).
  - Source: [009 spec](specs/009-hardening/spec.md); status: accepted, the price of the emergency path; not planned.
- **L-33** Two proxy instances during a rolling update of the proxy each write the whole state file, so one can drop the other's timeline entry (`R-PRX-51`).
  The operator updates the proxy only while Switchyard sleeps and changes neither the mode nor the capture state during the update (`R-DOC-37`).
  - Source: [009 spec](specs/009-hardening/spec.md); status: accepted; not planned.
- **L-34** With online sessions kept only in memory, a SAML single logout through the front channel that is still open when draining ends fails at its next application, because Keycloak keeps the logout's progress only on the cluster that started it, in the user session's state and an authentication session (`D-182`).
  With sessions in the database, the extension replicates the user session's state and notes and each client session's logout action, so the other cluster continues the logout and asks the applications not yet reached once more (`R-SML-3`, `D-184`).
  While draining, the proxy routes each application's `LogoutResponse` to that cluster by the `AUTH_SESSION_ID` marker, as it does for a login (`R-SML-2`), so only a logout that outlasts the whole drain is affected.
  A back-channel logout completes within one request and is not affected; a chain with at least one front-channel application is.
  The user stays signed in to Keycloak on the new cluster, and the applications not yet reached keep their sessions until the user signs out again.
  - Source: [009 spec](specs/009-hardening/spec.md); status: accepted, as for an open login, because only a logout longer than the drain is affected; revisit with the replication of authentication sessions (`D-133`).
- **L-42** A held request that ends before the batch it waits for, because its hold timed out or its client disconnected, frees its slot of `switchyard.hold.max-requests` at once, but leaves a small empty registration on the batch until the batch is delivered, fails after `switchyard.delivery.max-retry-time` or is purged (`R-PRX-98`).
  The proxy holds requests only while draining; then a batch toward a cluster that is down waits until the cluster returns, as the retry time counts only while it is ready (`R-DLV-17`), and clients that retry and disconnect meanwhile add one registration each, so the proxy's memory grows with their requests.
  If the cluster stays down, operators roll back to end the drain: the proxy then holds no new requests, and the registrations go once the batch is delivered or, with the cluster not ready, purged, which the proxy refuses while draining (`R-PRX-38`).
  - Source: [023 spec](specs/023-review-findings/spec.md); status: accepted, as a registration takes a few dozen bytes and Java's `CompletionStage` offers no way to remove one; revisit if the proxy's memory grows while a target is down.
- **L-43** A batch whose only key is a single-use key, such as a used action token or authorization code, that times out during its apply can still commit after the proxy gave up and delivered a later batch of the same key, because the apply checks its deadline once before the work and locks only the rows of users and sessions (`R-DLV-18`, `D-265`).
  The batches of that key can then apply out of `seqId` order.
  - Source: [023 spec](specs/023-review-findings/spec.md); status: accepted, as the window is the time between the check and the commit of a batch that already ran past its timeout; revisit if single-use records need a row lock of their own.
- **L-46** A sign-out of all of a user's sessions that waits in the outbox reaches the other cluster after newer state, and then also ends the sessions the user started since (`R-SPI-72`, `R-SPI-73`).
  It happens on the other cluster when a capture whose lock wait timed out writes its entries without the lock, so a later send that takes the lock first goes before them, and on the source cluster while the proxy drains, as the proxy sends the sign-out back to its source without the session snapshots that follow it in the batch.
  Users notice it: they are signed out of sessions they still use and have to sign in again.
  It doesn't weaken security, as it ends more sessions than it should, never fewer: the outbox keeps the sign-out until it is sent, so no session outlives it.
  - Source: [026 spec](specs/026-durable-replication/spec.md); status: accepted, as it is rare and fails to the safe side; revisit with a `USER_LOGOUT` that names the sessions it ends, a change to the wire format.
- **L-45** While the proxy drains, a send from a node to the proxy that fails leaves an outbox entry that the [hold](../docs/architecture.md#the-hold) does not know of until the outbox relay has sent it, so a request on the drained-to cluster can miss that change until then (`R-SPI-72`, `R-PRX-111`).
  The status shows the cluster's pending entries, and the drain's closing step waits until both outboxes are empty (`R-PRX-112`), so the change arrives before the switch completes.
  - Source: [026 spec](specs/026-durable-replication/spec.md); status: accepted, as a send to the proxy fails during the drain only when the proxy is overloaded or unreachable, which also stops the users' traffic; not planned.
- **L-47** On Keycloak 26.6, which has no outbox table, a direct send that fails is only logged with the users and sessions to resync, where the proxy route's queue would have kept the batch until the cluster could take it (`R-SPI-84`, `R-SPI-91`).
  The operator who runs a 26.6 cluster with the direct route resyncs the users in the `WARN` lines after the other cluster was down, or keeps the proxy route until both clusters run 26.7 or later.
  - Source: [026 spec](specs/026-durable-replication/spec.md); status: accepted, as 26.6 lacks the table; ends with the support of 26.6.
- **L-48** Users without import and without local data, and sessions without a stored row, have no row for the race guard to lock, so the check for pending outbox entries (`R-SPI-76`) and the send are not atomic for them: a node can send a change of such an entity while another node writes an entry for it, and the older state can arrive last until the next change or the outbox relay sends it again.
  - Source: [026 spec](specs/026-durable-replication/spec.md); status: accepted, as for the unguarded batches of these entities before (`C-3`); not planned.
- **L-49** A destination that becomes ready and not ready again, without end, never makes an outbox entry a dead letter, as the relay restarts an entry's retry time whenever it finds the destination not ready (`R-SPI-81`).
  The entries then stay pending: the status and the metrics show their number and age, and the cutover refuses while they exist (`R-PRX-112`).
  - Source: [026 spec](specs/026-durable-replication/spec.md); status: accepted, as a restart of the time is simpler than a pause; not planned.
- **L-50** While the nodes switch between the routes, a batch that the proxy could not deliver within the forward timeout is answered as queued and delivered later, so it can arrive after a newer direct send of the same user or session and undo it (`R-PRX-114`).
  The proxy logs a `WARN` line with the resync body of each such batch; resync those users and sessions.
  The window lasts from the proxy telling the nodes the new route until every node reports it, usually one capture refresh, and needs the other cluster to take longer than the forward timeout.
  - Source: [026 spec](specs/026-durable-replication/spec.md); status: accepted, as preventing it needs a version check in the apply; not planned.

## Removed

- **L-2** A request routed to a cluster before a queued batch it depends on: removed by Milestone 2b, the per-request hold (`R-PRX-19`), and for device and CIBA polls by Milestone 2g (`L-19`).
- **L-7** Two nodes of one cluster delivering one user's snapshots in the opposite order: removed by Milestone 2b, the race guard of `D-29` (`R-SPI-28`), and for users without a stored row by Milestone 2e, the lock on their `FEDERATED_USER` row (`D-99`).
- **L-9** A refresh rejected for token reuse detaching the client session on one cluster only: removed by Milestone 2b (`R-SPI-33`, `R-APL-16`).
- **L-10** Ending a user's sessions of one application in the account console: removed by Milestone 2b (`R-APL-16`).
- **L-11** A revoked client session kept in a session that other clients share: removed by Milestone 2b (`R-APL-16`).
- **L-12** Single-use records and revoked tokens kept on one cluster: removed by Milestone 2b (`R-SPI-34`, `R-SPI-41`), except for `L-17`.
- **L-13** User changes without events not replicated: removed by Milestone 2b, the user cache invalidations (`R-SPI-37`, `D-34`), except for `L-21`; an invalidation of all users of a realm follows only a cache clear or a frozen change (`D-57`); Milestone 2e replaced the invalidations with the wrapped user provider, its user models and the federated storage (`D-98`, `D-100`).
- **L-14** No tracking of user changes without events with an external Infinispan: removed by Milestone 2b, which uses Keycloak's `ClusterProvider` (`R-SPI-38`, `D-34`); Milestone 2e removed the `ClusterProvider` wrapper together with the invalidations (`D-100`).
- **L-5** A sign-out of all of a user's online sessions that also removes a session the user started at the same moment on the other cluster while draining: not a limitation, because nobody can tell it from a sign-out a moment later (`D-56`).
- **L-3** Each cluster's stored event history showing only the events that happened on it: removed by Milestone 2d, the mirroring of stored events (`R-SPI-53`, `D-69`); events that Keycloak does not store, for example event types that a realm does not save, reach only the event listeners of the cluster where they happen, which is out of scope.
- **L-24** Users of a user federation without import replicated only with their sessions: removed by Milestone 2e, the snapshot and apply of their local data through `UserFederatedStorageProvider` (`R-SPI-61`, `D-96`).
- **L-8** A credential's label or position, or a disabled credential type, of a user of a user federation without import staying on one cluster: removed by Milestone 2e with `L-24` (`D-96`).
- **L-18** Batches without the row lock, mainly for users of a user federation without import: removed by Milestone 2e, the user's `FEDERATED_USER` row as the lock (`D-99`); a batch whose lock wait timed out is an error that its `WARN` line and a resync heal.
- **L-29** A used client assertion or JWT authorization grant accepted once more on the other cluster between Keycloak 26.6 and 26.7 or later, which store its token ID under different keys: removed by the 009 spec, the translation of the keys at the apply (`R-APL-29`).
- **L-22** The echo of a sign-out of all of a user's sessions or a revoked grant while draining that also removes a session the user started at the same moment on the cluster it came from: not a limitation, for the same reason (`D-56`).
- **L-35** Organization invitations not replicated, so one sent on one cluster is invalid on the other or one deleted on one cluster still holds on the other: removed by the 015 spec, the freeze on invitation writes while Switchyard records (`R-PRX-55`); an invitation sent before the window and accepted during it stays pending on the other cluster, which is harmless, because the membership it grants is replicated, so using it again there finds the user a member already, and once the user leaves the organization, the token's replicated single-use record keeps it from adding them again (`InviteOrgActionTokenHandler` in 26.8).
- **L-19** A device poll or a CIBA poll not held, so during a backlog it could reach the drained-to cluster before the approval or the request it polls for: removed by the 013 spec, the holds by the device code's record and by the CIBA poll's realm (`R-PRX-64`, `R-PRX-65`, `D-210`); a poll whose hold times out finds the old state as every held request does, and a CIBA poll may wait, within the hold timeout, for other logins of its realm.
- **L-27** The freeze on structural edits enforced only for the traffic through the proxy, so an edit that bypassed it reached one cluster only: removed by the preconditions (`D-213`), which send all admin traffic through the proxy, have the operator make each write that their rules open on both clusters, call no extension's endpoint that writes on a `GET`, and run no realm import at startup during the window; the proxy's refusals (`R-PRX-56`, `R-PRX-57`, `D-126`) cover the rest.
- **L-21** A user change that bypassed Keycloak's user API, for example in the database or by an extension that writes Keycloak's user entities on its own, not captured, so it reached the other cluster only with the user's next change or a resync: removed by a precondition (`D-214`), that users change only through the user API, which Switchyard captures in full (`R-SPI-56`, `R-SPI-58`, `R-SPI-61`); a user changed another way is resynced (`R-RSY-1`).

The [006 spec](specs/006-federated-users/spec.md), the [005 spec](specs/005-completeness/spec.md) and the [003 spec](specs/003-multi-node/spec.md) have the requirements; the [002 spec](specs/002-single-upgrade/spec.md) and the [001 spec](specs/001-walking-skeleton/spec.md) have the original wording.
