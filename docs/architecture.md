# Architecture guide

This guide is for contributors who change Switchyard and for Keycloak maintainers who judge what it depends on: it gives a mental model of Switchyard and explains how it works inside Keycloak and the proxy.
Keycloak maintainers find the [Keycloak internals](#keycloak-internals) that Switchyard uses, each with its guard, at the end.
Operators find the reasons behind the steps of the [operations guide](operations.md) here, which describes how to deploy, configure and run Switchyard; the [constitution](../.spec/constitution.md) and the [specifications](../.spec/specs/) are the source of truth.

## Overview

```mermaid
flowchart LR
    users["Browsers and applications"] --> public
    operator["Operator"] -- "status, cutover,<br/>wake, sleep, purge" --> proxy

    subgraph proxy["Switchyard proxy"]
        public["Router<br/>routes by mode and marker"]
        management["Sequencer<br/>ingests batches,<br/>assigns the seqId"]
        queueBlue[("Queue for BLUE")]
        queueGreen[("Queue for GREEN")]
        public ~~~ management
        management --> queueBlue
        management --> queueGreen
        public -. "holds while queued" .-> queueBlue
        public -. "holds while queued" .-> queueGreen
    end

    subgraph blue["BLUE: current version"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    subgraph green["GREEN: new version, on a clone"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database")]
        greenNodes --- greenDb
    end

    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    blueNodes -- "batch after each commit" --> management
    greenNodes -- "batch after each commit" --> management
    queueBlue -- "apply while ready" --> blueNodes
    queueGreen -- "apply while ready" --> greenNodes
    blueNodes -. "direct route" .-> greenNodes
    greenNodes -. "direct route" .-> blueNodes
```

Two independent Keycloak clusters run side by side, each with its own database and its own Infinispan.
They share no cluster traffic; everything goes through the proxy, except the batches of the direct route:

- **Traffic**: users and applications reach Keycloak only through the proxy's public port.
  The mode decides which cluster gets the traffic, and while draining, a login finishes on the cluster where it started.
  While draining, the router also checks the queue of the drained-to cluster and [holds](#the-hold) a request whose user or session still has a batch queued there.
- **Replication**: the Switchyard extension, a Keycloak provider JAR built from `switchyard-spi`, on each node captures every change to users, sessions and single-use records, and sends it to the proxy after the change has committed, with each change's content [encrypted](#encrypted-items) for the other cluster.
  The proxy puts it in order and applies it on the other cluster, usually before the user's request completes.
  With the [direct route](#the-direct-route), which the operator chooses, the nodes send their batches to the other cluster's apply endpoint themselves while the mode is steady, and the proxy carries them only during a switch.
  On Keycloak 26.7 and later, a change that a node cannot send waits in its cluster's [outbox](#the-outbox) until the cluster's nodes send it.
- **Control**: the operator switches the mode, wakes Switchyard or puts it to sleep, and purges the queue of a stopped cluster, through the proxy's management API; the proxy switches only to a cluster that is ready and has caught up.

Both clusters keep the same state for users and sessions, so a session, a token or a cookie from one works on the other, in both directions.
Realm configuration is not replicated, which is why it is frozen during the migration window.

### A change and a switch in sequence

The diagram follows one change from `BLUE` to `GREEN` and then a switch to `GREEN`, in five phases.
The sections below explain each step: [how a change travels](#how-a-change-travels), [ordering](#ordering), [the steps of a switch](#the-steps-of-a-switch) and [the hold](#the-hold).

```mermaid
sequenceDiagram
    autonumber
    actor User as Browser / app
    actor Op as Operator
    participant P as Switchyard proxy
    participant B as BLUE (Keycloak + extension)
    participant G as GREEN (Keycloak + extension)

    rect rgba(70, 130, 220, 0.12)
    Note over User,G: PHASE 1: Steady state, mode BLUE, capture RECORDING
    User->>P: login
    P->>B: route by mode,<br/>mark cookie / code with BLUE
    Note over B: tx commits, extension<br/>notes changed users/sessions
    Note over B: race guard: lock rows,<br/>read snapshot, encrypt for GREEN
    B->>P: POST batch
    Note over P: assign seqId,<br/>queue for GREEN
    P-->>B: accepted
    B-->>P: login response
    P-->>User: login response
    P->>G: apply batch, seqId order<br/>per user/session
    Note over B,G: GREEN decrypts, locks rows,<br/>applies in one tx, captures nothing
    G-->>P: applied
    end

    rect rgba(230, 160, 40, 0.15)
    Note over User,G: PHASE 2: Entry step (mode still BLUE)
    Op->>P: request mode GREEN
    Note over P: deliver new GREEN batches<br/>before answering
    Note over P: wait until queued GREEN<br/>batches applied (≤10 s)
    Note over P: write DRAINING_TO_GREEN<br/>+ deadline to state file
    P-->>Op: draining
    end

    rect rgba(160, 90, 210, 0.13)
    Note over User,G: PHASE 3: Drain, mode DRAINING_TO_GREEN, both clusters serve
    User->>P: token refresh
    Note over P: hold while a GREEN batch<br/>names user/session
    P->>G: route by mode
    User->>P: login step, BLUE marker
    P->>B: route to where it started
    B->>P: POST batch
    P->>G: deliver before answering
    G-->>P: applied
    P-->>B: outcome
    end

    rect rgba(220, 80, 80, 0.13)
    Note over User,G: PHASE 4: Closing step (drain deadline passed)
    Note over P: send nothing more to BLUE,<br/>keep the hold
    Note over P: wait: BLUE in-flight done,<br/>GREEN queue empty
    Note over P: write mode GREEN
    end

    rect rgba(60, 170, 100, 0.13)
    Note over User,G: PHASE 5: Steady state, mode GREEN
    User->>P: any request
    P->>G: route by mode
    G->>P: POST batch
    Note over P: queue for BLUE<br/>(rollback path)
    end
```

## How a change travels

While Switchyard sleeps, the extension captures nothing, and none of this happens; see [Sleeping and recording](#sleeping-and-recording).
While it records:

1. A Keycloak request changes a user or a session, for example a login, and Keycloak writes it through a wrapped provider or a wrapped user model, or emits an event.
2. Inside the Keycloak transaction, the extension records which users, sessions and single-use records changed.
3. After the transaction has committed, the extension takes the [race guard's](#the-race-guard) lock, reads the current state of these users and sessions, encrypts each item's content, and sends them as one batch to the proxy, or with the [direct route](#the-direct-route) to the other cluster, which then applies it as in step 6.
   The user's request waits for this at most about twice the dispatch timeout, once for the lock and once for the answer, and succeeds even if the proxy cannot be reached.
   On Keycloak 26.7 and later, a batch that the extension cannot send becomes entries of the [outbox](#the-outbox), in the same transaction.
4. The proxy gives the batch the next `seqId`, the only sequence number in the system, and stores it in the queue of the other cluster.
5. Outside a switch the proxy answers the extension at once, and a background worker delivers the batch as soon as the other cluster is ready and nothing earlier for the same user, session or single-use record is queued; the cluster's capture report answers `200` only after startup and migration.
   While a switch drains, in its closing step and in its entry step toward that cluster, the proxy delivers the batch first and answers with its outcome, or with `queued` once the forward timeout has passed.
   <!-- R-DLV-8, CA-22, D-67 -->
6. The other cluster decrypts every item and then applies the batch in one transaction through its extension's apply endpoint.
   It marks the Keycloak session as applying a batch, so it captures nothing of it and sends nothing back.

Outside a switch only one cluster serves traffic, so no request can need the change before its batch is applied, and answering after queueing keeps the extension's wait short: the dispatch timeout covers only the way to the proxy, not the other cluster's database, its JVM and the batches queued before.
While a switch drains, both clusters serve traffic, and a fresh login after a password change, a bearer-token or admin REST call and a single-use record must find the change on the other cluster, so the proxy delivers before it answers.

A batch carries the state, not the change: the current user and session as the source read them.
Applying an older state after a newer one would lose a change, so the order matters.

## Ordering

The proxy delivers the batches of one target in `seqId` order whenever they share a user, a session or a single-use record, and delivers unrelated batches concurrently.
A failed delivery is retried with backoff and blocks only the later batches that share something with it, until it has failed for the maximum retry time while the target was ready; the proxy then drops it as failed and frees them.

### The race guard

The `seqId` reflects the order in which the batches reach the proxy.
On one node, Keycloak serializes changes to the same rows; across the nodes of one cluster, two transactions can commit in one order and reach the proxy in the other.
The race guard makes the order in which batches reach the proxy, or the other cluster on the direct route, match the order of the snapshots they carry:

1. After the commit, the extension starts a new transaction and locks the stored rows of the batch's users in ID order: first their rows in Keycloak's user table, then, for users of a user federation without import, the row that Keycloak's federated storage keeps for each, and then the rows of its online and offline sessions.
2. It reads the users and sessions under the lock, sends the batch, and releases the lock once the destination has answered or the dispatch timeout has passed.
   On Keycloak 26.7 and later, it first checks under the lock whether a user or session of the batch, or the user of a session of it, has a pending [outbox](#the-outbox) entry, and if one does, it writes the whole batch to the outbox instead of sending it, so the batch does not overtake the entry.

A change on another node waits for the lock, so it reads its snapshot only after the earlier batch has its place in the proxy's queue.
The lock is a pessimistic row lock that doesn't wait, which Hibernate renders for each database; the extension retries it with a short random backoff until the dispatch timeout has passed since the commit, so it never blocks a Keycloak thread.

If the lock cannot be taken in time, the extension on Keycloak 26.7 and later writes the batch to the outbox, which sends it later under the lock; on Keycloak 26.6, it sends the batch without the lock and marks it unguarded.
A batch whose users and sessions have no stored rows, for example for a user without import who has no local data and sessions kept only in memory, has nothing to lock and is unguarded as well.
A batch that holds only single-use records or revoked tokens carries only what its transaction wrote and needs no lock.

### The apply's fence

The proxy retries a delivery whose request timed out, and then delivers the later batches of the same user, while the first request may still run in Keycloak, for example after it waited for a worker thread.
If the first request applied last, it would overwrite the newer state.
The extension fences each apply against that:

1. The proxy sends with each attempt the header `Switchyard-Apply-By`: the time of the send plus the request timeout, less 5 seconds for the clocks and the commit.
2. The extension applies the batch in a transaction of its own and first locks the rows of the batch's users and sessions, as the race guard does, with a lock that doesn't wait and a retry with backoff until that time.
3. With the rows locked, it checks the time once more; past it, or without the lock in time, it rolls back and answers `503` with `apply_too_late`, and the proxy retries.

A later batch of the same user waits for the lock until an earlier apply that started in time has committed, and an earlier apply that gets the rows only after a later one is past its time and changes nothing.

A direct send carries the same header, the time of the send plus `direct-apply-window`, `5s` by default, while the user's request waits only for the dispatch timeout.
When a direct send gets no answer, it may still run in the other cluster until that time, so the node writes the batch to the outbox with its first attempt no earlier than that time plus 5 seconds, and the race guard's check of pending entries keeps every later batch of the same user or session behind it.
The time is the sender's clock, and the target compares it with its own, so the preflight check refuses a wake and a switch on the direct route while the clocks of two live nodes differ by more than half the smallest window.
The extension answers only after its transaction has committed.
Users and sessions without stored rows, such as new users or users without import, are protected only by the time.

### Kinds of items

The proxy's rules treat the item types of a batch in three kinds:

| Kind | Item types | What applying it does |
|---|---|---|
| State snapshots | `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `SESSION_SYNC`, `USER_SESSIONS`, `SINGLE_USE_PUT` | Replaces the object with the state read on the source cluster, or creates it; a later snapshot of the same object supersedes an earlier one and repairs what it missed. |
| Terminal items | `SESSION_LOGOUT`, `USER_LOGOUT`, `GRANT_REVOKE`, `TOKEN_REVOKE`, `SINGLE_USE_REMOVE`, `USER_DELETE` | Ends an object: a session, the user's sessions, a grant, a token, a single-use record or the user; applied late or twice, it never grants access. |
| Append-only items | `STORED_EVENT`, `STORED_ADMIN_EVENT` | Adds a record to the event store and changes nothing else. |

A terminal item is undone only by a snapshot of the same object that was read before the end reached the cluster it came from, which is what the rules on [sign-outs and session updates](#sign-outs-and-session-updates) prevent.
An offline session takes the ID of the online session it comes from, so a grant given again after a revoke reuses the ID; a late sign-out of it removes the new grant too, which errs on the side of security.

### Sign-outs and session updates

A sign-out on one cluster can race with a session update that the other cluster read just before the sign-out reached it.
When the proxy ingests a sign-out, it drops the queued updates of the signed-out sessions for the cluster the sign-out goes to, and drops later updates of them that the other cluster read before the sign-out arrived there.
A batch whose items were all dropped stays in the queue, empty, so the order of the remaining batches is unchanged.

While draining, both clusters serve the user, so the proxy also sends each sign-out and revoked grant back to the cluster it came from, after every batch for that cluster that names the session or the user.
This errs on the side of signing out: a session that the user started there at the same moment is removed as well, as a sign-out a moment later would.

## Consistency and availability

Switchyard never lets a user's request wait without a bound for the other cluster: each wait has a limit, and when it runs out, Switchyard lets the request go on and gives up consistency with the other cluster for the changes concerned.
Each such case is logged or counted, so it is visible, and is healed either by a later change or by the operator, as the table says.
Only edits that nothing could heal later fail closed: structural edits and unknown writes, which the [freeze](#the-freeze-at-the-proxy) refuses.

The extension sends a batch only after Keycloak has committed its change, so a change stands on its own cluster whether or not it reaches the other one: replication never rolls back, delays or refuses a commit, and the cluster that serves the users is the source of the truth that a resync copies. <!-- C-3, C-5 -->
Sending before the commit, or committing on both clusters together, would make every login depend on the proxy and the other cluster, and would turn their outage into one of Keycloak's.

A batch carries the state, not the change, so a later batch of the same user or session from the same cluster repairs whatever an earlier one missed; this is the automatic healing that most rows rely on.
The other side of it is that the last write wins: the apply replaces the user or session with the batch's state, without comparing versions, so the order of delivery decides, which the [ordering](#ordering) and the [race guard](#the-race-guard) keep for the batches of one cluster.
While draining, both clusters serve, and nothing orders a change on one against a change of the same user on the other at the same moment: each applies the other's state over its own, so they can end with each other's. <!-- L-37 -->
The [holds](#the-hold) narrow this to changes in flight and to logins: a request that names a user in a bearer token or an admin path waits for the batches of that user already queued for its cluster, while the steps of a login name no user that the proxy can read.
What the operator does by hand is a [resync](operations.md#failed-dispatches-and-resync) with the request body of the log line, or a new clone after a crash of the proxy.

| Where | Component | Limit | When it runs out | Accepted consequence | Healed |
|---|---|---|---|---|---|
| Send from Keycloak to the proxy, or to the other cluster on the direct route | Extension | The dispatch timeout, `300ms` by default | The request completes; on Keycloak 26.7 and later, the batch becomes [outbox](#the-outbox) entries, and on 26.6 the extension logs a `WARN` line with the body of a resync. | On 26.7 and later, the change arrives late; on 26.6, the other cluster misses it, and a missed sign-out leaves the session usable there by its refresh token after a switch. | On 26.7 and later, automatically by the outbox; on 26.6, by the next change of the same user or session on the same cluster, a session also by its expiry on the other cluster, otherwise by the operator's resync. |
| The [race guard's](#the-race-guard) lock | Extension | The dispatch timeout, since the commit | On Keycloak 26.7 and later, the batch becomes outbox entries; on 26.6, the extension sends the batch without the lock, marked unguarded, and logs a `WARN` line with the body of a resync. | On 26.6, the batch may overtake an older one of the same user from another node, so the other cluster may keep the older state. | On 26.7 and later, automatically by the outbox; on 26.6, by the next change of the user on the same cluster, otherwise by the operator's resync. |
| The outbox's retries | Extension | `outbox-max-retry-time`, `1h` by default, while the destination is ready; at once for a `422` | The entry becomes a dead letter, logged at `WARN`; the status shows it and the cutover is refused. | The other cluster misses the change until the dead letter is requeued, or a later change repairs it. | By the next change of the same user or session, or by the operator, who requeues or removes the entry. |
| Delivery to the other cluster before the proxy answers the extension, while a switch runs | Proxy | `switchyard.forward-timeout`, `200ms` by default | The proxy answers `queued` and delivers the batch in the background. | A request that the [hold](#the-hold) does not recognise, such as an admin API read or a login with a changed password, may find the old state on the drained-to cluster. | Automatically, once the batch is delivered, usually within seconds. |
| The [hold](#the-hold) | Proxy | `switchyard.hold.timeout`, `2s` by default, and a limit on held requests | The proxy forwards the request. | The request may find the old state, for example a refresh that fails or a session that still works once after its sign-out. | Automatically, once the batch is delivered; a user whose refresh failed signs in again. |
| Delivery retries | Proxy | `switchyard.delivery.max-retry-time`, `5m` by default, while the cluster is ready | The proxy marks the batch failed, lists it in the status and logs its resync body, delivers the later batches of the same users, and on Keycloak 26.7 and later asks the source cluster to write the batch's users and sessions to its outbox. | The other cluster misses the change until the outbox sends it. | Automatically by the source's outbox, or the next change of the same user or session on the same cluster; otherwise by the operator's resync. |
| The queue | Proxy | `switchyard.queue.max-size` per cluster | The proxy rejects the batch, and the extension logs a `WARN` line with the body of a resync. | The other cluster misses the change. | As for a failed delivery. |
| The proxy's restart | Proxy | None: the queue is in memory | The queue is lost; a graceful stop logs per cluster the counts of its batches, a crash logs nothing. With the direct route in a steady mode, the queue is empty, and nothing is lost. | The other cluster misses the changes queued for it. <!-- L-4 --> | By the operator: a [new clone or a resync](operations.md#after-a-proxy-restart). |
| The entry step of a switch | Proxy | 10 seconds for the queue of the drained-to cluster, and on the direct route for the nodes' handover to the proxy and empty outboxes | The proxy refuses the switch and keeps its mode and the route. | The switch waits; no user notices. | By the operator, who requests the switch again. |
| A sign-out while draining | Proxy | None | The proxy sends the sign-out back to the cluster it came from, after the batches queued there. | A session that the user started on that cluster at the same moment is removed too. | By the user, who signs in again; this errs on the side of security. |
| Structural edits and unknown writes while recording | Proxy | None | The proxy refuses the write. | The administrator or client cannot make the change until Switchyard sleeps, unless an operator's rule opens it. | Nothing to heal: the clusters stay consistent. |

## The outbox

On Keycloak 26.7 and later, each cluster keeps the batches that its nodes could not send in an outbox, the rows of Keycloak's `OUTBOX_ENTRY` table in the cluster's own database, so a change that the proxy or the other cluster did not take survives a restart of any node or of the proxy. <!-- R-SPI-72, R-SPI-84 -->
On Keycloak 26.6, the table does not exist, and the extension logs the body of a resync as before.

- **Writing**: when a send fails, times out or is refused, or the race guard's lock is not taken in time, the extension writes one entry per user, session or single-use record of the batch, in the transaction of the race guard, which still holds the lock, so the entry is committed before any later send of the same object.
  An entry of a user or a session names the object and holds no state; one of a consumed single-use record, a revoked token, a stored event or a deletion holds the item in its wire form, sealed under the extension's item key, as nothing could read it again.
  An entry of a session names its user.
- **Ordering**: while a user or session, or the user of a session, has a pending entry, every later batch that names it becomes entries as well, so the outbox's send is the next one for that object and nothing overtakes it.
  Each entry is a row of its own, so a writer never waits for a row that a relay holds.
- **The relay**: every node runs a relay that claims due entries of its own cluster without waiting for rows that another node holds.
  For each object, it takes the race guard's lock and the entries' row locks, claims every pending entry of that object, reads the current state, and sends it, with the items of the claimed entries, in one batch to the destination the node uses at that moment, the proxy or the other cluster; a session goes together with its user when the user has an entry too, user first.
  It deletes the claimed entries after the destination acknowledged the send, which ends within `outbox-send-timeout`, `5s` by default.
  A user or session that no longer exists is sent as a removal or a sign-out, as a resync does.
  The relay retries with a backoff from `100ms`, doubling up to `1m`, and sends nothing while the destination is not ready: the other cluster's capture report does not answer `200`, or the proxy does not answer.
- **Dead letters**: an entry that keeps failing for `outbox-max-retry-time`, `1h` by default, while its destination is ready, or that the destination refuses with `422`, becomes a dead letter, logged at `WARN`.
  It stays until an administrator requeues or removes it through the extension's admin endpoint, and it does not hold back later sends of its object, which may repair it.
- **Clusters**: an entry's kind names the cluster that wrote it, and a relay sends only its own cluster's entries; a clone inherits the entries of the cluster it was cloned from, and each node deletes them when it starts.
- **Counts**: the capture report counts the cluster's pending entries and dead letters in the database on each call and answers `503` when the count fails, so the proxy's status, its readiness and its cutover check see current counts.
- **The proxy's failures**: when the proxy gives up on a batch, or cannot write it to its spill, it asks the source cluster to write the batch's users and sessions to its outbox, which then sends their current state.

## The direct route

The operator chooses the route of replication on the proxy: `proxy`, the default, or `direct`. <!-- R-PRX-110 -->
The proxy stores it in its state file and in the capture record it sends to both clusters, and each node reads it there, as it reads the capture state.
While the route is `direct` and Switchyard records, each node sends its batches with the shared secret to the other cluster's apply endpoint at the extension option `peer-url`, instead of to the proxy, and the proxy's queue stays empty.

- **Choosing it**: the proxy accepts `direct` only when both clusters are ready and every node of both reports that it reaches the other cluster's capture report with the shared secret, which each node checks when the route changes and while it records.
- **Switching**: the apply has no version check, so a batch that waits in the proxy's queue must not arrive after a newer direct send of the same object. <!-- R-PRX-114 -->
  `CutoverRun` keeps the switch as a phase in memory: `EMPTYING` delivers each batch before answering and keeps the route in use `proxy` until neither queue has a batch, `CONFIRMING` writes `direct` to the capture records and still delivers before answering until every live node reports `direct`, and `LEAVING` does the same on the way back until every live node reports `proxy`, as one node may still send directly while another already sends to the proxy.
  The ticker advances the phase, so the drain's end and a restart take the same way; the route endpoint waits for it within 10 seconds and writes `proxy` back otherwise.
  A batch answered as queued in `CONFIRMING` or `LEAVING`, as its delivery took longer than the forward timeout, is logged with its resync body.
- **The fence**: a direct send carries `Switchyard-Apply-By` as the proxy's sends do, see [the apply's fence](#the-applys-fence).
- **Failures**: a direct send that fails becomes outbox entries, never a send to the proxy, whose queue could hold an older snapshot of the same object that would then overtake it; on Keycloak 26.6, which has no outbox, the extension logs the body of a resync.
- **The switch**: the entry step hands the nodes over to the proxy, and the closing step hands them back, see [the steps of a switch](#the-steps-of-a-switch), so the [hold](#the-hold) sees every change in flight from the proxy's queue alone.

## What the extension captures

The extension captures through Keycloak's own extension points, so Keycloak runs unchanged:

| Source | Captures |
|---|---|
| Wrapped user provider and its user models | every change to a user with a stored row: profile, attributes, credentials, required actions, role and group mappings, identity provider links, consents, the not-before time, verifiable credentials, and adding and removing the user |
| Wrapped federated storage | the same for users of a user federation without import, which Keycloak keeps in its federated storage |
| User events and admin events | logins, refreshes, sign-outs, revoked grants, an administrator's removal of a session and sign-out of all of a user's sessions |
| Wrapped single-use store | device and CIBA requests, pushed authorization requests, SAML artifacts, used action tokens, OTP codes, client assertions and DPoP proofs |
| Wrapped revoked token store | revoked tokens with Keycloak 26.7 and later, also with the `stateless` feature |
| Wrapped event store | the user and admin events that Keycloak stores, as written |
| Listener on the stored session rows | a user session's state and notes and a client session's logout action, which change without an event, such as when a SAML single logout starts |

The wrappers delegate to the provider that Keycloak would otherwise select, so its options keep working; the delegate is the provider of the SPI with the highest order after the wrapper, which can be a custom user provider, federated storage or event store.
Selecting a provider by option bypasses the wrapper, and the extension warns at startup.

### User changes

Keycloak changes a user only through its user provider, the user models that the provider returns, and, for users of a user federation without import, its federated storage.
The extension wraps all three, so it sees every change when Keycloak writes it, whether or not an event fires and whether or not the user cache is enabled, for example a login with a recovery code, the counter of an HOTP or a WebAuthn credential, a password rehash, a changed credential label, a periodic user federation sync, or an extension that changes users through Keycloak's API.
Each write adds the user to the transaction's batch, which carries the user's state read after the commit, or a removal if the user no longer exists.
Writes while applying a batch capture nothing, so applying never echoes back.

Because the wrappers see every change, events add no user to a batch: a login or a refresh sends only its session, and an administrator's sign-out of all sessions sends a sign-out, while the new not-before time reaches the batch through the user provider.
Bulk writes that bypass the per-user methods, such as Keycloak's removal of all users of a realm or of a federation, run only in database migrations and frozen edits.
Writes that bypass Keycloak's user API, for example directly in the database, are not captured, so the preconditions rule them out. <!-- D-214 -->

### The user provider and its user models

Each wrapper is a dynamic proxy, not a class:

- `UserProvider` is a set of interfaces that changes between Keycloak versions, and the delegate implements more of them, which Keycloak casts to; the proxy implements every interface of the delegate and forwards each call, including methods that a later version adds.
- It recognizes a write by the method's name and parameters, from a list per Keycloak version, so it also captures the compare-and-swap `updateCredential` of later Keycloak versions, which counts only when it succeeds, without a reference to it at compile time.
  A provider method that is in neither list of reads and writes logs a `WARN` at startup.
- Every `UserModel` that the provider returns, alone or in a stream or collection, gets a user model proxy of its own, which implements every interface of the model and forwards each call.
  Every method of the model that the extension does not list as a read counts as a write, so a setter that a later Keycloak version adds is captured as well.
  Equality, hash code and casts to interfaces behave as without the proxy; Keycloak casts the user models that the provider returns only to interfaces.

### Users without import

A user of a user federation without import, such as LDAP with import off, has no row in Keycloak's user table, and an ID of the form `f:<component ID>:<external ID>`, which names the same user on both clusters because the clone keeps the component IDs and both clusters reach the same federation.
Keycloak keeps what the federation does not store for the user, such as credentials, required actions, role and group mappings, identity provider links, consents and attributes that it stores locally, in its federated storage, which the extension wraps like the user provider.

The extension sends such a user as an item of its own, read from the federated storage only, so building it never calls the federation.
The other cluster writes the item to its own federated storage, through a detached user model that knows only the user's ID and federation link, so the apply never calls the federation either and creates no user row.
A removal of such a user removes the user's local data and sessions on the other cluster, and publishes Keycloak's removal events so its caches and listeners follow.

### Verifiable credentials

From Keycloak 26.7, the OID4VC feature stores, for each user, the verifiable credentials the user can get, one per credential scope, and a record of each issuance to a client, such as a wallet, with its expiry.
The extension sends them with the user and writes them on the other cluster with the same IDs, through Keycloak's entity manager, because Keycloak's own writes generate new IDs.
It reaches them by reflection, because it compiles against the oldest supported Keycloak version, which lacks them.
A cluster whose version does not store them applies the rest of the user and logs a `WARN`. <!-- L-25 -->

### Stored events

The wrapped event store writes each user and admin event first, then captures a copy as Keycloak stored it, with the admin event's representation only if the realm includes it.
The copies travel as values in the batch of the transaction that stored them, like single-use records; an error event, which Keycloak stores in a transaction of its own, gets a batch of its own.
A stored event never changes once written, so a batch that holds only stored events, single-use records and revoked tokens is sent without the race guard's lock.

On the other cluster, the apply writes each event directly to the event store, not through Keycloak's event builder, so the realm's event settings do not filter it and no event listener runs.
It skips an event whose ID is already stored at that time, so a repeated batch or a resync adds no duplicate, and an event whose type it does not know, which it counts.

For Keycloak's JPA event store, the wrapper is a subclass of the JPA store, because Keycloak's expiry of admin events casts the store to that class; <!-- KF-14 --> any other event store gets a plain delegating wrapper.

### Single-use records

Single-use records live outside the user and session data, in Keycloak's single-use store.
The extension replicates them so that a step started on one cluster can finish on the other, and a record used up on one cluster cannot be used again on the other.

- Some single-use writes take effect at once, before the transaction commits, so the extension sends them even when the Keycloak transaction that wrote them rolls back.
- Keycloak 26.6 and 26.8 name pushed authorization requests differently, so the apply side translates their keys.
- Keycloak 26.6 keys a used client assertion or JWT authorization grant by its bare token ID, 26.7 and later by the validator's class name in lower case and the token ID, such as `jwtclientvalidator:<jti>`.
  Neither the key nor the record tells a bare token ID from the other records without notes, so a cluster on 26.7 or later stores each record without notes from a source before 26.7 also under the five prefixes of Keycloak's validators, and a cluster on 26.6 stores a key with one of these prefixes also without it.
  An extra key blocks only a token ID that equals another record's key, until the record expires; a validator of another vendor keeps its own prefix, which the extension does not translate.
- A key can be a bearer secret, so the proxy orders the batches of one record by the hash of its key, and the logs show only that hash.
- Authorization codes and Keycloak's internal refresh locks are not replicated: the proxy routes a code's redemption to the cluster that issued it, and a refresh lock lasts seconds.

### Sessions in the database

Keycloak 26 stores online user sessions in its database by default.
When an administrator removes a single session, Keycloak's event names only the session ID, and the extension reads the session's user from the database, so the proxy can order the removal after that user's other changes.
The race guard also locks the stored session rows.
The apply sets the protocol of each client session that it creates to its client's protocol, because Keycloak sets it only at a login, and a logout skips the client sessions without one: their applications would get no front-channel or back-channel logout.

A SAML single logout changes the user session's state to `LOGGING_OUT`, keeps the application that started it in the user session's notes, and marks each client session it reaches, all without an event. <!-- R-SML-3, D-184 -->
The extension registers a Hibernate listener on the stored rows of user and client sessions, which compares the old and the new data of each updated row and adds the session to the request's batch when one of these changed.
The batch is sent when the request's Keycloak session closes, after the commit, because Keycloak writes the rows while it commits.
The item carries the session's state, and the apply writes the state and replaces the notes of the user session and its client sessions with the item's, so the other cluster continues an open logout from where the first one stopped and asks the applications not yet reached once more.
Online sessions that Keycloak keeps only in memory have no rows, so their state stays on the cluster that changed it. <!-- L-34 -->

## Encrypted items

Each item of a batch travels as its type, a few clear fields, a nonce and an encrypted body.
The body holds all of the item's fields, encrypted with AES-256-GCM under a key that both clusters share and the proxy never holds; the key ID in the batch header names it.

The clear fields are what the proxy needs: the user ID, a session's ID, its offline flag and its clients, a revoked grant's client, the hash and expiry of a single-use key, the ID and expiry of a revoked token, and the ID, type and time of a stored event.
With them, the proxy orders, holds and drops items, and logs each batch it discards with the resync request that heals it, without reading a body.

The authenticated data of each body is the batch's schema version, key ID, realm and source version, with the item's type and clear fields.
So the other cluster rejects an item whose body or clear fields were changed, or that was moved to a batch of another realm or key, and it compares the decrypted fields with the clear ones.
It leaves out the batch ID, the source cluster, the time and the item's position, because the proxy rebuilds batches by design, when it drops superseded items or sends a sign-out back to the cluster it came from, and it is trusted with the order.

The other cluster decrypts every item before it applies any, so a batch with one bad item applies nothing, and is rejected with the key ID and the item's index.
The key ID is a one-way function of the key, an HMAC with a fixed label, so it names the key without revealing it.

## Sleeping and recording

The operator sets one capture state, `SLEEPING` or `RECORDING`, for both clusters through the proxy, which sends it to each cluster's capture endpoint, `/realms/master/switchyard/capture`, with the shared secret.

```mermaid
sequenceDiagram
    participant Operator
    participant Proxy
    participant Node1 as BLUE node 1
    participant Db as BLUE database
    participant Node2 as BLUE node 2
    Operator->>Proxy: POST /q/switchyard/capture RECORDING
    Proxy->>Proxy: write the state file
    Proxy->>Node1: POST capture RECORDING
    Node1->>Db: store the capture record in SERVER_CONFIG, or remove it for SLEEPING
    Node1-->>Node2: cluster notification
    Node2->>Db: read the capture record
    Node1-->>Proxy: capture report
    loop every capture refresh interval
        Node2->>Db: read the capture record
    end
```

- **The capture record**: the node that receives `RECORDING` stores it with the time and the route in Keycloak's `SERVER_CONFIG` table, under one key that does not name the cluster, and the node that receives `SLEEPING` removes it, and deletes the cluster's outbox entries, dead letters included, so a clone made while Switchyard sleeps carries none.
  A cluster started on a clone of the database inherits the record, so it records from its first request when the cluster it was cloned from records.
  It also inherits the outbox entries of the cluster it was cloned from, whose kind names that cluster; each node deletes the entries of another cluster's kind when it starts, and sends only those of its own.
  Without a record, a node sleeps, so a new installation sleeps until the operator wakes it; a `SLEEPING` record that an earlier release stored counts as no record until the next wake replaces it.
- **The notification and the refresh**: the storing node tells the other nodes of its cluster with a cluster event, and each reads the record again in a transaction of its own.
  Each node also reads the record at startup, before Keycloak serves requests, and every capture refresh interval, because a node that starts during a change can read the old record and join after the notification, and a cluster event can be lost in a network split.
- **The gate**: each node keeps its state in one field, and every capture entry point, the event listener, the wrapped user provider, user models and federated storage, the single-use and revoked-token stores, the listener on the session rows and the resync endpoint, returns at once while it sleeps.
  A sleeping node takes no lock, reads nothing and sends no batches, but still applies the batches it receives.
  With Keycloak's metrics on, the entry points of a sleeping node instead record the key of each change in the request's context, as while recording, but read no snapshot, row or user; the commit merges the keys and counts the items per type, without the race guard, the cipher or a send, see [Metrics](#metrics).
- **The node report**: each node also reports to the proxy on its own thread, also while it sleeps: at startup, after each change of its capture state, after each change of its Infinispan view and after each refresh, coalescing requests that arrive while one is sent.
  The report carries the node's name from Keycloak's node info, the view and cluster name of its Infinispan transport, and the cache clusters whose nodes announce themselves in the `JGROUPS_PING` table of the node's database within the last minute, the staleness timeout of `KEYCLOAK_JDBC_PING2`.
  Keycloak before 26.7 records no time in that table and a node without a transport has no view, so such a node reports only its own cache cluster or none.
  It also carries the facts a preflight checks: the versions, the encryption key's ID, the dispatch timeout, the providers of each SPI that Switchyard wraps and those whose default is not Switchyard's wrapper.
  At orderly shutdown the extension stops new reporter and relay work, waits up to one second for both workers together, and attempts a marked departure from its cached report with current direct-send counts, using the same five-second timeout as a report.
  The proxy removes only the report of that process, identified by its incarnation; a missing departure or an earlier report arriving later leaves the existing silent-node rules as the fallback.
  This is a best-effort status signal, not a barrier for Keycloak requests or a guarantee that every earlier report has finished.
- **The preflight endpoint**: the facts that the cluster's database holds come from the extension's preflight endpoint on request, in a transaction that it rolls back, rather than in every report.
  Per realm, it reads whether user-managed access is allowed and, through Keycloak's workflow provider bound to that realm, the enabled workflows with a step whose `after` is a positive duration, a `schedule.after`, or rows in `WORKFLOW_STATE`; the vendor and version come from the JDBC metadata.
- **The proxy**: it reads each cluster's capture report on every readiness check, sends the desired state again with backoff to a cluster that reports another one or cannot be reached, so a cluster that starts later gets it, and refuses a request that starts a switch unless both clusters record.

## The proxy's state

The proxy keeps its mode, the desired capture state and the chosen route in a state file in a directory of its own, which an operator mounts from a persistent volume.
It writes a temporary file in that directory, syncs it to disk and renames it over the old file before it acts on a change, so a restarted proxy routes to the cluster the operator last chose.
The queue and the `seqId` counter stay in memory, and a graceful stop logs the batches it discards.
The [spill](#the-spill-of-the-queue) only saves memory: the proxy empties its files when it starts, so a restart still loses the queue.
With the [direct route](#the-direct-route) in a steady mode, the nodes send nothing to the proxy, so its queue stays empty, and a restart loses no change.

## The indexes of the queue

The queue keeps its batches in memory in indexes, so each operation costs O(1) or O(log n) with tens of thousands of batches queued. <!-- R-PRX-91 -->
Every batch is in a chain, ordered by `seqId`, for each of its hold keys, and a batch is ready when it heads the chains of all its ordering keys; the claim takes the lowest ready `seqId` from a set of these.
A batch in its retry delay waits in a separate map until the delay passes, and the counts, the oldest batch and the sign-out rules read their own indexes, not the queue.
A batch leaves the queue in one place, which updates every index.
Each batch has a future that completes when it ends, and the [hold](#the-hold) waits on the future of the last batch that names its keys, so an end releases it and nothing polls.
One lock guards both queues, as each step under it is short.

## The spill of the queue

The queue of the cluster that serves no traffic can grow for hours, for example while an operator builds that cluster from a clone, so beyond `switchyard.queue.memory-size` the proxy writes its batches to files in `switchyard.queue.spill-directory`, up to `switchyard.queue.max-size` for memory and files together.
The serving cluster's queue never spills, and neither queue spills while draining, so at most one cluster spills, and a cutover waits until the spill is read back.
The files are scratch space and not a store: the proxy deletes them when it starts, so they need no format that survives a version and no recovery.

### Inside the store

The spill is part of the store, as a source that refills memory, not a second store. <!-- D-222 -->
The claims, the rules on sign-outs and the accounting work only on batches in memory, as before.
Once a batch for a target goes to the spill, every later batch for that target follows it until the spill is read back, so memory holds the lowest `seqId`s and no batch passes another.
The ingest decides per batch whether its target may spill, from the mode and the options, and the store assigns the `seqId` and hands the batch to the target's writer under its lock. <!-- D-223 -->
The proxy answers the extension once the batch is handed over, without waiting for the write, so a slow disk stays out of the extension's request path; at most 10,000 batches wait for a writer, and the proxy rejects further ones as for a full queue.

### Threads and files

Each target has a writer thread and a reader thread of its own, `switchyard-spill-writer-<cluster>` and `switchyard-spill-reader-<cluster>`, apart from Vert.x's event loop and its worker pool, because a write to a file can block on the disk. <!-- D-224 -->
The writer appends each batch as one record, in `seqId` order, without forcing it to disk; a failed write cuts the file back to its last complete record and fails that batch alone.
It writes segments `spill-<cluster>-<n>.seg` of 64 MiB, and opens the next one before the current one is full, so no write waits for a file's creation.
The limit counts what the spill takes on disk: each spilled batch as its record, the records read back from a segment not yet deleted, and the files not yet deleted of a spill that has ended.
A segment's bytes stay in the count until its file is deleted: when a delete fails, the writer retries it at each rollover and logs one `WARN` line per segment.
While a target may spill, the admission keeps room for one batch of the largest size, 16 MiB, and the reader refills memory only while the count plus the next record stays within `switchyard.queue.max-size`, so the read-back never passes the limit. <!-- D-273 -->
The writer checks the limit again with the record it has serialised, which can be larger than the batch the extension sent, and fails the write rather than pass it, so the files never take more than `switchyard.queue.max-size`. <!-- D-233 -->
The reader refills memory, in `seqId` order, once memory falls below half `switchyard.queue.memory-size`, deletes each segment it has read to its end, and switches the target back to memory when it has read everything written.

### What the proxy keeps of the spill

The proxy keeps a summary of a target's spill in memory, not data per spilled batch, so its heap does not grow with the number of spilled batches: the number and the bytes of the batches not yet read back, the `seqId`, size and time of acceptance of the first record not yet read back, and of the record after it while the writer has just written it. <!-- R-PRX-106 D-279 -->
The status, the oldest batch's age, a purge's count and `seqId` range and the shutdown's report, which logs one line per cluster, take their numbers from the summary, the queue's counters and ends, and the batches that wait for the writer, which are in memory already and counted.
After the reader has read a record, it reads the next record's header, outside the store's lock, and under the lock makes it the first record not yet read back; a record that the writer wrote after that read is the one the writer kept as the second unread record.
The reader checks that each record it reads is the first one not yet read back, and loses the spill as for an unreadable record otherwise.

A record is a header in clear, followed by a nonce, the batch's trace context and JSON encrypted with AES-256-GCM, and the tag, so it adds 64 bytes and the trace context to the JSON.
The header holds the batch's `seqId`, its size, the time the proxy accepted it and the length of the rest. <!-- D-280 -->
The key is random, generated when the proxy starts and kept only in its memory; the nonce is a random prefix and a counter that both targets share, so no nonce repeats under the key. <!-- D-225 -->
The whole header is the associated data, so a record cannot be swapped for another, and a changed size or time fails the authentication.
The items' bodies are encrypted end to end already; the second encryption covers the fields in clear, such as the user and session IDs.
A record that cannot be read, decrypted or parsed loses the target's unread batches: the proxy deletes its spill and shows that the cluster needs a new clone.

### Behind its spill

A cluster is behind its spill from its first spilled batch until it has taken the last one, which the store tells from the last spilled `seqId` and the first one still open. <!-- D-226 -->
Until then, the cluster's database lacks changes of the serving cluster, so a snapshot that it sends, read from that database, may undo a newer change waiting in its spill.
The proxy therefore splits what a cluster behind its spill sends, by the [kind of each item](#kinds-of-items): <!-- D-221 -->

- terminal and append-only items go to the serving cluster as usual;
- sign-outs, revoked grants, used single-use records and deleted users also go back to the cluster that sent them, behind its spill, as while draining;
- state snapshots go nowhere: the proxy parks their keys, the realm with the user ID or the session ID, in an encrypted key file `keys-<cluster>.dat` in the spill directory;
- changed single-use records are dropped, as their keys reach the proxy only hashed and cannot be resynced.

Once the cluster has caught up, the proxy reads the parked keys in order and asks the cluster's extension to resync them, per realm, one request of at most 100 keys at a time, through the extension's endpoint for the proxy's resync, with the shared secret. <!-- D-227 D-228 -->
The extension reads the current state under the race guard, as for an administrator's resync, and sends it as ordinary batches for the other cluster.
A cutover waits until no cluster spills, has parked keys or runs their resync.

## Routing

| Mode | Regular traffic goes to | Login flows and code redemptions started on the other cluster go to |
|---|---|---|
| `BLUE` | `BLUE` | `BLUE` |
| `DRAINING_TO_GREEN` | `GREEN` | `BLUE`, where they started |
| `GREEN` | `GREEN` | `GREEN` |
| `DRAINING_TO_BLUE` | `BLUE` | `GREEN`, where they started |

The proxy marks the `AUTH_SESSION_ID` cookie and the authorization code with the cluster that issued them, and while draining routes a request with a marker to that cluster.
While Switchyard sleeps, it adds no markers but still strips them, so the cookies and codes that Keycloak sees and issues stay unchanged once the proxy is gone.
Every other request follows the mode, and works on either cluster because its state is replicated.

Keycloak may serve on a relative path, its `--http-relative-path`, which both cluster URLs then carry; the proxy forwards each request's path unchanged. <!-- R-CFG-6717, R-PRX-67111 -->
Its rules read the path below the relative path. <!-- R-PRX-67109 -->
The rules that split the path into segments, for the extension's paths, the freeze and the hold's admin paths, remove the relative path's segments from each form that begins with them. <!-- D-67301 -->
The rules that match the raw path by pattern, for the routing by markers and the selection of token and logout requests, get the raw path without its raw prefix. <!-- D-67302 -->
A path outside the relative path stays whole, and the rules apply to it as to a Keycloak at `/`, which fails closed, as Keycloak serves nothing there but a redirect from `/`. <!-- R-PRX-67110 -->

### The steps of a switch

An operator requests `GREEN` or `BLUE`, never a draining mode.
A request for the other cluster's mode starts with the entry step: the mode stays, the proxy delivers each new batch for the drained-to cluster before it answers, and the request waits, without blocking, until the batches that were queued for the drained-to cluster at the request are applied or failed.
With the [direct route](#the-direct-route), the entry step first hands the nodes over to the proxy: it sends the capture record with the route `proxy` to both clusters, and waits until every live node reports that route and both outboxes are empty, so that every later change of either cluster passes through the queue that the [hold](#the-hold) reads; only then does it wait for the queue.
Under load the queue is rarely empty, but once new batches are delivered before the answer it only shrinks, so the wait ends.
A batch accepted more than 10 seconds before the request, or a queue not applied within 10 seconds, refuses the request and the mode stays; only the drain is a mode, so the entry step is not in the state file, and a restarted proxy repeats its checks on the next request.
Then the request starts the drain: the proxy writes the draining mode and the end of the drain, the drain's deadline, to its state file, and routes as the table says until the deadline.
A new request for the same mode moves the deadline to its own drain time, so a drain time of `0s` ends the drain at once, and a request for the mode the switch left returns to it at once.
A proxy that restarts during a drain resumes it with the stored deadline, or goes on to the closing step when the deadline has passed.

When the deadline has passed, the closing step runs: the proxy sends nothing more to the drained-from cluster, not even a request with a marker for it, keeps the [hold](#the-hold), and waits until the requests in flight to the drained-from cluster have finished, and the queue of the drained-to cluster is empty.
Then it switches to the new mode, and sends the chosen route to both clusters again.
An outbox entry sent after the switch would carry the drained-from cluster's state over newer changes of the new one, which is why the proxy refuses to start a cutover while an outbox holds an entry, and reads both clusters' capture reports at that moment.
The closing step does not wait for an entry that arises during the drain, as a send that keeps failing would hold the switch for the outbox's retry time.
The wait is safe because Keycloak answers a request only after the extension has dispatched the batches that the request created, so a request that has finished has its batches in the queue, and a queue that is empty has delivered them.
The proxy counts the requests in flight per cluster, and counts a request at the moment it routes it, so no request reaches the drained-from cluster without being counted.

### Protocol steps while draining

While draining, each protocol step goes to the cluster where it works:

| Step | Routed by | Works on the drained-to cluster because |
|---|---|---|
| Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker | routed to where it started |
| Authorization code redemption | code marker | routed to where it started |
| Refresh, revocation, introspection, user info, logout | mode | sessions are replicated |
| Device authorization: verification and polling | mode | the device and user code records are replicated |
| CIBA: callback and polling | mode | the request and result records are replicated |
| Pushed authorization request, then authorization | mode | the request record is replicated; the authorization request starts a browser flow on the drained-to cluster |
| SAML artifact resolution | mode | the artifact record and the client session note that holds the response are replicated |
| OIDC logout confirmation, shown for a logout without an ID token hint | `AUTH_SESSION_ID` marker | routed to where the logout started, which alone has the logout's authentication session <!-- D-183 --> |
| SAML single logout: the `LogoutResponse` of each application to the realm's SAML endpoint, with a `SAMLResponse` in the query or the form | `AUTH_SESSION_ID` marker | routed to where the logout started, which alone keeps the logout's authentication session; after the drain, the other cluster continues from the replicated state `LOGGING_OUT` of the user session, which with sessions only in memory stays where the logout started, and a front-channel logout that outlasts the drain then fails at its next application <!-- L-34, D-182, D-184 --> |
| Action token link from an email | `AUTH_SESSION_ID` marker if the browser has one, otherwise mode | routed to where it started, or the token is signed with the shared keys and its single-use record is replicated; a token bound to a login that only the other cluster has starts a new flow, or fails for an identity provider account link <!-- L-16 --> |

### The hold

While draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy reads keys from the request, each as the extension names it in a batch's ordering or hold keys:

| Request | Keys it holds by |
|---|---|
| Any request with the `KEYCLOAK_IDENTITY` cookie | The user (`sub`) and the session (`sid`) of the cookie. |
| The token, revocation, introspection and logout endpoints | The user and the session of the `refresh_token`, `token` or `id_token_hint` parameter. |
| A request with `Authorization: Bearer` and a JWT of three parts | The user and the session of the token, so user info, the Account Console and custom REST endpoints are held. <!-- R-PRX-67 --> |
| A path below `/admin/realms/{realm}/`, `/admin/api/{realm}/` or `/realms/{realm}/scim/v2/` | The user of each pair of segments `users/{id}` or `Users/{id}`, and the session of `sessions/{id}`, so the admin API, the Admin Console's `ui-ext`, the admin API v2, SCIM and an extension's own endpoints are held without a list per endpoint. <!-- R-PRX-66, D-212 --> |
| A token request with a `device_code` | The hash of the device code's single-use record, as the extension names the record in a batch. <!-- R-PRX-64 --> |
| A token request with the CIBA grant | The realm: the store adds it to a batch's hold keys when the batch has a single-use record, as the poll's `auth_req_id` does not name the record that the extension captures. <!-- R-PRX-65, D-210 --> |

It reads them without checking signatures, because they only delay the request.
While a batch queued for that cluster has one of the keys, the proxy holds the request, up to the hold timeout, and then forwards it.
The hold waits for the end of the last such batch and asks again when it ends, as batches can end in any order, so it wakes on the event and not on a timer that checks the queue. <!-- R-PRX-91 -->

## The freeze at the proxy

Switchyard replicates users, sessions and a few short-lived records, not the realm configuration, so while it records, the proxy refuses the writes it does not replicate. <!-- C-14, D-126 -->
The check runs first in the interceptor of the public listener, before the cutover's admission and [the hold](#the-hold), so a refused write never counts as a request in flight and never waits for a batch. <!-- D-193 -->
It looks only at `POST`, `PUT`, `PATCH` and `DELETE` under `/admin/` and `/realms/{realm}/`, which HTTP does not define as safe.

The proxy splits the path into segments in every form that Keycloak resolves, decoded before and after the split, without matrix parameters, empty and `.` segments, and with `..` resolved, as it does for the extension's paths.
It matches each form against the operator's rules and then the built-in rules, segment by segment, the first matching rule deciding; a write is frozen when any form is frozen, and unknown when any form is unknown and none is frozen. <!-- R-PRX-58, D-195 -->
The built-in rules are a YAML resource in the format of the operator's file, one set for every supported Keycloak version, because the proxy serves two versions at once. <!-- D-197 -->
Only SCIM's group membership needs the body: the proxy reads up to 1 MiB of a `PATCH` of a SCIM group, opens it when it changes only `members`, and sets the body back for Keycloak. <!-- D-198 -->

Without a state file, the proxy does not know yet whether a cluster records, so it freezes as if Switchyard recorded until each cluster has answered or failed its first capture report, about one readiness interval, and then follows the capture state it adopted. <!-- R-PRX-100, D-270 -->
It waits for the first report and not for the adoption, which never ends before `GREEN` exists.

A refusal answers from the interceptor without contacting a cluster, and keeps the connection open, so the admin console keeps its connection. <!-- D-204 -->
Its body holds a message and a reference: the first bytes of an HMAC of the rule's name or the unknown key, under a key the proxy draws at each start, so the log names the rule for the reference while the caller learns nothing about it. <!-- D-205 -->

The proxy enforces the freeze at its edge and not inside Keycloak, by wrapping the client, realm, role and group providers, for two reasons.
Keycloak writes structural data itself at runtime, such as a client's registered nodes, `notBefore`, a client secret's rotation and default roles, so a wrapper that rejects writes inside Keycloak's transactions would break logins and token requests.
And the proxy sees every request at one place, independent of Keycloak's internals, which change between versions; a provider wrapper would see only the writes of the providers it wraps, while an unknown endpoint at the proxy fails closed. <!-- D-126 -->
The price is that traffic which bypasses the proxy is not refused, so the preconditions send all traffic through it, and the operator makes each write that their rules open on both clusters.

## Tracing

With tracing enabled, each hop of a batch records an OpenTelemetry span and passes its context on in the W3C `traceparent` header:

```mermaid
flowchart LR
    request["Keycloak request<br/>(BLUE)"] --> dispatch["switchyard dispatch<br/>(extension on BLUE)"]
    dispatch -- "traceparent" --> ingest["switchyard ingest<br/>(proxy)"]
    ingest --> deliver["switchyard deliver<br/>(proxy, per attempt)"]
    deliver -- "traceparent" --> apply["switchyard apply<br/>(extension on GREEN)"]
```

The extension uses Keycloak's `TracingProvider`, so it follows Keycloak's `tracing-enabled` option and sampler: the dispatch span is a child of the request that committed the change, and the apply span a child of the span that Keycloak's HTTP server continued from the delivery.
The proxy uses Quarkus' OpenTelemetry extension, keeps the ingest span's context with the queued batch, and starts each delivery attempt as a child of it, so a batch delivered minutes later still joins its trace.
A batch read back from the [spill](#the-spill-of-the-queue) takes that context from its record, so its delivery attempts join the trace of its ingest, even hours later. <!-- R-TRC-7 D-232 -->
The spans name the batch, never the users, sessions or single-use keys in it.

## Metrics

The extension registers its meters in Keycloak's Micrometer registry, which serves them with Keycloak's own on `:9000/metrics`.
One holder creates every meter once when the extension's factory starts, for the fixed sets of its tags, such as each item type in both capture states, so a capture hook only increments a meter it holds and looks up nothing by name.
When Keycloak's metrics are off, the holder is a no-op whose methods return at once, and a sleeping node returns at once from every capture entry point as before.
While recording, the commit counts the items of each batch, records the length of the JSON body it sends, which is what the proxy counts against its queue's limit, and times the send; the race guard times the wait for its lock over all retries.

The proxy registers its meters in one bean when it starts.
Its gauges read the state it keeps for the status JSON, such as the mode, each cluster's readiness and capture report, and each target's queue, and new counters cover only what it did not count before, such as delivery attempts, held requests and refused writes.
Quarkus' Micrometer extension serves them on the management interface at `/q/metrics`, with the JVM's metrics but without those of the HTTP server, HTTP client and Vert.x, whose tags would carry the paths of the public traffic.

The replication lag is the time from the proxy accepting a batch to its apply at the target, measured only for a fresh batch: one that found no batch of the same target waiting when the proxy accepted it, that is, no queued batch that is neither in delivery nor sharing a key with one in delivery.
A batch that queues behind others, for example while the target is down, would measure the outage rather than the replication, so it counts in the queue's age instead.
The proxy marks the batch when it stores it, and records the lag when the target answers its delivery, also when the ingestion waits for that apply while draining; the tag `draining` tells the two apart.

## Keycloak internals

This section is for Keycloak maintainers who judge which changes in Keycloak could break Switchyard, and for contributors who add a Keycloak version.
Switchyard uses Keycloak's provider interfaces where they suffice, and the internals below where they do not; each entry names the guard that catches a change across Keycloak versions. <!-- C-2 -->
The [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) propose the changes in Keycloak that would remove the need for an internal.

The guards are:

- **Build**: the extension compiles against the oldest supported Keycloak version, so a class or a signature that changes there fails the build.
- **Tests**: the end-to-end tests run every supported upgrade path every night, so a change in a newer version fails them; a maintainer also runs them against Keycloak's nightly build.
- **Probe**: the extension detects at runtime whether a class or a method exists, and falls back to what the older version does.
- **Startup line**: the extension logs a `WARN` line at startup for what it cannot see.
- **Fail open**: an error on the capture path is logged, and Keycloak's request completes. <!-- C-5 -->

Inside Keycloak, the extension uses:

| Internal | What for | Guard |
|---|---|---|
| The JPA entities `UserEntity`, `FederatedUser` and `PersistentUserSessionEntity`, with pessimistic row locks that do not wait | The [race guard](#the-race-guard) locks the rows of a batch's users, of users without import and of sessions; Keycloak 26.6 reports a busy lock as `LockTimeoutException`, 26.8 as `PessimisticLockException`, and the extension accepts both. | Build; tests; fail open: a batch whose lock it cannot take is sent unguarded, with a `WARN` line. |
| The JPA entities of verifiable credentials, `UserVerifiableCredentialEntity`, `IssuedVerifiableCredentialEntity` and their federated forms, through Keycloak's entity manager and by reflection | The apply writes [verifiable credentials](#verifiable-credentials) with the source's IDs, which Keycloak's own methods would replace; the classes exist only from Keycloak 26.7. | Probe: resolved once, and if a class or method is missing or changed, the extension logs a `WARN` line and neither sends nor applies verifiable credentials; tests. |
| `ParEndpoint.buildCacheKey(String, String)`, by reflection | Whether this version keeps pushed authorization requests under a key with the realm ID, as 26.8 does, so the apply translates the key. | Probe, which also detects a backport; tests on the path from 26.6 to 26.8. |
| The class `DefaultJWTAuthorizationGrantValidator`, by name, and the prefixes of the five JWT validators | Whether this version keys used client assertions and JWT authorization grants with the validator's prefix, as 26.7 does, so the apply translates the key. | Probe, which also detects a backport; tests on the path from 26.6 to 26.8. |
| The keys of the single-use store: the prefixes `code:` and `refreshLock:`, and the suffix `.revoked` | The extension skips authorization codes and refresh locks, and keeps revoked tokens in the single-use store on versions without `RevokedTokenProvider`. | Tests. |
| `RevokedTokenProvider`, compiled against a copy of the interface that the JAR leaves out | The wrapped revoked token store of Keycloak 26.7 and later. | Probe for the interface; tests. |
| The message `Maximum allowed refresh token reuse exceeded` of the `REFRESH_TOKEN` error event | Keycloak detaches the client session on a reused refresh token and reports it only with this error. <!-- KF-12 --> | Tests. |
| The resource paths of admin events, such as `users/{id}/logout`, `users/{id}/consents/{client}` and `sessions/{id}`, and the `offline` field of a removed session's representation | The sign-outs, revoked grants and removed sessions that an administrator causes. <!-- KF-1, KF-5 --> | Tests. |
| `UserSessionPersisterProvider`, and the session provider loading a session from the database | The apply writes sessions with the source's start times through the persister and lets the session provider load them, which needs Keycloak's persistent sessions; the removal of a session reads its user from the stored row. | Tests; the operations guide asks to [keep online sessions in the database](operations.md#keep-online-sessions-in-the-database). |
| Hibernate's listener registry, `PostUpdateEventListener`, and the entities `PersistentUserSessionEntity` and `PersistentClientSessionEntity` with the fields `state`, `notes` and `action` in their `DATA` JSON | The [listener on the session rows](#sessions-in-the-database) sees a logout's state, which raises no event. <!-- KF-17 --> | Tests on both versions; fail open: an error is logged with a `WARN` line, and a missing field counts as a change. |
| `UserSessionModel` and `AuthenticatedClientSessionModel` implemented by detached models | The persister reads the replicated session from them. | Build; tests. |
| `UserSessionManager` | The apply revokes offline tokens and removes a client from an offline session as Keycloak does. | Build; tests. |
| `UserStoragePrivateUtil.userLocalStorage` and `UserManager.removeUser` | The apply and the snapshot read and write the user's local copy, past the user cache and the federation, and remove it with Keycloak's events. | Build; tests. |
| `UserCache.evict` with a detached user model | The apply evicts users without import, which have no stored model, from the user cache. <!-- KF-15 --> | Tests. |
| The Infinispan cache classes `UserCacheSession` and `InfinispanOrganizationProvider` | The apply invalidates the cached organization memberships of a user without import, with the cache keys of `InfinispanOrganizationProvider.registerMemberInvalidation`, which is not public; the keys are the same in 26.6 and 26.8. | Build; tests; skipped when the user cache is another class. |
| The JPA entity `OutboxEntryEntity` and its `OUTBOX_ENTRY` table of Keycloak 26.7 and later, through the extension's own JPQL, compiled against a copy of the class that the JAR leaves out | The [outbox](#the-outbox): the extension writes, claims and deletes its entries with row locks that do not wait, and does not use Keycloak's `OutboxStore`, whose drain and purges follow the rules of Keycloak's own signals. | Probe: on Keycloak 26.6, which has no such entity, the extension uses no outbox and logs resync bodies; tests on both versions. |
| `ServerConfigStorageProvider` and its `SERVER_CONFIG` table | The [capture record](#sleeping-and-recording), which a clone inherits. | Build; tests; a failed read logs a `WARN` line and keeps the node's state. |
| `ClearCacheEvent`, sent through `ClusterProvider` under the task key `switchyard-capture` | The notification of a capture change to the other nodes; Keycloak marshals cluster events with ProtoStream and offers no way to register a schema, and reuses `ClearCacheEvent` the same way. | Build; tests; a lost notification only delays the change until the capture refresh interval. |
| The Infinispan `Transport` of Keycloak's embedded cache manager, its view listener, and the `JGROUPS_PING` table with its `last_update` column of Keycloak 26.7 and later | The [node report](#sleeping-and-recording): the node's view and the cache clusters on its database. | Build; tests on both versions; without a transport or the column, the node reports only its own cache cluster, and a failed read logs at `DEBUG`. |
| A subclass of `JpaEventStoreProvider` | The wrapped event store, when the delegate is Keycloak's JPA store, because `JpaEventStoreProviderFactory` casts the store to that class to clear expired admin events. <!-- KF-14 --> | Build; tests. |
| The interfaces of `UserProvider`, `UserFederatedStorageProvider` and `UserModel`, and which of their methods write | The [dynamic proxies](#the-user-provider-and-its-user-models) implement every interface of the delegate, because Keycloak casts to interfaces such as `UserCredentialStore`, and rely on no Keycloak code casting a user model to a class. <!-- KF-16 --> | Startup line for a provider method in no list, which the tests check on both versions; every unlisted method of a user model counts as a write. |
| The order of provider factories | The wrappers have the order `100`, above Keycloak's highest, `1`, and delegate to the factory with the next highest order. | Startup line when Keycloak selects another provider, or finds none to wrap. |
| Provider factory dependencies and the `TimerProvider` | The listener closes before its dependencies, including the timer, so it can cancel its scheduled work and attempt a node departure. | Tests on both versions; the bounded wait does not assume that requests or workers have stopped. |
| `AdminRealmResourceProvider` and `AdminPermissionEvaluator` | The resync endpoint under the admin REST API, with Keycloak's check for `manage-users`. | Build; tests. |

The proxy uses no Keycloak class, but it relies on how Keycloak behaves on the wire:

| Behaviour | What for | Guard |
|---|---|---|
| The `AUTH_SESSION_ID` cookie and the `code` parameter of an authorization response | The proxy appends its cluster marker to them and strips it before it forwards a request. | Tests. |
| The paths of login flows, `/realms/{realm}/login-actions/` and `/realms/{realm}/broker/`, and of the token endpoints | The proxy routes a continued login by its marker, and holds token requests while draining. | Tests. |
| The `KEYCLOAK_IDENTITY` cookie and the tokens, with the claims `sub` and `sid` | The [hold](#the-hold) reads the user and the session from them, without checking signatures. | Tests; a payload it cannot read holds nothing. |
| The admin paths that name a user as `users/{id}` and a session as `sessions/{id}`, and the key of a device code's single-use record | The [hold](#the-hold) reads the user, the session and the record from them. | Tests; the recipe for a new Keycloak minor checks the admin API v2's paths. |
| The `X-Forwarded-*` headers in the form that Keycloak's Quarkus reads, with the address bare in `X-Forwarded-For` and the port within `X-Forwarded-Host` | The proxy sends them with `switchyard.proxy-headers=xforwarded`. | `XForwardedIT` in the extended tests. |
| How Keycloak resolves a path, with percent-encoded characters, dot segments, repeated slashes and path parameters | The proxy answers `404` to the extension's paths in every form that Keycloak resolves to them. | Tests. |
| Keycloak on `--http-relative-path` serves nothing outside the path but a redirect at `/`, matches the path by whole segments and case-sensitively, and answers `400` to a path that is not normalized | The proxy reads a path below the relative path and leaves any other as it is. | `ContextPathIT` in the extended tests sends the measured forms straight to a node of each version. |
