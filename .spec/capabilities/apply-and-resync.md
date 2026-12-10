# Apply and resync

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of how the Switchyard extension applies a batch that the proxy delivers to the target cluster, and how a resync brings the target level with the source again: the apply endpoint, the apply of each item type, the check of encrypted items, the guard against loops, the administrator's resync and the proxy's resync of parked keys.
It collects the requirements `R-APL-*` and `R-RSY-*` of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [018](../specs/018-queue-spill/spec.md), [023](../specs/023-review-findings/spec.md) and [026](../specs/026-durable-replication/spec.md), and the requirements `R-SPI-*` of those specs that concern applying, as they hold now.
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-APL-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-spi`, in the packages `org.keycloak.switchyard.spi.apply` (the apply endpoint, the proxy's resync endpoint and one writer per kind of data), `org.keycloak.switchyard.spi.resync` (the administrator's resync endpoint) and `org.keycloak.switchyard.spi.capture` (`Resync`, which reads and sends a resync batch under the race guard); the proxy's resync of parked keys lives in `ParkedKeyResync` of `switchyard-proxy` ([code map](../../docs/development/code-map.md)).

## Goal

The target cluster ends in the state of the source for every user, session, single-use record, revoked token and stored event that a batch carries, however often the batch arrives, without calling a user federation, sending back-channel logouts or sending the batch back (`C-6`, `C-7`).
A batch that the target cannot apply as a whole changes nothing and names why.
When a batch is lost, or a cluster falls behind its spill, a resync sends the current state of the named users, sessions, revoked tokens and stored events again, so both clusters converge without a new copy of the database.

Personas: the [on-call SRE](../personas.md#on-call-sre), who runs a resync from a `WARN` line, the [administrator](../personas.md#administrator-new-to-switchyard), who reads a rejected batch's reason in the status, and the [security reviewer](../personas.md#security-reviewer), who checks that the target applies only items sealed with the configured key.

## Scope

In scope: the extension's apply endpoint and its answers, the apply of each item type, the decryption and check of items before the apply, the guard that keeps an apply from being captured again, the administrator's resync endpoint and the resync batch, the proxy's acceptance of a resync batch, and the proxy's resync of parked keys with the extension's endpoint for it; the answer to a model exception, the administrator's calls on the outbox, and the resync into the outbox.

Out of scope:

- Recording a change on the source and dispatching its batch, including the race guard of the capture and the `WARN` line that carries a resync body (the capture capability, `R-SPI-*`, `R-CAP-*`).
- The batch's format, its envelope and the encryption of items (the wire format, `R-WIRE-*`, `R-SPI-66`, `R-SPI-67`).
- The proxy's queue, its order of delivery and the apply's fence with `Switchyard-Apply-By` (`R-DLV-*`, `R-DLV-18`); its decision `D-265` is listed below, as it shapes how the apply runs.
- The initial copy of the source's database that starts the target (`A-11`).
- The metrics of the apply, such as `switchyard_apply_skipped_events_total` (the [observability](observability.md) capability, `R-MET-8`).

## Requirements

### The apply endpoint

- **R-APL-1** WHEN the SPI receives `POST /realms/{realm}/switchyard/apply` with a valid secret, THE SPI SHALL apply all items of the batch in order within one transaction, with `MIRROR_INBOUND_APPLY` set on the `KeycloakSession`, and respond `204`.
- **R-APL-2** IF the secret is missing or wrong, or the SPI has no secret configured, THEN THE SPI SHALL respond `401` and change nothing.
- **R-APL-18** WHEN the SPI applies a batch, THE SPI SHALL pass its `sourceVersion` to every conversion between Keycloak versions, and IF the batch has no `sourceVersion`, THEN THE SPI SHALL reject it as malformed and change nothing.
- **R-APL-7** IF an item references a user, realm role, client, client role, group, organization, organization group, client scope, identity provider, user federation provider or realm that does not exist on the target, or a `USER_UPSERT` username or email belongs to a different user ID, THEN THE SPI SHALL roll back the whole batch and respond with a not-applicable rejection that names the item and the missing reference.
  (As restated by 002; the 001 text named only a user, realm role, client or realm, and a username.)
- **R-APL-28** WHEN the SPI rejects a user item because its username or email belongs to another user, THE SPI SHALL name both user IDs in the reason, and not the username or email.
  Why: the reason reaches the proxy's status JSON and logs, which name user IDs for a resync but no personal data (`TM-13`).
- **R-APL-8** WHEN the same batch is applied twice, THE SPI SHALL end in the same state as after one application (`C-6`).
- **R-APL-32** WHEN applying an item throws a `ModelException` other than a `ModelDuplicateException`, THE apply SHALL answer `409` with the reason, instead of `422`, and roll back the batch.
  Why: a model exception may be a race that one more attempt fixes; the proxy already retries every status but `204` and `422`, and the outbox relay retries it until its own limit.
  Rejected: `422` for every model exception, which dead-letters a race; `409` for a duplicate as well, which is permanent.

### Encrypted items

- **R-APL-22** WHEN applying a batch, THE SPI SHALL decrypt each item's body with the configured key and check that the decrypted fields match the item's clear fields, before it applies any item.
- **R-APL-23** IF a batch's `keyId` does not name the configured key, or any item fails decryption or authentication, or its decrypted fields do not match its clear fields, THEN THE SPI SHALL apply none of its items, respond with a not-applicable rejection that names the batch's `keyId` and the item, and log one `WARN` line with the batch ID and the `keyId`.
  Why: the `body` is the JSON of the whole payload, clear fields included, and after decrypting, the SPI derives the clear fields from the payload and rejects the item as failing authentication if they differ from the received ones (`D-107`); one serializer serves the whole payload, no JSON objects are merged, and the comparison catches a mistake in `ClearFields.of` as well as tampering; the repeated fields are a few short strings.
  Rejected: a body without the clear fields, merged back after decrypting, which needs a per-type list of field names that must stay in step with the records.
  Revisit: if the repeated fields grow notably, for example with the client IDs of large sessions.

### Users

- **R-APL-3** WHEN applying a `USER_UPSERT`, THE SPI SHALL create the user with the given ID if absent, otherwise update it, and make each field present in the item equal to the item: the scalar fields, the not-before time and the federation link; the stored attributes and required actions as exact sets; the credentials as an exact set with the given IDs, stored values and order; and the identity provider links, realm role mappings, client role mappings, group memberships, organization memberships with their membership type, organization group memberships and consents as exact sets.
  (As restated by 002; the 001 text covered the scalar fields, the password credential and the direct realm role mappings.)
  Why: the apply writes the user in Keycloak's local storage and evicts it from the user cache before and after, with the old and the new username and email (`D-26`).
  `session.users()` validates an imported user of a user federation against the federation and returns the federation's wrapper (`UserStorageManager.importValidation`), so its setters would write to the federation, for example LDAP, which the source already wrote, or fail on a read-only one; local storage writes only Keycloak's copy, and the item carries the stored state, so it must reach the database rows; a cached adapter would keep the old values, and the old username and email would still resolve.
  Writing through the cache saves nothing: its adapter reads the user from the database on the first setter (`getDelegateForUpdate`) and evicts it at the commit.
  Rejected: writing through `session.users()`, which goes through the cache and the federation providers.
  Revisit: if the user capture moves to a finer grain, per changed field or relation (`D-101`).
  Consents are applied with `addConsent`, `updateConsent` and `revokeConsentForClient`, and the target sets their created and last updated times itself, as the JPA store ignores the model's times, so tests compare consents by client and client scopes only (`D-22`).
  Why: the times are informational and no token check reads them; writing them would need direct JPA access.
  An organization membership is added with `addMember` or `addManagedMember` and removed with `removeMember` only for an unmanaged member; a change of type leaves and rejoins the organization's internal group with `MembershipMetadata` of the new type, which is how both versions store it (`D-24`, `A-18`).
  Why: `removeMember` deletes a managed member, and `updateMembershipType` exists only in 26.8; the source sends a `USER_DELETE` when it deletes a managed member, so the target never needs to remove one.
  Revisit: when the oldest supported version has `updateMembershipType`.
- **R-APL-30** WHEN applying a `USER_UPSERT` or a `FEDERATED_USER_UPSERT`, THE SPI SHALL clear on the target each field of the user that the snapshot carries empty, such as the email, the first and last name and the federation link, so the target's user matches the snapshot (`D-26`).
  The plan lists every nullable field of the snapshot and checks each.
  Why: an empty field in a user snapshot clears the field on the target, for the fields that the reader always fills (`D-266`); the snapshot is the whole state (`D-26`), and both sides run the same release, so an empty field means empty, not unknown.
- **R-APL-11** WHEN applying a `USER_DELETE`, THE SPI SHALL remove the user and with it the user's sessions, for a user without import by removing its data from the target's federated storage without calling the user federation provider, and treat an absent user as success.
  (As restated by 006; the 002 text had no user without import.)
  Why: a `USER_DELETE` for a user ID of a federation first removes the user's identity provider links and consents through `session.users()` (`D-114`), then publishes `UserPreRemovedEvent`, calls `preRemove(realm, detached)` of the unwrapped federated storage, publishes `UserRemovedEvent` with the detached model, so the session providers and the organization cache clean up as for any user, and evicts the user from the cache; it never calls the federation's `removeUser`, which would delete the user in LDAP (`D-115`).
  It is what `UserStorageManager.removeUser` does around the federation's own removal, except that the organization cache's listener finds the user's organizations through the memberships that `preRemove` deletes, so `UserPreRemovedEvent` comes first.
  Rejected: removing only the sessions directly, which misses the other listeners of the removal event; Keycloak's order of the events, which leaves the organization cache's entries of the member until they expire.
  Revisit: if a listener of the removal event reads more of the user than the ID.
- **R-APL-26** WHEN applying a `USER_UPSERT` or a `FEDERATED_USER_UPSERT` that carries verifiable credentials, THE SPI SHALL make the user's verifiable credentials and issued credentials equal to the item as exact sets with the given IDs, except that it SHALL NOT add an issued credential whose expiry has passed; a client scope that does not exist on the target is a missing reference (`R-APL-7`).
  Why: Switchyard replicates the verifiable credentials of the OID4VC feature, for users with and without a stored row, as fields of the user items (`D-103`); the feature is a preview in 26.8.2, and an operator who reads that Switchyard replicates a user's credentials assumes all of them (user decision).
  Rejected: leaving them out as a known limitation.
  Revisit: when the feature changes its storage or becomes supported.
  One class, `VerifiableCredentials`, reaches the 26.8.2 methods and entities by reflection, resolved once at startup (`D-113`); the apply removes through `session.users()`, writes the additions and changes as entities with the given IDs, revisions, dates and attributes through the entity manager, creating the `FederatedUser` row first for a user without import, and then invalidates the cached verifiable credentials with `session.users().removeVerifiableCredential(userId, "switchyard-cache-invalidation")`.
  Why: Keycloak's add methods generate IDs and its update computes a new revision, so the exact sets need the entities, and the SPI compiles against 26.6.4, which has neither the methods nor the entities.
  Rejected: a second module compiled against 26.8.2 for one class; Hibernate's HQL `insert`; the user cache's internal `UserCacheManager`.
  Revisit: with adds that keep a given ID, a cache eviction by user ID (`KF-15`), a 26.7 baseline, or a second Keycloak API that needs a path per version, which moves to modules per Keycloak minor version packaged into one provider JAR that selects its classes at startup; separate JARs per version are rejected, because a wrong JAR on a cluster breaks capture there.
- **R-APL-27** IF an item carries verifiable credentials and the target's Keycloak version does not store them, THEN THE SPI SHALL apply the rest of the item, leave the credentials out, and log one `WARN` line with the user ID and the batch's `sourceVersion`, as for an unknown event type (`R-APL-21`).
  Why: rejecting the item on a target that cannot store them would block a rollback to an earlier version (`D-103`).

### Users without import

- **R-APL-24** WHEN applying a `FEDERATED_USER_UPSERT`, THE SPI SHALL make each field present in the item equal to the item in the target's federated storage, the attributes, required actions, credentials, identity provider links, role mappings, group memberships and consents as exact sets and the credentials in the given order, without calling the user federation provider and without creating a user in `USER_ENTITY`, and evict the user from the user cache before and after (`D-26`).
  Why: `FederatedUserWriter` applies through the unwrapped federated storage with a `DetachedFederatedUser`, a dynamic proxy of `UserModel` that answers its ID and its federation link and throws for every write (`D-114`); credentials are created with their IDs and put in order with `moveCredentialTo`, the user is evicted with `evict(realm, detached)` before and after, and `session.users().getUserById` would call the federation, for example LDAP, which the apply must not.
  The identity provider links and consents go through `session.users()`, which routes a user ID of a federation to federated storage without calling the federation and invalidates the user cache's entries for them; a change of the organization memberships invalidates the organization cache's entries of the member with the key formats of `InfinispanOrganizationProvider`, as its invalidation method is package-private and `OrganizationProvider.addMember` calls the federation.
  Rejected: the federation's own `UserModel` through `session.users()`, which calls the federation; writing the `FED_USER_*` entities, which duplicates federated storage; evicting the whole realm's caches, which costs every other user.
  Revisit: with `KF-15`, or if a supported version changes the organization cache's key formats.
- **R-APL-25** IF a `FEDERATED_USER_UPSERT` names a user federation provider that does not exist on the target, THEN THE SPI SHALL handle it as a missing reference (`R-APL-7`).

### Sessions

- **R-APL-4** WHEN applying a `SESSION_SYNC` for a session ID that does not exist on the target, THE SPI SHALL create a persistent user session with that ID, and client sessions for the listed clients, preserving the start times, last refresh time and notes of the item (`C-6`).
  Why: the apply writes the user session through `UserSessionPersisterProvider.createUserSession(model, false)` with a detached `UserSessionModel` that reports the item's ID, start time, last refresh time and notes, and then loads it (`D-7`, verified by `SessionStartSpikeIT` on 26.6.4 and 26.8.2 in both directions); the JPA persister stores the model's start time.
  Times have second precision, so a session replicated within milliseconds could start one second later on the peer, and its tokens would then fail `isIssuedBeforeSessionStart` at random; keeping the origin's start time also compares the token's `iat` with a time from the same clock, so clock skew between the clusters does not matter.
  Rejected: the deprecated `importUserSessions`, as the SPI uses no deprecated Keycloak API except the one of `DV-1`.
- **R-APL-5** WHEN applying a `SESSION_SYNC` for an existing session, THE SPI SHALL advance the last refresh time if the item's is later, create missing client sessions, update existing client sessions' timestamp and notes, and leave the user session's start time unchanged.
- **R-APL-31** WHEN applying a `SESSION_SYNC` for an existing session, THE SPI SHALL remove the notes of the user session and of its client sessions that the item does not carry, and clear a client session's action and redirect URI that the item carries empty, so the session's notes equal the snapshot's.
  Why: the apply replaces a session's notes with the snapshot's (`D-268`), as the source's notes are the whole state, as `R-SML-3` sends them, and Keycloak sets no note on the target alone.
  Rejected: keeping a note `mirrored_from_peer` as the target's own mark, as no code sets it; the apply marks itself through the session's attribute `MIRROR_INBOUND_APPLY` instead.
- **R-APL-6** WHEN applying a `SESSION_LOGOUT`, THE SPI SHALL remove the user session with that ID if it exists, and treat an absent session as success.
- **R-APL-12** WHEN applying a `USER_LOGOUT`, THE SPI SHALL remove all online user sessions of that user and leave offline sessions unchanged, as Keycloak does on the source.
  Why: the target never sends back-channel logout requests while applying (`D-23`), as the source cluster already notified the clients, and the clients' back-channel URLs are the same for both clusters.
- **R-APL-13** WHEN applying a `SESSION_SYNC` or `SESSION_LOGOUT` with the offline flag, THE SPI SHALL apply `R-APL-4` … `R-APL-6` to the offline session with that ID and leave the online session with the same ID unchanged, and vice versa.
- **R-APL-14** WHEN applying a `GRANT_REVOKE`, THE SPI SHALL remove the client's offline client sessions of that user, and remove the user's offline user sessions that have no client session left, as Keycloak does on the source.
  With the `online` flag, it also removes the client's client sessions from the user's online sessions.
- **R-APL-15** WHEN applying a `USER_SESSIONS`, THE SPI SHALL remove the user's online sessions and offline sessions whose IDs the item does not list in the same form (`D-28`).
  Why: a resync is authoritative for sessions: a user's resync lists all the user's sessions, and the target removes the ones not listed; a session's resync removes the client sessions the source no longer has (`D-28`, user decision).
  A lost administrator sign-out or consent revocation names only the user, so an additive resync could not heal it; `R-RSY-3` accepts a resync only from the active cluster in a steady mode, so the target is the inactive cluster and has no sessions of its own that the source does not know.
  Rejected: an additive resync, with the operator removing the sessions on the other cluster by hand.
- **R-APL-16** WHEN applying a `SESSION_SYNC`, THE SPI SHALL also remove the session's client sessions whose clients the item does not list, for captured batches as for resync batches (`L-9`, `L-10`, `L-11`).
  (As restated by 003; the 002 text removed them only for a batch with the `resync` flag, `D-28`.)

### Single-use records and revoked tokens

- **R-APL-17** WHEN applying a `SINGLE_USE_PUT` with an expiry time, THE SPI SHALL store the record with the item's key and notes and the lifespan left until the item's expiry time, and skip it if the expiry time has passed; WHEN applying one without an expiry time, THE SPI SHALL replace the notes of the existing record, keeping its lifespan, and skip it if the record is absent (`D-42`); WHEN applying a `SINGLE_USE_REMOVE`, THE SPI SHALL remove the record and treat an absent record as success; WHEN applying a `TOKEN_REVOKE`, THE SPI SHALL add the entry to `RevokedTokenProvider`, or where the target has no such provider the single-use record `<id>.revoked`, with the lifespan left until its expiry time, skip it if the expiry time has passed, and treat an existing entry as success; a single-use key `par:<key>` is stored as the target's Keycloak names a pushed authorization request (`D-51`).
  Why the `replace`: a `SINGLE_USE_PUT` from `replace` carries no expiry time and is applied with `replace`, keeping the target record's lifespan (`D-42`), as Keycloak does not expose the lifespan, and the only caller, the device flow, replaces a record that an earlier `put` created.
  All these writes go through `session.getProvider(…)`, so they reach Switchyard's wrappers, which record nothing under `MIRROR_INBOUND_APPLY`; the fallback to the single-use record where the target lacks `RevokedTokenProvider` follows `D-40`.
  Why `par:<key>`: the wire names a pushed authorization request by the key of 26.6.4, and the apply adds the realm segment with the batch realm's ID where the target's `ParEndpoint` has `buildCacheKey(String, String)` (`D-51`); the record must be found on either version, and detecting the method rather than comparing versions also covers a backport.
  Rejected: documenting a pushed authorization request across versions as a limitation, as a login during the switch would fail.
- **R-APL-29** WHEN a cluster applies the single-use record of a used client assertion or JWT authorization grant from a Keycloak version with the other key format (`L-29`), THE extension SHALL store it under the keys its own version looks up: a bare token ID from 26.6 under each validator's prefix on 26.7 and later, and a prefixed one without its prefix on 26.6.

### Stored events

- **R-APL-19** WHEN applying a `STORED_EVENT` or a `STORED_ADMIN_EVENT`, THE SPI SHALL write the event to the target's event store with the item's ID, time and fields, whatever the target realm's event settings, because the source stored it.
- **R-APL-20** WHEN applying a stored event whose ID the target's event store already holds, THE SPI SHALL skip it, so a batch delivered again, or a batch for an event that a database clone already holds, stores each event once.
  Why: the apply writes a stored event directly to the target's event store with `session.getProvider(EventStoreProvider.class)`, not through an `EventBuilder`, so no settings filter it and no listener runs; it first queries the realm's events with the event's time as both bounds and skips an existing ID, and skips an unknown type or operation type (`D-93`).
  The event's primary key would make a second insert fail the whole batch's transaction, and the time index makes the query cheap.
  Rejected: catching the constraint violation, which marks the transaction for rollback.
- **R-APL-21** IF the target does not know a stored event's type or an admin event's operation type, THEN THE SPI SHALL skip that item, log one `WARN` line with the event's ID, its type and the batch's `sourceVersion`, count it, and apply the batch's other items.
  Why: the count is the Micrometer counter `switchyard.apply.skipped.events` with the tag `kind` (`user`, `admin`), and the apply span gets the attribute `switchyard.skipped_events` (`D-94`), so an operator sees it on Keycloak's metrics endpoint as Keycloak's own meters, without reading logs; since 011 the counter lives in the extension's meter holder (`R-MET-19`) instead of `Metrics.globalRegistry`.
  Rejected: the span attribute alone, which is not countable over time; a counter in the proxy, which does not know which items the target skipped.

### No loops

- **R-APL-9** WHILE applying a batch, THE SPI SHALL emit no batch of its own (`C-7`).
- **R-APL-10** WHILE applying a batch, THE SPI SHALL write to the target's event store only the stored events that the batch carries (`R-APL-19`), and call no event listeners.
  (As restated by 005; the 001 text wrote no entries to the target's event store, specific to Milestone 1.)
- **R-SPI-4** WHILE the `KeycloakSession` carries the attribute `MIRROR_INBOUND_APPLY`, THE SPI SHALL capture nothing (`C-7`).
- **R-SPI-5** WHEN a user session that an inbound apply created produces an event covered by `R-SPI-1` … `R-SPI-3` outside an inbound apply, THE SPI SHALL capture it like any other event (`C-7`).
- **R-SPI-59** WHILE applying a batch (`C-7`), THE SPI SHALL capture nothing through the wrapped user provider, the user model proxies or the wrapped federated storage.
- **R-SPI-16**, which also makes the extension reject every apply request while it lacks its shared secret, cluster name or proxy URL, lives in the [capture capability](capture.md#configuration).

### The administrator's resync

- **R-RSY-1** WHEN an administrator with the `manage-users` role of a realm sends `POST /admin/realms/{realm}/switchyard/resync` with a list of user IDs and a list of session IDs with their user IDs, THE SPI SHALL build one batch with the `resync` flag from the current state:
  - for each user with a row in `USER_ENTITY`, a `USER_UPSERT`; for each user without import, a `FEDERATED_USER_UPSERT`, with empty sets if the user has no federated user row; each followed by a `SESSION_SYNC` for each of the user's online and offline sessions and a `USER_SESSIONS` (`D-28`); for any other user, a `USER_DELETE`;
  - for each session, in both its online and offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, preceded by its user's item as above.

  (As restated by 006; the 002 text had a `USER_UPSERT` for each existing user and no user without import.)
- **R-RSY-2** WHEN the SPI builds a resync batch, THE SPI SHALL read and send it under the guard of `R-SPI-28` … `R-SPI-30`, and respond to the administrator with the proxy's outcome; IF it cannot take the lock before the dispatch timeout or the dispatch fails, THEN THE SPI SHALL fail the administrator's request, unlike for a captured batch.
  (As restated by 003; the 002 text sent it under the user locks of the withdrawn `R-SPI-13`.)
- **R-RSY-10** WHEN a resync sends its batch to the proxy, THE SPI SHALL not hold the guard's row locks for longer than a live dispatch does (`R-SPI-28`), so live writes of the same users wait no longer during a resync than they do otherwise.
  Why: a resync sends with the dispatch timeout (`D-269`), so its locks last no longer than those of a live write; an operator repeats a resync that timed out, while a user's write cannot wait 10 seconds.
- **R-RSY-3** WHEN the proxy receives a batch with the `resync` flag, THE PROXY SHALL accept it under `R-ING-1` only while the mode is steady and names the batch's source cluster, or while it resyncs the parked keys of that cluster (`R-RSY-7`), and otherwise respond `409` with the reason and store nothing (`D-13`).
  (As restated by 018; the 002 text had no resync of parked keys.)
  Why: a batch that Keycloak could not send to the proxy is healed with a manual resync per user or session, triggered by an administrator from the extension's error log on the cluster that logged it (`D-13`, user decision); dispatch fails open, so this loss is expected; items are snapshots, so sending the current state is idempotent and replays nothing stale; healing only works in the original direction, because after a switch the other cluster may have newer writes.
  Other losses are covered elsewhere: delivery from the proxy to a cluster is retried from the proxy's queue, and a proxy restart loses the queue (`L-4`), whose batches the proxy logs with their resync (`R-DLV-9`).
  Rejected: a full reset by cloning the standby again, which is expensive and impossible towards `BLUE` after `GREEN` has migrated the schema; replaying the original batch from a transactional outbox in Keycloak's database, which adds a write per login and whose late replay can overwrite newer state; automatic reconciliation by comparing the clusters, which is expensive while the schemas differ across versions.
  Revisit: if losses become frequent enough that scraping logs is impractical, or if the resync needs to run in a draining mode.
- **R-RSY-4** IF a resync request is not authorized, names no users, sessions, revoked tokens or stored events, or names more entries than the configured maximum, THEN THE SPI SHALL reject it without building a batch.
  (As restated by 005; the 002 text named only users and sessions, and 003 added revoked tokens.)
- **R-RSY-5** WHEN a resync request (`R-RSY-1`) also lists revoked token IDs with their expiry times, THE SPI SHALL add to the resync batch a `TOKEN_REVOKE` for each ID that `RevokedTokenProvider` on the source cluster contains and whose expiry time has not passed, and skip the other IDs; the IDs count towards the maximum of `R-RSY-4` (`D-36`).
  Why: a resync covers revoked tokens that still exist on the source, but not single-use records (`D-36`); a revoked token ID is a `jti`, or for a used action token the user ID, expiry, nonce and action, which grant nothing on their own and which Keycloak's events already log, and a resync of one only adds a denial that the target lacks, whatever expiry time the administrator sends; a single-use key can be a bearer secret, for example `dc.<deviceCode>`, so the logs carry only its hash, and `SingleUseObjectProvider` can neither list records nor find one by its hash.
  Rejected: logging single-use keys in clear, which lets anyone who reads the logs redeem a device code; a lookup table from hash to key on each node, which is lost on restart and keeps the secrets in memory longer; reading the expiry time from the source, which neither provider offers.
  Revisit: if Keycloak's store can return a record's lifespan and find records by hash.
  Single-use records stay out of the resync also with the item encryption (`D-127`, `L-17`): the extension does not log their keys encrypted with the item key so that a resync request could carry them back.
  Why: the records live for seconds to minutes, such as about 60 seconds for a pushed authorization request and 10 minutes for a device code, so they have usually expired on both clusters before an operator reads the `WARN` line and runs a resync; the gain is a code accepted once more, or a pending device or pushed authorization request missing, on the other cluster for those minutes; the cost is a new encrypted clear field that the proxy can log, a decryption in the resync endpoint, an expiry that the store still cannot return, and logs that keep secrets readable by anyone who later holds both the logs and the item key.
  Rejected: the key encrypted with the item key in the `WARN` line and the resync request; the sealed item itself in the log, which also carries the notes.
  Revisit: with single-use records of longer lifespans, a faster or automatic resync that runs within their lifespan, a Keycloak store that returns a record's lifespan, or an item key that rotates often enough that old logs no longer matter.
- **R-RSY-6** WHEN a resync request (`R-RSY-1`) also lists stored user events and admin events, each with its ID and time, THE SPI SHALL add to the resync batch a `STORED_EVENT` or a `STORED_ADMIN_EVENT` for each one that the source's event store holds for the request's realm with that ID at that time, as stored, and skip the others; the events count towards the maximum of `R-RSY-4`.

### The resync of parked keys

- **R-RSY-7** WHEN a cluster is no longer behind its spill and parked keys exist for it, THE proxy SHALL ask that cluster's extension to resync the parked keys, per realm and in requests of at most the extension's resync maximum, and remove the keys of each request the extension answers with the proxy's acceptance; the extension SHALL build each resync batch from the current state, under the race guard, as for an administrator's resync (`R-RSY-1`, `R-RSY-2`), and send it to the proxy, which SHALL queue it for the other cluster as any batch, under the same ordering keys and holds.
  Why: once every spilled batch is applied, that cluster's state holds both clusters' changes, so what it reads again is current; a session or user that a terminal item ended in the meantime is resent as a `SESSION_LOGOUT` or `USER_DELETE`, so a parked key never brings an object back (`R-RSY-1`); where the spill carried a later change of the same object from the other cluster, the cluster's own change is overwritten there and the resync sends the other cluster's state back, so both converge as the last write wins (user input).
  The proxy sends one request at a time per cluster, of at most 100 keys, and adapts to a lower maximum from the extension's answer (`D-227`), as one request at a time keeps the order of the keys and the load on the cluster low, and the proxy does not need to know the extension's option in advance.
  Rejected: reporting the maximum in the extension's capture report, which adds a field to the wire for one value.
- **R-RSY-8** THE extension SHALL take the proxy's resync requests with the body and the handling of the administrator's resync (`R-RSY-1`), on its realm resource next to the apply endpoint, authenticated with the shared secret as that one is.
  Why: the administrator's endpoint lives under Keycloak's admin API, which admits only a user's token with `manage-users`, and the proxy holds no such user.
  An extension asked for more entries than its maximum answers `400` with the code `too_many` and its maximum, on the proxy's endpoint only, and the administrator's endpoint keeps its answer (`D-228`), so the proxy adapts its request size without knowing the extension's option, and administrators' scripts see no change.
  Rejected: the same answer on both endpoints, which changes the administrator's.
- **R-RSY-9** IF a resync that the proxy asks for fails, for example because the cluster is not ready, THEN THE proxy SHALL retry it as a delivery, counting the time only while the cluster is ready (`R-DLV-5`), and once the maximum retry time has passed, log the request's resync body (`R-SPI-31`) and remove its keys.
- **R-RSY-11** WHEN the proxy asks the extension to resync keys with the flag `outbox`, THE extension SHALL write outbox entries for them instead of sending their state, on Keycloak 26.7 and later, and SHALL answer as for today's resync on 26.6.

### The administrator's calls on the outbox

- **R-APL-33** THE extension SHALL offer an administrator, with the token and the role of the resync endpoint, three calls under `/admin/realms/<realm>/switchyard/outbox` on the cluster's own entries, which any node answers: `GET` lists the entries by status, pending or dead letter, with the entity, the reason, the attempts and the age, never the payload; `POST requeue` with entry IDs, or `all` for the dead letters, makes them pending again with the time restarted; `DELETE` with entry IDs, or `all` for the dead letters, removes them; THE extension SHALL offer no call that creates an entry.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-101` The diff-based apply leaves the roadmap: the apply keeps writing the whole snapshot (`D-26`).
  Once the proxies of `D-98` and `D-100` prove reliable, a later milestone may capture user changes at a finer grain, per changed field or relation, and send less data.
  Why: user decision; with user snapshots only for actual changes (`D-100`), few upserts arrive without a change, and the diff would skip few writes; a diff against local storage saves no reads, and one against the cached user still reads consents and organizations (`D-26`).
  Rejected: the diff-based apply in 2f, which costs a comparison per field for little gain.
  Revisit: if traces show the apply's writes as a notable part of the added latency, or when finer-grained capture is planned.
