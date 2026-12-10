# Keycloak follow-ups

Improvements to Keycloak that would let the SPI capture changes without reading state that Keycloak is about to remove, relying on a later snapshot, or wrapping Keycloak's classes.
Some entries describe behaviour that looks accidental rather than designed; a later Keycloak version may change it, so the SPI and the operations guide name them explicitly.
This is the current list across all milestones; entries keep their IDs, and an entry that Switchyard no longer needs moves to its own section with one line; the git history keeps its details.
`KF-1` … `KF-12` were found while verifying the [002 spec](specs/002-single-upgrade/spec.md) against Keycloak 26.6.4 and 26.8.2, `KF-13` while reviewing the [003 spec](specs/003-multi-node/spec.md), `KF-14` while implementing the [005 spec](specs/005-completeness/spec.md), `KF-15` and `KF-16` while implementing the [006 spec](specs/006-federated-users/spec.md), `KF-17` while implementing the [009 spec](specs/009-hardening/spec.md), and `KF-18` while planning the [026 spec](specs/026-durable-replication/spec.md).
Each entry names the current behaviour, the workaround in Switchyard, the proposed improvement, and its status: open, filed upstream with the issue link, or resolved with the Keycloak version.
None of them blocks a milestone; they are candidates for upstream issues.
The limitations they would remove are in the [known limitations](known-limitations.md).

## Admin events

- **KF-1** Removing a single user session (`RealmAdminResource.deleteSession`) emits a `USER_SESSION` `DELETE` admin event whose path and representation name only the session ID and the offline flag.
  - Workaround: read the user ID from the session's stored row before the commit (`R-SPI-21`, `A-20`); with online sessions kept only in memory, the removal names no user and is ordered by the session ID alone (`CA-4`).
  - Proposal: add the user ID to the event, for example as a detail or in the representation.
  - Status: open, not filed upstream.
- **KF-5** Signing a user out (`UserResource.logout`) removes the online sessions with `backchannelLogout` and emits one `ACTION` admin event, with no event per removed session.
  - Workaround: one `USER_LOGOUT` item for the user (`R-SPI-20`, `A-13`); a session started at the same moment is signed out as well, which nobody can tell from a sign-out a moment later (`D-56`).
  - Proposal: name the removed session IDs in the event, so the target can remove exactly those.
  - Status: open, not filed upstream.

## User events

- **KF-6** `REVOKE_GRANT` is emitted both for revoking a consent (account console, `UserConsentManager`) and for revoking a token (`TokenRevocationEndpoint`), with different effects.
  - Workaround: tell them apart by the refresh token ID detail (`R-SPI-26`).
  - Proposal: a separate event type for token revocation, or a detail that names the kind.
  - Status: open, not filed upstream.
- **KF-7** Revoking a consent also removes the client's client sessions from the user's online sessions (`backchannelLogoutUserFromClient`), but only when a consent existed, and the event does not say whether it did.
  - Workaround: check at the end of the transaction whether an online client session of that client is left, and send the `online` flag (`R-SPI-22`, `R-APL-14`).
  - Proposal: a detail on the event that online client sessions were removed.
  - Status: open, not filed upstream.
- **KF-10** A login made only to get an offline token loses its online session in the code exchange (`FIRST_OFFLINE_ACCESS` in `OAuth2GrantTypeBase`), and the `CODE_TO_TOKEN` event does not say so.
  - Workaround: send the online session of an offline token event as a `SESSION_LOGOUT` when it no longer exists (`R-SPI-23`, `A-23`).
  - Proposal: a detail on the event that the online session was removed, or the session-removed model event of `KF-9`.
  - Status: open, not filed upstream.
