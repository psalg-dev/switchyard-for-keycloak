# Threat model

This page is for security reviewers who judge whether Switchyard is safe to add to a Keycloak deployment: it lists the threats that Switchyard adds during a migration window, and how each is mitigated or which limitation leaves it open.
It describes the current state, and changes that add trust paths update it.
The [known limitations](../.spec/known-limitations.md) and the [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) hold the details of the limitations named here.

## Scope

In scope:

- the proxy's public listener, which carries all Keycloak traffic;
- the proxy's management interface, with the ingestion, node reports, status, cutover, capture, purge, failed-batches and timeline endpoints, the status page, the metrics and the health endpoints;
- the proxy's state file;
- the Switchyard extension inside each Keycloak node (the provider JAR from `switchyard-spi`): its capture, its apply, capture, resync and outbox endpoints, its capture record, its outbox entries in the cluster's database, and the metrics it adds to Keycloak's;
- the calls from one cluster's nodes to the other cluster with the direct route;
- the trace data that the extension and the proxy export;
- the data that the extension replicates, and how the two clusters can disagree during the migration window.

Out of scope:

- Keycloak's own threats, for which Keycloak's security policy and documentation apply;
- changes made directly in the database, which neither Keycloak nor Switchyard supports;
- the infrastructure: the network, the container platform, the database and the operators' workstations;
- the test-only providers of `switchyard-e2e-providers`, a user federation and an admin realm resource that writes users without events, which only the end-to-end tests add to their images and which no release ships.

## Assets

- **The shared secret.**
  Whoever holds it can post batches to the proxy and to either cluster, read the status, switch the traffic, put Switchyard to sleep and purge a queue.
  A future idea splits it into a secret between the components and one for operators. <!-- D-181 -->
- **The encryption key.**
  Whoever holds it can read the replicated data in the batches, and with the shared secret write any user, credential and session into either cluster.
- **The replicated data.**
  Batches carry password hashes, OTP and WebAuthn credential data, verifiable credentials, stored identity provider tokens, user attributes and session data, including the session IDs that tokens and cookies refer to, for users with a stored row and for users of a user federation without import alike.
  Each item's body is encrypted end to end; its clear fields carry user, session and client IDs, single-use key hashes, revoked token IDs, stored event IDs, types and times, and expiry times.
  They also carry single-use records, whose keys can be bearer secrets, such as device codes, and whose notes can hold pending device, CIBA and pushed authorization requests, and the IDs of revoked tokens.
  With event storage enabled in a realm, they carry its stored user and admin events, with IP addresses, event details and, where the realm includes them, the representations of admin changes.
- **The routing decision.**
  The mode decides which cluster, and so which Keycloak version, serves every request.
- **The capture state.**
  While Switchyard sleeps, no change reaches the other cluster.
- **The consistency of the clusters.**
  Security decisions on the inactive cluster, such as a disabled user, a changed password or a revoked session, must hold after a switch or a rollback.

## Trust boundaries

| Boundary | Callers | Authentication |
|---|---|---|
| Public listener | Browsers, applications, administrators | Keycloak's own; the proxy adds none, and refuses frozen and unknown writes while Switchyard records |
| Management interface (`:9000/q/switchyard/*`) | The extension (ingestion), operators (status, cutover, capture, purge, clearing of failed batches, reload of the rules file) | Shared secret as a bearer token |
| Status page (`:9000/`) | Operators with a browser | None; read-only |
| Metrics (`:9000/q/metrics`) | Prometheus | None; read-only |
| Extension apply endpoint (`/realms/{realm}/switchyard/apply`) | The proxy; with the direct route, the other cluster's nodes | Shared secret as a bearer token |
| Extension capture endpoint (`/realms/master/switchyard/capture`) | The proxy; with the direct route, the other cluster's nodes, to check that it is ready | Shared secret as a bearer token |
| Extension preflight endpoint (`/realms/master/switchyard/preflight`), read-only | The proxy | Shared secret as a bearer token |
| Extension resync endpoint for the proxy (`/realms/{realm}/switchyard/resync`) | The proxy | Shared secret as a bearer token |
| Extension resync endpoint (`/admin/realms/{realm}/switchyard/resync`) | Administrators, on the internal network only; the public listener answers `404` | Keycloak admin token with `manage-users` of the realm |
| Extension outbox endpoint (`/admin/realms/{realm}/switchyard/outbox`) | Administrators, on the internal network only; the public listener answers `404` | Keycloak admin token with `manage-users` of the realm |
| Each cluster's outbox entries (`OUTBOX_ENTRY`, Keycloak 26.7 and later) | The cluster's nodes | Database access; items that cannot be read again sealed under the encryption key |
| Clone of `BLUE`'s database | Operators | Database access |
| The proxy's state directory | The proxy, operators | File system permissions |
| The proxy's spill directory | The proxy | File system permissions; each record encrypted and authenticated under a key only in the proxy's memory |
| Trace collector | The extension and the proxy export to it | As the collector is configured |