- `D-265` The apply locks its users' and sessions' rows first, in a transaction of its own per attempt with the race guard's lock that does not wait and its backoff, and refuses a batch past the time that the proxy sets in `Switchyard-Apply-By` (`R-DLV-18`).
  Why: the lock makes a later batch of the same user wait for the earlier apply, and the time refuses an apply that starts after the proxy gave up on it; together they keep the order of `R-DLV-2` without storage on the target.
  The time is absolute, so the clocks must agree within the margin of five seconds, as tokens issued on one cluster and checked on the other already need.
  Rejected: a fence table of the last `seqId` applied per key, which needs a table of Switchyard's own in Keycloak's database and a stream identity that survives a restart of the proxy; a time relative to the receipt, which misses the time the request waits in Keycloak before it runs; a limitation only, as the overwrite is silent; a lock timeout of the time left in the request's transaction, as `D-38` found lock timeouts above zero not portable, and a failed lock without one leaves a PostgreSQL transaction unusable (found in T-257); a field in the body, as the time belongs to each attempt and not to the batch, and the body is a bare list of items that would need an envelope.
  Revisit: if the clocks cannot be kept in sync, or if a target applies batches of users without a row, such as users without import, out of order in practice.

## Assumptions

- **A-11** Any consistent copy of the `BLUE` database can be the starting point of `GREEN`: `pg_dump` and `pg_restore` as in the tests, a storage or cloud snapshot, or a promoted streaming replica.
  The copy is taken after every `BLUE` node records, and the operations guide names a promoted read replica as the usual production clone, with `BLUE`'s JGroups discovery rows and certificate removed before `GREEN` starts.