- **KF-11** Ending a user's sessions of one application in the account console (`AccountRestService.revokeApplicationSessions`, new in 26.8.2) emits a `LOGOUT` event per affected session, online or offline, although it detaches only that client and removes a session only when no client is left; the event names the session ID, which both forms share, and not the form.
  - Workaround: the SPI sends both forms of the session in their current state (`R-SPI-27`), and the target removes the detached client sessions (`R-APL-16`).
  - Proposal: two details on each of these events, so a listener can tell what changed without reading the session store:
    - the form of the session, with the existing detail `refresh_token_type` set to `Offline` for an offline session, as the token endpoint already does;
    - whether Keycloak removed the user session or only detached the client, for example a new detail `user_session_removed` with `true` or `false`.
  - With both, the SPI would send a `SESSION_LOGOUT` of the right form for a removed session, and a targeted client removal instead of a whole-session `SESSION_SYNC` for a detached client.
  - Status: open, not filed upstream.
- **KF-12** Refresh token reuse detection detaches the client session but reports it only with a `REFRESH_TOKEN` error event (`TokenManager.validateTokenReuseForRefresh`).
  - Workaround: the SPI captures the error event's session and sends its current state, and the target removes the detached client session (`R-SPI-33`, `R-APL-16`).
  - Proposal: a success event or a model event for the detached client session, so a listener can tell a state change from a rejected request.
  - Status: open, not filed upstream.

## Model events

- **KF-8** Keycloak publishes model events for group, role, identity provider link and organization membership changes and for user removal, but none for user creation, profile and attribute changes, required actions, credentials and consents.
  - Workaround: the wrapped user provider, its user models and the wrapped federated storage capture every write through them (`D-98`, `D-100`); a precondition rules out writes that bypass them (`D-214`), and a user changed another way is resynced (`R-RSY-1`).
  - Proposal: model events for these changes, so a listener sees every change to a user regardless of the path that made it.
  - Status: open, not filed upstream.
- **KF-9** No model event is published when a user session is removed.
  - Workaround: admin events and the logout user event, plus `KF-1`.
  - Proposal: a session-removed model event with the session ID, the user ID and the offline flag.
  - Status: open, not filed upstream.
- **KF-17** No event is emitted when a user session's state changes, for example to `LOGGING_OUT` when a front-channel or brokered logout starts (`AuthenticationManager.browserLogout`, `backchannelLogout`) or to `LOGGED_OUT_UNCONFIRMED` at the end of a logout with the artifact binding (26.6.4 and 26.8.2); `SamlService` stores the notes that answer the application that started a logout in the same request, also without an event.
  - Workaround: while draining, the proxy pins the logout to the cluster that started it (`D-182`); a Hibernate listener on the session rows sends the changed session (`R-SML-3`, `D-184`), which needs the sessions in the database; with sessions only in memory, a logout still open after draining fails on the other cluster (`L-34`).
  - Proposal: a user event or a model event when a user session's state changes, with the session ID, the user ID, and the old and new state, so a listener can send the session with its notes.
  - Status: open, not filed upstream.

## Providers

- **KF-14** `JpaEventStoreProviderFactory.invalidate` casts `session.getProvider(EventStoreProvider.class)` to `JpaEventStoreProvider` to clear expired admin events (`ClearExpiredAdminEvents`, in 26.6.4 and 26.8.2), so a store that wraps the JPA store makes that scheduled task fail with a `ClassCastException`.
  - Workaround: the wrapped event store is a subclass of `JpaEventStoreProvider` when the delegate is the JPA store (`D-92`).
  - Proposal: let the factory clear expired admin events through its own provider, for example `session.getProvider(EventStoreProvider.class, "jpa")`, or through a method of `EventStoreProvider`.
  - Status: open, not filed upstream.

- **KF-15** `UserCache.evict(realm, user)` clears the user's entry by ID, username and email, but not the separate cache entries of the user's consents and verifiable credentials (`<userId>.verifiableCredentials`), and there is no eviction by user ID alone (26.8.2).
  - Workaround: the apply evicts with a detached user model (`D-114`) and invalidates the verifiable credentials with a removal that finds nothing (`D-113`); it writes consents and identity provider links through `session.users()`, whose cache layer invalidates their entries.
  - Proposal: an eviction by realm and user ID in `UserCache` that also clears the user's consents and verifiable credentials.
  - Status: open, not filed upstream.