## Threats

Each threat names its mitigation, and the limitation or decision that leaves a residual risk.
Where the operator keeps a mitigation in place, the threat links the section of the [operations guide](operations.md) that says how; the [architecture guide](architecture.md) explains the mechanisms.

### TM-1 Forged batches with a leaked secret

An attacker with the shared secret posts batches to the ingestion endpoint or to an apply endpoint, to create users, set passwords or create sessions on either cluster, which would amount to taking over any account.

- Mitigation: no [default secret](operations.md#the-shared-secret), and neither component runs without one or with one shorter than 32 bytes; <!-- C-11, R-CFG-11 --> a `WARN` line at startup for each URL between the components that uses `http`; <!-- R-LOG-3 --> constant-time comparison and no secret in logs, status or errors; <!-- R-CFG-4 --> a `WARN` line with the caller's address for each failed authentication in the proxy and the extension, at most once per address and minute, so guessing shows in the logs; <!-- R-LOG-2 --> the management interface and the Keycloak instances are reachable only on the internal network; <!-- C-14 --> the public listener [answers `404`](operations.md#block-the-extensions-endpoints) for the extension's paths `/realms/{realm}/switchyard` and `/admin/realms/{realm}/switchyard` in every form Keycloak resolves to them. <!-- R-PRX-8, R-PRX-39, R-PRX-40 -->
- Mitigation: each item's body is encrypted and authenticated with the encryption key, which the proxy never holds, and the target decrypts every item before it applies any; <!-- R-SPI-66, R-APL-22, R-APL-23, D-97 --> without the key, a forged or altered item applies nothing.
- Residual: one secret guards all paths and both directions, and changing it needs a restart of the proxy and of every node. <!-- L-15 -->
  A holder of the secret who also recorded batches, from the proxy's memory or from the traffic between the components, can post a recorded item again in a batch of the same realm and key, and so restore an older state of a user or session, because the authenticated data leaves out the batch ID and the item's position, which the proxy rewrites by design. <!-- D-107 -->
  A holder of the secret alone can drop, delay or reorder batches, as the proxy can, <!-- C-8 --> and abuse the management endpoints (`TM-7`).
  A holder of the secret can also send false node reports or departures, which change what the status and the advice show and can affect a cutover or route choice.

### TM-2 Eavesdropping between the components

An attacker on the internal network reads the secret or the replicated credential data on the ingestion or apply calls.

- Mitigation: the components are on the internal network, and the calls between them use TLS; <!-- C-14, CA-7 --> the operations guide lists the [replicated credential material](operations.md#protect-the-replicated-data) and describes the [TLS configuration](operations.md#tls) of each call.
- Mitigation: the extension encrypts each item's body end to end with AES-256-GCM and a key that only the clusters hold, never in the database and never given to the proxy. <!-- R-SPI-66, D-97 -->
  The proxy works with the batch header and the items' clear fields only, so its memory, its logs and a persistent queue, once there is one, hold only encrypted bodies. <!-- R-PRX-41 -->
- Residual: the end-to-end tests use plain HTTP between the components; CI runs the smoke test of the Compose and the Kubernetes examples, which use TLS on every hop.
  Without TLS, a reader of the traffic sees the shared secret and the clear fields, which hold only identifiers that the log lines already show, such as user, session and client IDs.

### TM-3 Bypassing the proxy

A client reaches a Keycloak node directly and skips the proxy's routing, its marker handling and its block of the extension's paths, which include the apply, capture, preflight and resync endpoints.

- Mitigation: the [precondition](operations.md#preconditions) that all traffic goes through the proxy and that the Keycloak instances are reachable only on the internal network; <!-- C-14 --> the apply, capture and preflight endpoints still need the secret <!-- R-APL-2 --> and the resync endpoint an admin token with `manage-users`.
  Where the extension runs without the proxy in the traffic path, for example between upgrades, after the proxy's removal or while it is installed asleep, the operator blocks `/realms/*/switchyard` and `/admin/realms/*/switchyard` in the load balancer or reverse proxy in front of Keycloak, matching decoded and normalized paths. <!-- R-DOC-4 -->
  With Keycloak on a context path, the operator blocks them below it, and the proxy blocks them in every form below it. <!-- R-DOC-6760, R-PRX-67109 -->
- Residual: none beyond the precondition and the operator's rule.

### TM-4 Spoofed client address

A client sends `Forwarded` or `X-Forwarded-*` headers to make Keycloak log, or rate-limit by, another address, or build its URLs with another host, protocol or path prefix.

- Mitigation: the proxy takes the client from these headers only when the peer is a configured [trusted proxy](operations.md#trusted-proxies), matched by IP literal or CIDR range, and otherwise uses the peer; it removes the received headers of both types and sends its own, of the type of `switchyard.proxy-headers`, passing on an `X-Forwarded-Prefix` only from a trusted proxy and only as plain path segments. <!-- R-PRX-1, R-PRX-17, R-PRX-18, R-PRX-61, R-PRX-62 -->
- Mitigation: Keycloak trusts the headers of its `--proxy-headers` type from whoever reaches it, `Forwarded` or `X-Forwarded-*`, so the operator [sets that option](operations.md#start-keycloak-with-the-extension) to the proxy's type only when the proxy goes into the traffic path, or earlier if the load balancer in front already overwrites those headers, and sets `--proxy-headers` to match the load balancer when Switchyard is removed; a deployment whose nodes already run with the proxy's type behind a load balancer keeps it. <!-- R-DOC-18, R-DOC-43 -->
- Residual: none beyond `TM-3`.

### TM-5 Forced routing to the drained-from cluster

During a draining mode, a client puts the drained-from cluster's marker on its `AUTH_SESSION_ID` cookie or on an authorization code, and the proxy routes the request to that cluster. <!-- R-PRX-7 -->
The client can choose the old version, for example to use a vulnerability that the new version fixes.

- Mitigation: the markers route only flow continuations, token requests, the confirmation of a logout and the `LogoutResponse` of a SAML single logout, and only in a draining mode; in `BLUE` and `GREEN` the proxy strips them and routes by mode; <!-- R-PRX-2, R-PRX-4, R-PRX-6, R-SML-2 --> the drain ends by itself after its drain time, and the operator can end it earlier.
- Residual: the window is as long as the drain time the operator chose; accepted, user decision; signed markers, a future enhancement, would limit it to clients that started a login on the drained-from cluster before the drain. <!-- D-132 -->

### TM-6 Memory exhaustion of the proxy

Public traffic creates batches with every login, refresh and logout; while the target is not ready, the proxy queues them, in memory up to `switchyard.queue.memory-size` per target, `64M` by default, and for the cluster that serves no traffic beyond that in [spill files](#tm-24-the-spill-files) on disk, up to `switchyard.queue.max-size`, `2G` by default.
An attacker, or simply a long outage of the target, can fill the queue; a restart then loses the queue. <!-- L-4 -->

- Mitigation: the ingestion body is limited to 16 MiB and the buffered token request body to 64 KiB; <!-- R-PRX-16 --> the memory per target is limited by `switchyard.queue.memory-size`, so a flooded queue fills the spill's disk up to `switchyard.queue.max-size` instead of the heap, and the serving cluster's queue, which does not spill, up to `switchyard.queue.memory-size`; the operator [sizes](operations.md#size-the-queue) both, and a full queue rejects further batches, which the extension logs with their resync requests; <!-- R-DLV-10, D-30 --> the status shows the pending and rejected batches; the queue's indexes keep the cost of each operation at O(log n), so a flood of batches costs the proxy little CPU. <!-- R-PRX-91 -->
- Mitigation: what the proxy keeps beyond the queue's batches is bounded too: the spill keeps a summary in memory, not data per spilled batch; each cluster lists its latest 100 failed batches and counts the others; a batch that leaves the queue leaves nothing behind but counters; and the reports of nodes that are gone are removed when a node reports; the operator sizes the heap at about 1.6 times `switchyard.queue.memory-size` per cluster. <!-- R-PRX-106, R-STA-25, R-PRX-108, R-STA-26, R-DOC-52 -->
- Mitigation: the proxy's metrics give the queued bytes against the limit and the rejected batches, and the example alerts page the operator when a queue passes 80% of its limit and when it rejects a batch, see [The alerts](operations.md#the-alerts). <!-- R-MET-22, R-DOC-50 -->
- Residual: an attacker who fills the queue makes the proxy reject changes until it drains, and the operator resyncs them; the alerts tell the operator, but do not stop it.
- Residual: while draining, a held request that disconnects frees its place among the held requests at once, but keeps a few dozen bytes until the batch it waited for ends, so a client that names a user of a batch toward a cluster that is down and disconnects again and again grows the proxy's memory until the cluster returns or the operator rolls back to end the drain. <!-- L-42 -->

### TM-7 Abuse of the cutover, the capture state and the purge

An attacker with the secret switches the traffic, for example back to the old version; puts Switchyard to sleep, so changes silently stop reaching the other cluster; purges a cluster's queue, so the changes in it never arrive; or clears the timeline, to hide earlier changes.

- Mitigation: the secret; <!-- R-PRX-13, R-CAP-6 --> only the allowed transitions between modes, and none to a cluster that is not ready or has pending batches. <!-- R-PRX-12 -->
- Mitigation: no capture change and no purge while draining, and no purge of the cluster the mode routes to or of a cluster that is ready; <!-- R-CAP-10, R-PRX-38 --> no switch unless both clusters record; <!-- R-CAP-11 --> the proxy and each node log every capture change, the proxy logs every cutover, capture change and purge and clearing of failed batches, done or refused, with the caller's address and the old and the new state, and a purge with the number of batches and their `seqId` range; <!-- R-LOG-1 --> the status shows the desired and each cluster's capture state.
- Residual: whoever holds the secret can clear a cluster's list of failed batches, so the verdict, the advice and the switch stop waiting for batches that were not resynced; `failed` keeps its count, the proxy logs the caller's address and the number cleared, and the log has the body of every failure. <!-- R-PRX-107 -->
- Mitigation: the timeline in the state file keeps each change of mode and capture state with the caller's address, and only an operator clears it, which starts the new timeline with the clearing and the caller's address and logs it. <!-- R-STA-16, R-STA-17 -->
- Mitigation: `"force": true` skips only the waits and refusals for pending batches, and the proxy logs it, keeps the pending users and sessions for a resync and records the pending count in the timeline. <!-- R-PRX-46 -->
- Residual: as for `TM-1`; with the secret, an attacker can force a switch while batches are pending, and a batch that the proxy delivers afterwards can overwrite a newer change of the same user on the new cluster. <!-- L-32 -->
  A sleep while both clusters are in sync and the mode is steady leaves the other cluster behind without blocking anything until the next switch, which is then refused until Switchyard records again; the changes made while it slept are not replicated, and the operator clones the database again or resyncs the affected users.

### TM-8 Abuse of the resync

An administrator overwrites a newer change on the target with the source's state, or removes sessions on the target. <!-- L-6 -->

- Mitigation: the endpoint needs `manage-users` of the realm, which already allows changing these users directly; <!-- R-RSY-1 --> the [runbook](operations.md#failed-dispatches-and-resync) says when to send one; a resync reads its snapshots under the guard and fails rather than sending them without it; <!-- R-RSY-2 --> resyncs are restricted to the cases where the target cannot have a newer change; <!-- R-RSY-3 --> a resync of revoked tokens sends only IDs that the source still contains, so it only adds denials on the target, and a short expiry time from the administrator leaves the target no weaker than without the resync. <!-- R-RSY-5 -->
- Residual: accepted, as a known limitation of the resync. <!-- L-6 -->

A holder of the shared secret calls the extension's endpoint for the proxy's resync, which the proxy uses for the [parked keys](architecture.md#behind-its-spill) of a cluster behind its spill.

- Mitigation: the caller makes the cluster send the current state of named users and sessions to the proxy, which queues it for the other cluster; with the secret, it can already post batches that the other cluster applies (`TM-1`), <!-- C-8 --> and the bodies stay encrypted end to end, so the caller reads nothing of them. <!-- D-97 -->
  The endpoint takes at most `resync-max-entries` entries per request, and the public listener answers `404` for it. <!-- R-RSY-8, R-PRX-8 -->
- Residual: as for `TM-1`.

### TM-9 Security decisions that do not reach the other cluster

During the window, a change that should restrict access happens on one cluster but not on the other, and holds no longer after a switch or a rollback: a revoked session or client session that lives on, a single-use record that can be used again, a user that a federation sync disabled, or an older snapshot that overwrites a password change or a disabled user.

- Mitigation: the extension replicates users, credentials, sessions and logouts, and captures every user change that Keycloak writes through its user provider, the user models it returns and its federated storage, with or without events and with or without the user cache, also for users of a user federation without import; <!-- R-SPI-56, R-SPI-58, R-SPI-61 --> the proxy delivers each user's and session's batches in `seqId` order. <!-- C-8 -->
- Mitigation: the extension reads each batch's snapshots under a lock on the rows of its users, including the federated user rows of users without import, and of its sessions, so concurrent changes on several nodes arrive in commit order; <!-- C-3, R-SPI-28 --> the target applies them in that order, as each apply locks the same rows first and refuses a batch that would start after the time the proxy gives it, so a retry cannot overwrite a later change, while the clocks agree within 2 seconds, which the proxy checks before it wakes Switchyard or starts a cutover; <!-- R-DLV-18, R-PRE-17 --> it replicates client sessions that Keycloak detaches after a reused refresh token, and removes client sessions that a session's update no longer lists; <!-- R-SPI-33, R-APL-16 --> and it replicates single-use records and revoked tokens. <!-- R-SPI-34, R-SPI-41 -->
- Residual: single-use records of a lost batch are not resynced, accepted; <!-- L-17 --> user changes that bypass Keycloak's user API, for example in the database, are not captured, which the preconditions rule out; <!-- D-214 --> structural and UMA edits, which Switchyard does not replicate, are covered by the freeze of `TM-23`; a batch whose lock wait timed out logs a `WARN` line with the resync request that heals it.
- Residual: while a cluster is behind its spill, the proxy drops its changes of single-use records, so only approvals, such as of a device code, are lost, while their removals reach the other cluster; <!-- L-40 --> its other changes of users and sessions reach the serving cluster only with the resync after its catch-up, while its sign-outs, revokes and deleted users reach it at once. <!-- L-41 -->

### TM-10 Stale or missing changes at a switch

A request reaches the new cluster before a batch it depends on, for example a refresh before the session's last update.

- Mitigation: at a switch, the proxy waits until the batches pending toward the target are applied and refuses the switch when they are not within 10 seconds, <!-- R-DLV-12, R-DLV-13 --> and, while draining, in the closing step and in the entry step, delivers a batch before it answers when the target is ready. <!-- R-DLV-8 -->
- Mitigation: while draining, the proxy holds a request whose cookie, token, bearer token or admin path names a user or session of a batch still queued for the request's target, and a device poll or a CIBA poll whose record may be in such a batch, until the batch is delivered or the hold timeout expires. <!-- R-PRX-19, R-PRX-64 … R-PRX-67 -->
- Mitigation: a logout batch is ordered after every earlier snapshot of its sessions, and the proxy drops session snapshots that a logout supersedes. <!-- R-SPI-43, R-PRX-24, R-PRX-25 -->
- Residual: a request that names a user or session in none of these ways, such as a step of a login, is not held, and requests whose hold timed out or that the limit of held requests let through, including a device or CIBA poll; <!-- R-PRX-21 --> the request fails as if the session did not exist, or a device or CIBA poll finds no request, so the effect is a new login or a restarted flow, not wider access.
- Residual: a sign-out of all of a user's sessions or a revoked grant while draining also removes a session the user started at the same moment, as a sign-out a moment later would; <!-- D-56 --> the effect is a new login, not wider access.

### TM-11 The clone joins `BLUE`'s cluster

`GREEN`, started on a clone, finds `BLUE`'s nodes through the cloned JGroups discovery rows, holds the certificate they trust, and joins their Infinispan cluster, where it reads and writes `BLUE`'s caches.

- Mitigation: the precondition that `BLUE` and `GREEN` never form one cluster: network policies block the cluster traffic, and the clone drops the discovery rows and the certificate before `GREEN` starts, as step 2 of the [cutover](operations.md#cutover) describes. <!-- C-14 -->
- Residual: none beyond the precondition.

### TM-12 Replication loops

An applied batch is captured again and sent back, and the clusters overwrite each other without end.

- Mitigation: the apply flags its Keycloak session, and the extension captures nothing in a flagged session. <!-- C-7 -->
- Residual: none.

### TM-13 Credential material in logs and status

Logs, status output or error responses reveal credential data.

- Mitigation: no secret, encryption key, `secretData`, `credentialData`, identity provider token, single-use key, note, or detail, IP address or representation of a stored event in logs, status or errors; <!-- R-CFG-4, A-16 --> failed batches in the status list no item contents, and a reason names user IDs, not a username or email; <!-- R-STA-1, R-APL-28 --> the proxy's log and the authenticated status JSON name the user and session IDs of a rejected batch, and of the pending batches of a forced cutover, as its resync body, read from the clear fields, and the status page names none, though the ID of a user of a federation without import carries its external ID, which can be the LDAP username; <!-- R-DLV-16 --> the hold logs nothing of the cookies and tokens it reads; <!-- R-PRX-20 --> the proxy holds only encrypted item bodies, so nothing it logs can reveal them. <!-- R-PRX-41 -->
- Mitigation: Switchyard's spans carry the batch ID, the `seqId`, the realm, the clusters, the source version, the item types with their counts and the outcome, and no user ID, session ID, single-use key or credential material; <!-- R-TRC-4 --> the end-to-end tests check it.
- Residual: the failed-dispatch, unguarded-batch and lost-batch log lines name user, session, revoked token and stored event IDs, which the operator needs for a resync; single-use keys appear only as hashes, so their records are not resynced. <!-- L-17 -->
- Residual: Keycloak's own spans, which tracing enables, carry what Keycloak puts in them; and the proxy continues a `traceparent` that a public client sends, so a client can choose the trace of its request's spans and, with a sampler that follows the parent, have them sampled.

### TM-14 Code inside Keycloak

The extension runs inside every Keycloak node with Keycloak's privileges, so a flaw in it, or in a library it bundles, affects Keycloak itself.

- Mitigation: the extension bundles only `switchyard-common` and uses the libraries Keycloak provides otherwise; <!-- C-1 --> it fails open on the request path, so an error in it does not block a login. <!-- C-5 -->
- Residual: the extension relies on Keycloak's internal classes, which can change between versions; the architecture guide lists [each internal with its guard](architecture.md#keycloak-internals). <!-- C-2 -->

### TM-15 Delaying requests with forged names

A client sends a `KEYCLOAK_IDENTITY` cookie, a token or a bearer token whose unverified payload names a user or session with queued batches, or an admin or SCIM path with such an ID, so the per-request hold delays its request, or many such requests fill the proxy's held requests.
A client that sends a token request with the CIBA grant is held while any batch with a single-use record of the realm it names is queued, without naming anything secret. <!-- R-PRX-65, D-210 -->

- Mitigation: the hold is active only while draining, and only delays: it never changes where a request goes or what it carries, and it waits only for the delivery of batches that are already queued; <!-- R-PRX-19, R-PRX-20 --> it reads only bodies within the token body limit, and a bearer header only up to its length limit; <!-- R-PRX-16, R-PRX-67 --> each hold ends after the hold timeout; the number of held requests is bounded, and beyond it requests are forwarded at once; <!-- R-PRX-21 --> the status counts holds and timeouts; <!-- R-PRX-22 --> a held request waits for an event and does not poll the queue, so held requests add no load while they wait. <!-- R-PRX-91 -->
- Residual: during a backlog, an attacker can make other users' requests skip their hold by filling the held requests, which fail like any request whose hold timed out <!-- R-PRX-19 -->; accepted, user decision.

### TM-16 A tampered or stale state file

Someone with write access to the proxy's state directory, or a volume left from an earlier deployment, makes a started proxy take a mode or a capture state the operator did not choose, so it routes the traffic to the other cluster, or sleeps.

- Mitigation: the proxy reads [the file](operations.md#the-state-file) only at startup, refuses to start on a file it cannot parse or with an unknown format version, and logs its mode at startup; <!-- R-PRX-30 --> the file holds no queue data, no `seqId` and no secret, <!-- R-PRX-33 --> so its directory needs only the proxy's permissions; the status shows the mode and the capture state; a wrong mode routes to a cluster of the same deployment, and a switch from it follows the usual checks. <!-- R-PRX-12 -->
- Residual: the proxy cannot tell a stale file from a current one; the operator mounts the state directory of this deployment only, writable by the proxy's user only.

### TM-17 The status page and the metrics without credentials

By default the status page on the management port needs no secret, so anyone who reaches the port learns the mode, the capture state, each cluster's readiness, pending batches and counters, the chosen replication route, the route and peer reachability of each cluster's nodes, each cluster's outbox counts and oldest entry age, the observed direct send totals, and the internal URLs of both clusters, including that an upgrade is underway.
The metrics at `/q/metrics` on the same port need no secret either; they tell the mode, the capture state, each cluster's readiness, the queues, the delivery and the lag, the versions, and the names of the rules that refused writes and the keys of unknown writes, which name the paths of extensions.

- Mitigation: the page shows no secret, Keycloak or Switchyard version, error message, batch, user or node ID, node name, peer URL, outbox entry, realm or control, only counts and states, escapes every value, and sends headers that forbid scripts and framing and allow images only from the proxy itself, for its logo; <!-- R-STA-3, R-STA-5, R-STA-32 --> it is read-only, and the endpoints that change anything still need the secret. <!-- R-STA-2 -->
  The health endpoints need no secret either; they tell only whether the proxy is up and ready, and name no cluster, URL or state. <!-- R-PRX-49 -->
  The metrics hold no secret, no ID and no URL of a cluster, and a key of an unknown write replaces the realm's name and ends at the segment of the provider; at most 1,000 keys are counted. <!-- R-MET-20 -->
- Mitigation: the option `switchyard.status.require-secret` shows a request without the secret only the name, the logo and that the proxy runs. <!-- R-STA-12 -->
- Residual: the management port is exposed only on the internal network, as the operations guide says for [the status page](operations.md#the-status-page) and [the metrics](operations.md#turn-the-metrics-on); without the option, whoever reaches it sees the page, and the option does not cover the metrics, which Prometheus scrapes without a token.

### TM-18 Stored events in batches

With event storage enabled in a realm, each batch carries the user and admin events that its transaction stored, so the proxy's queue and the other cluster's event store hold users' IP addresses, event details and, where the realm includes them, the representations of admin changes, which can include personal data.
A reader of the traffic between the components or of the proxy's memory sees them, and a forged batch can add events to the other cluster's audit history.

- Mitigation: the same transport, secret, encryption and internal network as the other replicated data (`TM-1`, `TM-2`), so the proxy sees only each event's ID, type or operation type, and time; the queue is in memory only; no detail, IP address or representation of a stored event in logs, status, spans or errors, and the log lines name an event only by its ID and time; <!-- R-CFG-4, R-SPI-25 --> the apply writes an event only once per ID, so a repeated batch or resync adds no duplicate; <!-- R-APL-20 --> events that the realm does not store are not replicated.
- Residual: the other cluster keeps the events for as long as its realm's expiry settings say, which the freeze keeps the same as on the source; a holder of the secret and the encryption key can add forged events to the audit history, as in `TM-19`.

### TM-19 A leaked or mismatched encryption key

An attacker who learns the encryption key and reads the traffic between the components or the proxy's memory reads the replicated data, and with the shared secret as well forges items that the clusters apply (`TM-1`, `TM-2`).
A wrong key on one cluster, by mistake or on purpose, makes it reject every batch, so changes stop reaching it.

- Mitigation: the [key](operations.md#the-encryption-key) is a configured secret of the extension, never in the database, never sent to the proxy, and never in logs, status, spans or errors; batches name it only by a key ID, an HMAC of a fixed label that does not reveal it; <!-- R-CFG-4, R-SPI-67 --> a node without a valid key captures nothing and rejects every batch, with an `ERROR` line at startup; <!-- R-CFG-8 --> the sandbox and the tests generate their key at runtime. <!-- R-SBX-11 -->
- Mitigation: a cluster with another key rejects each batch as not applicable before it applies any item, with the key ID and the item's index in the rejection and a `WARN` line; the status counts the batches as failed, and the switch to a cluster with failed or pending batches is refused. <!-- R-APL-23, R-PRX-12 -->
- Residual: the operator [rotates the key](operations.md#rotate-the-encryption-key) only while Switchyard sleeps with empty queues, with a restart of every node, because a cluster accepts only its own key; <!-- R-CFG-3 --> a leaked key stays usable for recorded traffic after the rotation.

<!-- TM-20, replay of a client assertion across Keycloak versions, is retired: the extension translates the keys of used client assertions and JWT authorization grants (R-APL-29). -->

### TM-21 A compromised build or release path

An attacker who changes a workflow, a third-party action or a dependency, or who steals the credentials of the release path, publishes an extension, a proxy JAR or an image that leaks the shared secret, the encryption key or the replicated data, or writes them into the clusters, and operators install it as a release.

- Mitigation: every third-party action is pinned to a commit, each workflow and job has the least permissions it needs, <!-- R-CI-16 --> and the analysis of the workflows runs on every change to them; the push of an image needs the GitHub environment `quay`, limited to `main`, whose robot account can push only to the repository `quay.io/ahus1/switchyard`; <!-- R-REL-7 --> a release builds only a commit on `main` that passed CI, without the Maven cache, and tags it in the repository; <!-- R-REL-1 --> each file of a release has a SHA-256 checksum and an SBOM, and each image names its commit and base image digest in its labels, so operators can [verify the files](operations.md#download) and trace them to their source. <!-- R-REL-5, R-REL-6 -->
- Residual: the checksums sit next to the files in the same release, so they detect a broken download but not a release that the attacker replaced; there are no signed provenance attestations until the repository is public, as drafted in [010](../.spec/specs/010-public/spec.md).

### TM-22 What a refused write tells its caller

While Switchyard records, the proxy refuses writes that it does not replicate before they reach Keycloak, also without a valid token, so anyone who reaches the public listener can learn that changes are paused and an upgrade is likely underway.

- Mitigation: the refusal names no rule, code, path pattern, cluster, mode or version, only the [configured message](reference.md#refused-writes) and a reference that stands for the rule or the unknown key under a key drawn at each start, so it is not comparable across restarts or deployments; <!-- R-PRX-59, R-CFG-14 --> it is sent with `Cache-Control: no-store`; the rule and the request are only in the proxy's log, throttled at `INFO` and per request at `DEBUG`. <!-- R-LOG-8 -->
- Residual: a caller still learns that a change is paused, which the default message names as an upgrade; operators can choose a message that says less.

### TM-23 Structural edits on one cluster

During the window, an administrator, a resource server or a client changes what Switchyard does not replicate on one cluster only, and a revocation holds there only: a disabled client, a rotated client secret, a removed role or a changed flow, a UMA share that its owner revokes, or an invitation that an administrator deletes; after a switch, the revoked client, permission or share works again.

- Mitigation: while Switchyard records, the proxy refuses the writes on its public listener that Switchyard does not replicate, frozen by its built-in rules, before they reach either cluster: the admin REST API outside user data, dynamic client registration, the UMA writes of users and resource servers, organization invitations, SSF's stream management and SCIM's group writes; <!-- R-PRX-54, R-PRX-55, R-PRX-56 --> it refuses unknown writes too, so an endpoint that a new Keycloak version or an extension adds fails closed; <!-- R-PRX-57 --> it classifies every form of the path that Keycloak resolves, so an encoding cannot turn a frozen write into an open one, and reads the path as the target's path also when a client names the target in absolute form, such as `http://host/admin/…`, and forwards only that path. <!-- R-PRX-58, D-67306 -->
- Mitigation: an operator's rule can open a frozen or unknown write, so the change reaches one cluster only; the rules file is read at start and through the authenticated reload only, an invalid file changes nothing, each reload logs the rules it added, removed and changed with the caller, and the timeline records the file's hash, so the report of an upgrade shows which rules applied. <!-- R-CFG-12, R-CFG-13, R-STA-21 -->
- Mitigation: while Switchyard sleeps, the proxy counts and warns about unknown writes, and the preflight check names them and the custom endpoints that no rule covers, so the operator classifies them before waking Switchyard. <!-- R-PRX-57, R-PRE-12, R-PRE-13 -->
- Mitigation: the preconditions send all admin traffic through the proxy, have the operator make each write that their rules open on both clusters, call no extension's endpoint that changes data on a `GET`, and run no realm import at startup during the window; an urgent edit goes to both clusters, as the [operations guide](operations.md#preconditions) describes. <!-- D-213 -->
- Residual: an operator who breaks these preconditions lets a change reach one cluster only; the proxy cannot see traffic that bypasses it.
  A UMA permission request at the token endpoint passes and is missing on the other cluster, <!-- L-26 --> and SSF's security event tokens pending on one cluster miss a polling receiver after a switch. <!-- L-36 -->

### TM-24 The spill files

The proxy writes the queue of the cluster that serves no traffic to files on its disk, so the replicated data rests on disk while that cluster is behind (`TM-6`).
Someone who reads the proxy's disk or a copy of its volume, for example a backup or a snapshot of the node, reads the batches; someone who writes it alters, swaps or deletes them.

- Mitigation: each item's body stays encrypted end to end with the encryption key, which the proxy never holds; <!-- D-97 --> each record, with the clear fields such as the user and session IDs, is encrypted and authenticated again with AES-GCM under a random key that the proxy generates at start and keeps only in its memory, with the record's `seqId` as the associated data, so the files are unreadable once the proxy stops and a record cannot be altered or swapped for another unnoticed. <!-- R-PRX-76, D-179 -->
- Mitigation: the proxy creates the files readable and writable by its own user only, in a directory apart from the state file's, and deletes them when it starts and when it stops gracefully. <!-- R-PRX-72, R-PRX-77, R-PRX-81 -->
- Mitigation: a record that cannot be read, decrypted or parsed fails the target's whole spill: the proxy deletes it, counts its batches as lost, logs an `ERROR` line and shows that the cluster needs a new clone, and the example alerts page the operator. <!-- R-PRX-80, R-MET-26 -->
- Residual: someone who can read the proxy's memory reads the spill's key as well as the batches in memory, so the spill adds nothing for that attacker; someone who can write the spill directory makes the proxy lose a cluster's spill, so the operator clones that cluster again, which delays the upgrade but replicates nothing false.

### TM-25 The calls between the clusters

With the direct route, each cluster's nodes call the other cluster's apply endpoint and capture report, so the network lets the clusters reach each other, and a failed send rests in the source cluster's database until the outbox relay sends it.
An attacker who controls a node of one cluster writes into the other, an attacker on the network between them reads or alters the calls, or an administrator removes an outbox entry, such as a sign-out, so it never reaches the other cluster.

- Mitigation: the direct calls use the same shared secret, the same end-to-end encryption and authentication of each item and the same TLS as the calls through the proxy (`TM-1`, `TM-2`); <!-- C-11, C-14, CA-27 --> a node of either cluster already holds the secret and the encryption key, so the direct route gives it no power it lacked through the proxy.
  The operator allows the clusters to reach only each other's URL on HTTPS, and the cluster traffic between them stays blocked (`TM-11`); <!-- C-14 --> the proxy accepts the direct route only when every node of both clusters reaches the other cluster, and the drain always sends through the proxy, so the hold knows every change in flight. <!-- R-PRX-110, R-PRX-111 -->
  Each send carries an apply-by time that the target's fence checks, so a send that arrives late does not overwrite a newer one, <!-- R-SPI-89, R-SPI-90 --> and a failed direct send never goes to the proxy, where an older snapshot could overtake a newer one. <!-- R-SPI-91 -->
- Mitigation: an outbox entry of a user or session names the entity and holds no state, and the items that cannot be read again, such as a consumed single-use record, a revoked token or a deletion, are sealed under the encryption key, so the database holds no replicated data in the clear that it did not hold already; <!-- R-SPI-73, R-SPI-75 --> the entries are deleted when Switchyard sleeps, and a clone drops the other cluster's entries. <!-- R-SPI-85, R-SPI-87 -->
- Mitigation: the outbox endpoint needs `manage-users` in the realm and is blocked on the public listener; it lists entries without their payloads, and each requeue and removal is logged with its count and counted in a metric. <!-- R-APL-33, R-PRX-39 -->
- Residual: an administrator with `manage-users` who removes an entry keeps the change from the other cluster, as one who resyncs could overwrite it (`TM-8`); on Keycloak 26.6, a failed direct send is only logged, so a sign-out in it holds on the other cluster only after a resync. <!-- L-47 -->
  A node that dies between a commit and its send leaves no entry (`TM-9`). <!-- L-31 -->
