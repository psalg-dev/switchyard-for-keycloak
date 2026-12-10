# Switchyard constitution

These are the rules for Switchyard that cannot be negotiated.
Every specification, plan, task and line of code must follow them.
A rule changes only through an explicit amendment (see [Governance](#governance)), never as a side effect of implementation work.

## Purpose

Switchyard enables zero-downtime blue-green minor and major upgrades of Keycloak with bidirectional rollback, where two versions cannot share a database or an Infinispan cluster.
It keeps two independent clusters, `BLUE` and `GREEN`, synchronized for users and sessions.
It lets an operator switch live traffic `BLUE` → `GREEN` and roll back `GREEN` → `BLUE` without logging users out.

Its main purpose is seamless switchover and rollback.
Differential analysis (token claim diffing, HTTP shadow diffing) is a future extension and must not shape or slow down the core.

## Terms

- **Source cluster**: the cluster where a change originated.
- **Target cluster**: the other cluster, which receives the change.
- **Batch**: all synchronization items produced by one committed Keycloak transaction in one realm.
- **Item**: one `SwitchyardPayload` inside a batch, for example `USER_UPSERT`, `USER_DELETE`, `SESSION_SYNC` or `SESSION_LOGOUT`, sent as its type, its clear fields and its body encrypted end to end (`CA-18`).
  Each feature specification lists the item types it introduces.
- **Active cluster**: the cluster that the proxy currently routes new traffic to.

## C-1 Module boundaries

The project is a Maven multi-module build with exactly three production modules.

- `switchyard-common` contains pure Java wire contracts (envelope, payloads, snapshots, enums) and the helpers both modules need, such as log escaping (`CA-24`).
  It depends on nothing except the JDK and compile-time-only Jackson annotations.
  It must not depend on Keycloak, Quarkus, Vert.x or any other runtime library.
- `switchyard-spi` is a Keycloak provider JAR.
  Keycloak artifacts are `provided`.
  The JAR shades `switchyard-common` and nothing else.
  At runtime it uses only what the Keycloak server already ships (JDK `HttpClient`, Keycloak's Jackson, JBoss Logging).
- `switchyard-proxy` is a Quarkus application.
  It must not depend on Keycloak server artifacts.

Code shared between the SPI and the proxy lives in `switchyard-common`.
Neither module duplicates its contracts.

## C-2 Platform and version compatibility

- All modules compile with `--release 21`, because Keycloak 26 runs on Java 21; a newer Keycloak major version that requires a newer Java version raises it through an amendment.
  Newer JDKs may run the build.
- `switchyard-proxy` targets Quarkus 3.40 LTS.
- `switchyard-spi` compiles against the oldest supported Keycloak version.
  The same SPI JAR must load and work on every supported version; when a major version breaks this, a separate SPI build for that major version needs an amendment.
- Both clusters run the same Switchyard version during a migration window.
- The test suite exercises at least one pair of supported Keycloak versions with different minor versions as `BLUE` and `GREEN`.

## C-3 Transaction safety

- During `onEvent`, the SPI only records which entities to capture.
- The SPI reads all model data (`UserModel`, credentials, role mappings, `UserSessionModel`, client sessions) only after the Keycloak transaction that triggered the capture has committed, from the `commit()` of a transaction registered with `enlistAfterCompletion` (`CA-8`).
- It reads them in a new transaction that writes nothing, so it never ships uncommitted data.
  That transaction first locks the stored rows of the batch's users in ID order and then those of its sessions, reads the snapshots, sends the batch to the destination of the route, the proxy or, with the direct route, the other cluster (`C-4`), and ends only after the dispatch has completed, failed or timed out.
  So for one user or session, on any node of a cluster, snapshot order and send order are the same: a capture that waits for the lock reads its snapshot only after the earlier batch's dispatch has ended.
- On Keycloak 26.7 and later, that transaction writes an outbox entry for each entity of the batch, instead of sending it, when its send fails, times out or is rejected, when its lock is not taken, or when an entity of the batch, or the user of a session of it, has a pending entry; the entry is committed before the lock is released, and the outbox relay sends the entity's current state later under the same lock (`CA-26`).
  The Keycloak transaction that changed the entity stays untouched.
- Stored events and single-use records are values captured at the write, not read after the commit; a stored event is immutable once Keycloak writes it (`CA-17`).
- A batch whose users and sessions have no stored row, or that holds only single-use records, revoked tokens and stored events, is sent without the lock.
- The lock does not wait.
  The SPI retries it with backoff until the dispatch timeout has passed since the commit, so it never blocks on another node's lock and cannot deadlock.
  When the time is up, the SPI proceeds fail-open (`C-5`): on Keycloak 26.7 and later it writes outbox entries (`CA-26`); on Keycloak 26.6 it reads and sends the batch without the lock, marks it unguarded, logs a `WARN` and counts it.
- If the Keycloak transaction rolls back, the SPI discards the batch and sends nothing, except single-use writes that Keycloak applies at once and the rollback leaves in place, which it sends on their own (`CA-11`).

## C-4 Ordering and causality

- Keycloak nodes never generate sequence IDs.
  `switchyard-proxy` is the only sequencer.
  It assigns a strictly increasing `seqId` to each accepted batch.
- With the direct route, which the operator chooses, the SPI sends its batches to the other cluster without a `seqId`, and the race guard's lock (`C-3`), the outbox and the apply's fence keep each entity's order; the proxy stays the only sequencer for the proxy route and the drain, which always goes through the proxy (`CA-27`).
- One committed Keycloak transaction produces at most one batch per realm, sent as one HTTP request with one JSON array of items.
- A batch keeps causal order: a user's `USER_UPSERT` comes before any `SESSION_SYNC` that references that user.
- Within one batch, repeated triggers for the same entity collapse into a single item that holds the latest state, at the position of its first occurrence.
- The SPI sends the batch synchronously after the commit and before Keycloak returns the response to the client.
  This way, a follow-up request that the client sends to another node produces a batch with a higher `seqId`.
- The dispatch timeout is short and configurable, with a default of `300ms`.

## C-5 Fail-safe on the request path

- Problems in Switchyard (proxy unreachable, timeout, rejected batch, serialization error) never fail end-user requests on the source cluster, and never delay them by more than the wait for the race guard's lock plus the dispatch timeout, each bounded by the dispatch timeout (`CA-12`).
- A batch that cannot be dispatched leaves outbox entries on Keycloak 26.7 and later, which the outbox relay sends in the background (`C-3`); on Keycloak 26.6, or when an entry cannot be written, it is logged at `WARN`, with enough identifiers to reconcile it later, and counted (`CA-26`).
  The SPI does not retry it on the request path, and never sends a failed direct send to the proxy instead.
- The proxy never fails over to the other cluster on its own.
  Only the operator decides which cluster serves traffic, through the cutover state machine.

## C-6 Wire contract

- The SPI encrypts each item's body end to end under the encryption key; the proxy never holds the key and reads only the batch header and the items' clear fields (`CA-18`).
- Every batch is an envelope that carries `schemaVersion`, a batch ID, the source cluster, the realm name, a creation timestamp and the ordered items.
- Readers ignore unknown fields, so a newer contract can add fields without breaking existing readers.
- A field that is absent from an item is not managed by that item.
  The target leaves the corresponding state untouched, so later milestones can widen the payload without changing the meaning of older items.
- The target applies the items of a batch in order, within a single Keycloak transaction.
  Either all items take effect or none do.
- Applying a batch is idempotent: applying it twice yields the same state as applying it once.
- Entities keep their identity across clusters: user IDs, credential IDs and session IDs (`sid`) are copied, never regenerated.
  Realm-level objects (roles, groups, clients) are resolved by name or client ID.
- Session timestamps that Keycloak validates tokens against (user session and client session start, last refresh) are copied from the source, never reset to the apply time.
  Keycloak rejects a refresh token whose `iat` is older than its session's start, so a reset start time would invalidate every replicated session.

## C-7 Echo-loop prevention

- While the target applies a batch, the SPI sets the attribute `MIRROR_INBOUND_APPLY` on the `KeycloakSession`.
  While that attribute is set, the SPI captures nothing.
  This attribute is the only loop guard.
- Replicated entities carry no marker that changes capture.
  Events that genuine client traffic produces on a replicated session are captured like any other.
  Otherwise, refreshes after cutover would not reach the standby cluster, and its session copies would expire before a rollback.

## C-8 Readiness-gated, per-user and per-session ordered delivery

- The proxy keeps one logical queue per target cluster.
- Every batch declares the user IDs, the session IDs and the single-use key hashes it touches, so the proxy can order batches without reading their items.
  Batches that share a user ID, a session ID or a single-use key hash are delivered in strictly increasing `seqId` order, one at a time.
  Batches that share none may be delivered concurrently.
  Items never depend on another user's state, because realm-level objects are frozen during a migration window (`C-14`).
  Ordering per user and per session therefore preserves every causal dependency that `C-4` establishes.
  Removing a session changes no user, so a batch that removes a session whose user it cannot name is ordered by the session ID alone.
  The writes of one single-use record, for example a device code and its approval, are ordered by the hash of its key, which does not reveal the key (`CA-9`).
- The proxy delivers to a target only while that target is ready, as the proxy observes it on the extension's capture report on the cluster's URL (`CA-21`).
  While the target is not ready, batches stay queued.
- A batch that the target explicitly rejects as not applicable is marked failed and stays visible.
  Delivery then continues with the batches behind it.
- Any other failure (network error, timeout, other non-success status) leaves the batch queued.
  The proxy retries it with backoff before any later batch that shares a user ID, a session ID or a single-use key hash with it.
  Once a batch has failed for longer than a maximum retry time, counted while the target is ready, the proxy stops retrying it, marks it failed and logs the users and sessions to resync (`CA-22`).
- Delivery to `BLUE` and delivery to `GREEN` are independent of each other.
- While a cutover runs, from the wait for the target's queue through the drain to its closing step, the proxy delivers a batch for a ready target before it answers the SPI, keeping the per-user and per-session order, bounded by a forward timeout shorter than the SPI's dispatch timeout (`CA-22`).
  So while both clusters serve traffic, a change is applied on the peer before the source cluster answers the client.
  If the forward timeout expires, the batch stays queued and the proxy answers anyway.
- Outside a cutover, the proxy answers the SPI once it has queued the batch and delivers it in the background (`CA-22`).
- With the direct route, batches go from one cluster to the other without the proxy's queue, and each entity's order comes from the race guard, the outbox and the apply's fence (`C-4`); before the drain routes any user, every node sends to the proxy again and both outboxes are empty, so the rules above hold for the whole drain (`CA-27`).

## C-9 Bidirectional symmetry

- Both clusters run the same SPI with the same capture and apply logic.
  The only difference is the configured cluster name.
- The proxy queues a batch from one cluster for the other cluster.
  Rollback uses exactly the same mechanisms as forward migration.

## C-10 Cutover state machine

- The proxy is the only component that decides where public traffic goes.
- Its modes are `BLUE`, `DRAINING_TO_GREEN`, `GREEN` and `DRAINING_TO_BLUE`.
  Every switch between `BLUE` and `GREEN`, in either direction, passes through the matching draining mode.
- While draining, every step of an authentication flow that started on one cluster completes on that cluster, including redemption of the authorization code that cluster issued.
  All other traffic goes to the cluster being drained to.
- Stickiness must work for back-channel requests from confidential clients, so it must not rely only on browser cookies.
  The proxy keeps no per-flow server state; it marks routing information in what the client sends back anyway (cookies, authorization codes).
- Protocol steps the proxy cannot attribute to a cluster follow the mode's default routing.
  Each specification lists which steps are attributed and which fall back.
- A mode change affects only requests that arrive after the change.
  Requests already in progress finish on their original upstream.

## C-11 Plane separation and security

- The public listener only reverse-proxies Keycloak traffic.
  It never exposes Switchyard control functions, and it refuses to forward requests to the SPI's inbound apply endpoint.
- Event ingestion, status and cutover live only on the proxy's management interface.
- All machine-to-machine calls (SPI → proxy, proxy → SPI and, with the direct route, SPI → the other cluster's apply endpoint and capture report) and all management calls are authenticated with a shared secret (`CA-27`).
  The secret is compared in constant time.
- Neither component ships a default secret or encryption key.
  The proxy refuses to start without a configured secret.
  The SPI without a configured secret or encryption key captures nothing and rejects every inbound batch (`CA-18`).
- No secrets, keys or certificates are committed to the repository.
- Logs, status output and error messages never contain the shared secret, the encryption key or credential material (`secretData`, `credentialData`).
- A log line writes each value that a caller or a client can influence, such as a header, a path, an address or a token's claim, as a JSON string of bounded length that escapes every character outside printable ASCII, so no value can forge a log line or change what a terminal shows (`CA-24`).
  Values parsed into a fixed set, such as an enum, and values from authenticated Switchyard components are written as they are.

## C-12 State seams

- The proxy runs as a single instance while Switchyard records; several instances, all in the same mode, may run only while it sleeps (`CA-25`).
  It keeps its state behind abstractions (`CA-15`):
  - `SwitchyardEventStore` for queueing, claiming batches for delivery, acknowledgement and statistics;
  - a sequencer that hands out `seqId` values (`C-4`);
  - a state store that holds the cutover mode, the desired capture state and the timeline in the proxy's state file, and changes the mode only by compare-and-set from an expected mode (`C-10`, `D-77`).
- Ingestion, delivery, routing and management code use only these abstractions, never their in-memory state.
- Milestone 1 provides in-memory implementations.
  Milestone 2i lets the event store spill a target's queue to local files, without changes to the ingestion, delivery or management code (`CA-19`).
- Every implementation keeps the ordering of `C-4` and `C-8`: the proxy acknowledges a batch only after its `seqId` is assigned and the batch is stored.

## C-13 Extension seams, not features

- Differential token analysis and HTTP shadow diffing are out of scope until a specification brings them in.
- The wire contract and the apply pipeline may leave room for them (optional fields, a post-apply hook), but contain no diffing logic and no token claim data.

## C-14 Operational preconditions

Switchyard assumes the following during a migration window, and its documentation requires them:

- `GREEN` starts from a database clone of `BLUE` taken after the SPI was installed and configured on every `BLUE` node; the SPI then captures every realm (`CA-6`).
- Realm keys (signing, HMAC and encryption keys, which the clone already shares) are not rotated, added or reprioritized.
- Both clusters see the same public hostname, so `iss` and cookie settings are identical.
- Periodic LDAP and user federation syncs run only on the active cluster.
- Structural edits are frozen: realm settings, clients, client scopes, protocol mappers, roles, groups, organizations (their settings, domains, identity provider links and groups), identity providers, authentication flows and keys.
  Memberships in groups and organizations are user data and are not frozen.
- Removing the imported users of a user federation and unlinking them are frozen (`CA-14`).
- The user-managed access (UMA) writes of users and resource servers are frozen: the resources that users own, the permission tickets with which they share them, and the user-managed policies (`D-185`).
- While Switchyard records, the proxy enforces the freeze on structural edits and on UMA for the traffic through it; the documentation still requires it for traffic that bypasses the proxy and for writes that the operator's rules open (`CA-23`).
- All traffic to the clusters goes through the proxy: front channel, back channel (token, introspection, userinfo, logout and other client-to-server calls), admin REST and the admin console.
  Only the direct route's calls from one cluster's nodes to the other cluster's apply endpoint and capture report bypass it (`CA-27`).
  Tests and the developer sandbox may reach a cluster directly to observe it.
- Each cluster's URL, which the proxy calls, is a load balancer that routes only to ready nodes (`CA-21`).
- The proxy's management interface and the Keycloak instances are reachable only on the internal network.
- The calls between the components use TLS: the SPI's ingestion calls, the proxy's apply and readiness calls, the direct route's calls between the clusters, and the operator's calls to the management interface (`CA-7`).
  Batches carry credential material, and OTP secrets travel in the form Keycloak stores them, which is not hashed.
  Tests and the developer sandbox may use plain HTTP.
- `BLUE` and `GREEN` never form one Keycloak cluster.
  Network policies block the cluster traffic between them, and allow at most the direct route's HTTPS calls to each other's URL, and, as defence in depth, the clone drops `BLUE`'s JGroups discovery rows and certificate before `GREEN` starts.

Refresh token rotation (`Revoke Refresh Token`) is not a precondition: Switchyard copies its state with the session, so it behaves as on a single cluster (`CA-13`).

## C-15 Testing

- Every requirement in a specification is covered by at least one automated test.
  The feature's plan records the mapping from requirement to test.
- SPI behavior is verified against real Keycloak containers (Testcontainers), not against mocks of Keycloak internals.
- The end-to-end suite runs `BLUE`, `GREEN`, their databases and `switchyard-proxy` on a private network, and uses only secrets generated at runtime.
- Tests must not depend on fixed sleeps for correctness.
  They wait for observable conditions (readiness, queue drained) with bounded timeouts.
- Tests that need an environment of their own or many repeated runs belong to the Maven profile `extended`, which the full verify does not run (`CA-10`).
  The feature's plan names the tasks after which they run, and they run at least once at the end of the feature's implementation.

## C-16 Right the first time

Every operator counts as a first-time operator, and an upgrade has to succeed the first time, because many operators use Switchyard for one upgrade only (`D-128`, `CA-20`).

- A feature that needs a step or a precondition from the operator also lets Switchyard check it, where Switchyard can observe it, before it wakes, drains or switches, and refuse with a message that names the failed check and the next step.
- Documentation alone does not satisfy this rule where a check is possible.
- Log lines and refusals name what to do next, not only what went wrong.
- What repeat users need on top, such as reference checklists, machine-readable codes or an override, adds to the checks and never replaces them; an override names the check it skips and is logged with its caller.

## Governance

- The specifications under `.spec/` are the source of truth.
  If code and specification disagree, implementation stops, and the disagreement is reported and resolved.
- An amendment to this constitution states the changed rule, the reason and the affected specifications.
  It is recorded in `.spec/decisions.md`.
- Each feature's specification sets its milestone scope.
  Work outside the current milestone needs a specification first.