- **KF-16** Keycloak code reaches the implementation behind a provider, a factory or a model by casting it to a class or an interface, for example `JpaEventStoreProviderFactory.invalidate` to `JpaEventStoreProvider` (`KF-14`), `UserCredentialManager.getStoreForUser` to `UserCredentialStore`, and `UserSessionPersistentChangelogBasedTransaction` the default `UserSessionProvider` to `PersistentUserSessionProvider` when it imports a session (26.6.4 and 26.8.2), so every wrapper must subclass the class or implement every interface of the delegate.
  - Workaround: the wrapped event store subclasses `JpaEventStoreProvider` (`D-92`), the wrapped federated storage is a dynamic proxy over all the delegate's interfaces (`D-111`), and the user model proxies rely on no code casting a user model to a class (`A-46`).
  - Proposal: an `unwrap(Class<T>)` method, as in JPA's `EntityManager.unwrap`, on providers, factories and models, with a default that returns the object itself when it is an instance of the type; a wrapper overrides it to ask its delegate, and Keycloak calls it instead of casting.
    It also lets wrappers stack, so several extensions can wrap the same provider, and lets an extension reach a delegate's own methods, such as the JPA entity behind a model, without knowing how many wrappers sit in between.
    Providers and factories can come first and models later: a wrapped `UserSessionProvider` that returns Keycloak's own models, notes the state and notes of each session it hands out and compares them after the commit, would capture a session's state changes for every session store (`D-184`); it needs no `unwrap`, only keycloak/keycloak#55515, since in 26.6.4 and 26.8.2 loading a session that is not in the cache fails with a `ClassCastException` and logout-all and realm removal leave each node's cached sessions in place.
    Models follow for wrappers of the models themselves, such as the user session casts to `UserSessionAdapter` in `ClientSessionPersistentChangelogBasedTransaction` and `InfinispanUserSessionProvider` (26.8.2).
    Where Keycloak casts its own provider, a lookup by the factory's ID avoids the cast without `unwrap`.
  - Backports: Switchyard may require a minimum patch release (`D-208`), so a backport of these changes to the patch releases of the supported minors lets Switchyard use them without waiting for a new minor.
  - Related: `AbstractUserSessionClusterListener` checks the default `UserSessionProvider` and `UserLoginFailureProvider` with `instanceof`, so with a wrapper as the default it silently ignores realm logout-all, realm removal and the login failure cluster events (26.6.4 and 26.8.2); it should fetch the provider by the factory's ID.
  - Status: the places where Keycloak reaches its own implementation (the cluster listener, the changelog transaction by a direct reference, and the event store, the realm provider and the session expiration by ID) are filed as keycloak/keycloak#55515, with the draft pull request keycloak/keycloak#55516 for Keycloak 27.0 and no backport; the `unwrap` proposal for the remaining casts of providers and factories is filed as keycloak/keycloak#55519, with the draft pull request keycloak/keycloak#55520, and models are not filed yet.

- **KF-18** Keycloak 26.7 and later keep an outbox in the table `OUTBOX_ENTRY` for their shared signals, but offer it to extensions only through internal classes of the JPA model, `OutboxEntryEntity` and `OutboxStore`, whose drain claims rows without an owner lock and whose insert skips a row that exists for the same owner and correlation (26.8.2).
  - Workaround: the extension writes its own JPQL on `OutboxEntryEntity`, compiled against a stub, with an entry kind of its own that Keycloak's drainer and purges leave alone (`D-301`, `A-86`); without the class, as on 26.6, it only logs a failed send.
  - Proposal: an outbox SPI for extensions: insert, claim with a lock that skips rows other nodes hold, count by status and owner, and mark dead letters, for an entry kind that the extension owns, with the table's schema kept stable across minors.
  - Status: open, not filed upstream.

## No longer needed

Since Milestone 2e, the wrapped user provider, its user models and the wrapped federated storage capture these changes (`D-100`).

- **KF-2** Adding an organization member emits an admin event without the user ID.
- **KF-3** Removing a managed member from its organization deletes the user without a user `DELETE` admin event.
- **KF-4** Changing a credential's label or position, and disabling a credential type, emit no admin event.
- **KF-13** Validating a HOTP code, a recovery code or a WebAuthn assertion updates the credential without an event.