- **A-15** The clone keeps component IDs, so a federation link names the same user federation provider on both clusters.
- **A-17** An administrator reaches the resync endpoint through the proxy, which routes it to the active cluster; that is the cluster that logged the failed dispatch, as long as no switch happened since (`R-RSY-3`).
- **A-18** Keycloak stores an organization membership as a membership of the organization's internal group, with the membership type as metadata, and organization groups are groups of the organization type (`JpaOrganizationProvider` in 26.8.2).
- **A-19** The configuration of organizations does not change during a migration window (`C-14`, `CA-3`): the organizations themselves, their settings, domains, identity provider links and groups.
  It still holds, and the proxy now enforces it: its write freeze refuses these admin writes while Switchyard records, and passes memberships, which are user data ([Write freeze](write-freeze.md#classifying-writes)).
- **A-43** `Event`, `AdminEvent`, `EventType` and `OperationType` are the same in 26.6.4 and 26.8.2, and in 26.7.5 of the supported range; a later version may add event types, which `R-APL-21` covers.
- **A-45** Keycloak's event store can find a stored event by its realm and time but not by its ID (`EventQuery`, `AdminEventQuery`, verified in 26.6.4 and 26.8.2), so a resync names each event with its time, and the SPI filters the events of that realm and time by ID.
- **A-48** The ID of a user without import names the same user on both clusters: it has the form `f:<component ID>:<external ID>`, the clone keeps component IDs (`A-15`), and both clusters reach the same user federation backend, for example the same LDAP directory, which the operator keeps so for the migration window.

## Verification

| Requirements | Verified by |
|---|---|
| `R-APL-1`, `R-APL-2`, `R-APL-4` … `R-APL-9` | `ApplyIT`; for `R-APL-4` it moves the target's clock forward (`D-11`), so the session started several seconds earlier, and checks that its start times and a refresh with its token survive; `CaptureIT` checks that a password hashed on `BLUE` logs the user in on `GREEN` |
| `R-APL-3`, `R-APL-7`, `R-APL-11` … `R-APL-14` | `ApplyIT` (one batch per item type and per not-applicable reference), `FullFidelityIT` |
| `R-APL-15`, `R-APL-16` | `ResyncIT`; `R-APL-16` for captured batches also `FlowsIT` step 1 and `ApplyIT` |
| `R-APL-17` | `FlowsIT` steps 2 and 3, `StatelessIT` (the fallback of `D-40`), `ApplyIT` |
| `R-APL-18` | `ApplyIT` (a batch without `sourceVersion` is rejected and changes nothing) |
| `R-APL-10`, `R-APL-19` … `R-APL-21` | `ApplyIT` (an unknown type skipped with the counter, the others applied), `CompletenessIT` step 5 |
| `R-APL-22`, `R-APL-23` | `ItemCipherTest` (round trip, tampered body, nonce, clear field or authenticated data, another key), `FederatedUsersIT` steps 10 and 11 |
| `R-APL-24`, `R-APL-25`, `R-APL-11` for users without import | `FederatedUsersIT` steps 1 to 4 and 8, `LdapIT` (apply and removal without calling LDAP), `ApplyIT` (a missing component) |
| `R-APL-26`, `R-APL-27` | `VerifiableCredentialsIT` (extended: apply both ways, an expired issued credential not added, a missing client scope), `FederatedUsersIT` step 7 (the `WARN` on 26.6.4) |
| `R-APL-28` | Review; the reason text is not asserted by a test |
| `R-APL-29` | `ApplyIT` step 9 |
| `R-APL-30`, `R-APL-31` | `ApplyIT` (cleared email, names and federation link; removed notes and a cleared action) |
| `R-SPI-4`, `R-SPI-59` | `ApplyIT` (an applied session and an apply of each user item capture nothing), `OperatingIT` step 5 |
| `R-RSY-1` … `R-RSY-4` | `ResyncIT`; `IngestionTest` for `R-RSY-3`; `ResyncTest` and `FederatedUsersIT` step 9 for `R-RSY-1` |
| `R-RSY-4` … `R-RSY-6` | `ResyncIT`, `ResyncTest`, `CompletenessIT` step 6 |
| `R-RSY-7` … `R-RSY-9`, `R-RSY-3` for parked keys | `ParkedKeyResyncTest` (grouping, order, `too_many`, retry, give-up, pause on a new spill), `ResyncIT` (the extension's endpoint and its secret) |
| `R-RSY-10` | `ResyncIT` (a resync against a proxy that does not answer returns within the dispatch timeout, and a live write of the same user then succeeds) |
| `R-APL-32` | `ApplyResourceTest` |
| `R-APL-33` | `OutboxResourceTest`, `OutboxIT` step 3 |
| `R-RSY-11` | `ResyncResourceTest`, `DelivererTest` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the apply endpoint and the apply of users and sessions (`R-APL-1` to `R-APL-10`) and the guard against loops (`R-SPI-4`), with `D-7`.
- [002](../specs/002-single-upgrade/spec.md) restated `R-APL-3` and `R-APL-7` for every field of a user, added deletes, logouts, revoked grants and offline sessions (`R-APL-11` to `R-APL-16`) and the resync (`R-RSY-1` to `R-RSY-4`), with `D-13`, `D-22`, `D-23`, `D-24`, `D-26` and `D-28`.
- [003](../specs/003-multi-node/spec.md) restated `R-APL-16` for captured batches, `R-RSY-2` for the race guard and `R-RSY-4`, and added single-use records and revoked tokens (`R-APL-17`, `R-RSY-5`), with `D-36`, `D-42` and `D-51`.
- [004](../specs/004-operating/spec.md) added the source version (`R-APL-18`).
- [005](../specs/005-completeness/spec.md) restated `R-APL-10` and `R-RSY-4` and added stored events (`R-APL-19` to `R-APL-21`, `R-RSY-6`), with `D-93` and `D-94`.
- [006](../specs/006-federated-users/spec.md) restated `R-APL-11` and `R-RSY-1` for users without import and added encrypted items, users without import and verifiable credentials (`R-APL-22` to `R-APL-27`, `R-SPI-59`), with `D-101`, `D-103`, `D-107`, `D-113`, `D-114`, `D-115` and `D-127`.
- [008](../specs/008-adoption/spec.md) added the reason without personal data (`R-APL-28`).
- [009](../specs/009-hardening/spec.md) added the single-use keys of the other format (`R-APL-29`).
- [018](../specs/018-queue-spill/spec.md) added the resync of parked keys (`R-RSY-7` to `R-RSY-9`) and restated `R-RSY-3`, with `D-227` and `D-228`.
- [023](../specs/023-review-findings/spec.md) added the cleared user fields, the replaced session notes and the resync's lock time (`R-APL-30`, `R-APL-31`, `R-RSY-10`), with `D-265`, `D-266`, `D-268` and `D-269`.
- [026](../specs/026-durable-replication/spec.md) answered a model exception with `409` and added the administrator's calls on the outbox and the resync into it (`R-APL-32`, `R-APL-33`, `R-RSY-11`).
