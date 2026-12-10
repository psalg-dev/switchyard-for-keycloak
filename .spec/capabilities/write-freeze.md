# Write freeze

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of how the proxy enforces the freeze on the edits that Switchyard does not replicate (`C-14`): it classifies each public write as open, frozen or unknown, and refuses the frozen and unknown ones while Switchyard records, with a body that tells the caller only that the change is blocked for now.
It collects the requirements `R-PRX-53` to `R-PRX-60` of [015](../specs/015-security-gaps/spec.md) and `R-PRX-67112` of [67026](../specs/67026-context-path/spec.md), as they hold now; no later spec restated them, and 67026 withdrew `A-68`.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-proxy`, in the package `org.keycloak.switchyard.proxy.freeze`: `WriteGate` classifies and refuses in the interceptor of the public listener, `WriteRules` parses and matches the rules, `ScimMembersPatch` decides the SCIM exception, `KeycloakPath` in `….proxy.common` yields the forms of a path, shared with the block of the extension's paths, and `KeycloakRoot` beside it removes Keycloak's relative path from them, `WriteStats` counts, and `FreezeReadiness`, named "write freeze decided", is ready once the capture state is known, from the state file or from the first round of capture reports, which `WriteGate` reads from the state store in one snapshot; the built-in rules are the resource `builtin-rules.yaml`, and `OperatorRules` holds the operator's rules, shared with the configuration ([code map](../../docs/development/code-map.md)).

## Goal

While Switchyard records, an edit that it does not replicate cannot reach one cluster only through the proxy, so after a switch a disabled client, a rotated secret, a removed role or a revoked UMA share does not work again (`D-126`, `D-185`).
An endpoint that the proxy does not know fails closed while Switchyard records, and while it sleeps the proxy tells the operator about it, so the operator adds a rule before the window.
A caller of a refused write learns only that the change is paused, while the administrator finds the rule that refused it.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who sees a refused edit in the admin console; the [on-call SRE](../personas.md#on-call-sre), who reads the refusals, adds rules and makes an urgent edit; the [security reviewer](../personas.md#security-reviewer), who checks what the proxy refuses and what a refusal tells; the [application owner](../personas.md#application-owner), whose resource server gets refusals for UMA writes; and the [team with custom extensions](../personas.md#team-with-custom-extensions), whose endpoints the proxy does not know.

## Scope

In scope: which public requests the proxy classifies, the built-in rules and the order in which they and the operator's rules apply, the forms of a path it classifies, the refusal of frozen and unknown writes while Switchyard records and their forwarding while it sleeps, and the refusal's status, headers and body.

Out of scope:

- The rules file's format, its validation, its reload and the option of the refusal's message ([Configuration](configuration.md), `R-CFG-12` … `R-CFG-14`).
- The log lines of refused and unknown writes, the reference and the caller's claims ([Preflight and hardening](preflight-and-hardening.md), `R-LOG-4` … `R-LOG-8`), and the preflight warnings about unknown writes and custom endpoints (`R-PRE-12`, `R-PRE-13`).
- The counts of refused and unknown writes in the status JSON and on the status page (`R-STA-18`, `R-STA-19`), the timeline's entries for the rules file (`R-STA-21`), and the freeze while the proxy starts without a state file (`R-PRX-100`, from [023](../specs/023-review-findings/spec.md), which the proxy's state and status hold).
- The metrics of the freeze ([Observability](observability.md), `R-MET-15`, `R-MET-16`).
- The tests that classify each version's write endpoints and the end-to-end test of the freeze ([Sandbox and tests](sandbox-and-tests.md), `R-TST-2`, `R-TST-3`).
- The block of the extension's paths on the public listener (`R-PRX-39`, `R-PRX-40`), whose forms of a path the freeze reuses, and the path below Keycloak's relative path, which the freeze classifies as the block does (`R-PRX-67109`, `R-PRX-67110`, in [Routing and cutover](routing-and-cutover.md)).
- Traffic that bypasses the proxy, which the preconditions forbid (`D-213`, the removed `L-27`), realm imports at startup, and endpoints that change data on a `GET`.
- Replicating structural edits (`D-105`), UMA (`D-124`) or organization invitations, which the roadmap keeps as ideas.

## Terms

- **Write**: a request with the method `POST`, `PUT`, `PATCH` or `DELETE`.
- **Open write**: a write the proxy always forwards, such as a change to user data, which Switchyard replicates, or a `POST` that changes nothing, such as a partial export.
- **Frozen write**: a write the proxy refuses while Switchyard records, because it changes data that Switchyard does not replicate.
- **Unknown write**: a write to an endpoint that neither the built-in rules nor the operator's rules classify, such as a custom extension's endpoint, or one that a Keycloak version adds or that the built-in rules miss.
- **Provider segment**: the path segment after the realm under which Keycloak mounts an endpoint, built-in or from a custom provider, as `users` in `/admin/realms/{realm}/users/…` or `my-extension` in `/realms/{realm}/my-extension/…`.
- **Recording**: the proxy's desired capture state is `RECORDING` (`R-PRX-28`, `R-CAP-7`); **sleeping** is any other.

## Requirements

### Classifying writes

- **R-PRX-53** THE proxy SHALL classify each write on its public listener whose path is under `/admin/` or under `/realms/{realm}/` as open, frozen or unknown, from the operator's rules (`R-CFG-12`) first and the built-in rules second, the first matching rule deciding; THE proxy SHALL forward every request that is not a write, also to an unknown endpoint, without a warning, as HTTP defines `GET`, `HEAD` and `OPTIONS` as safe.
  A rule matches the segments of the path without its query one by one: `{name}` matches any one segment, a trailing `**` matches any rest, also none, and every other segment matches itself, case-sensitive.
  (The 015 spec defined a write as any method other than `GET`, `HEAD` and `OPTIONS`; the proxy, the rules file and the user docs classify the four methods above, and forward any other method unclassified.)
  Why in the interceptor (`D-193`): the proxy classifies in the interceptor of its public listener, before the cutover's admission and the hold, so a refused write never counts as a request in flight and never waits for a batch; it reads the capture state once per request, so a write admitted just before Switchyard wakes is forwarded, as a change made a moment before the capture change.
  Why the built-in rules are a YAML resource in the format of the operator's file (`D-193`): one format serves the validation, the tests and the operator, who reads the built-in rules in the file `builtin-rules.yaml` that the release ZIP ships, as the reference and as an example.
  Rejected: rules in Java code, since the operator would need a second rendering of them; a listing in the reference page, rejected by the user, because repeating the rules in Markdown bloats the page, lacks the clarity of the YAML and can drift from the rules; a Vert.x Web handler before the proxy, which would duplicate the interceptor's state.
  Revisit: when Quarkus moves to vertx-http-proxy 5, whose interceptor API changes.
  Why segments in order and no regular expressions (`D-195`): an operator's pattern matches only what it looks like, and in bounded time.
  Rejected: a regular expression per rule, since a pattern could match more than it looks like, or take long to match.
  Revisit: if the rules grow past a few hundred and the linear scan shows in the proxy's latency.
- **R-PRX-54** THE built-in rules SHALL make these writes open, under `/admin/realms/{realm}/`:
  - user data, which Switchyard replicates: `users` to create a user, and every write under `users/{user}`, except `users/profile`, which is the realm's user profile configuration; `organizations/{org}/members` and every write under it, except `invite-user` and `invite-existing-user`; `organizations/{org}/groups/{group}/members/{user}`; `sessions/{session}`; and `ui-ext/role-mapping-delete/users/{user}`;
  - state that each cluster keeps for itself: `attack-detection/brute-force/users` and every write under it, the cache clears `clear-realm-cache`, `clear-user-cache`, `clear-keys-cache` and `clear-crl-cache`, and in SSF's outbox `ssf/events` and `ssf/clients/{client}/events` with every write under them, which delete events, such as `…/queued`, and take the events that a trusted emitter sends, `ssf/clients/{client}/events/emit`;
  - the user sync of a user federation, `user-storage/{id}/sync`, which `C-14` allows on the cluster that serves; the sync of a mapper, which can import groups, stays frozen;
  - writes that change nothing: `partial-export`, `client-description-converter`, `testSMTPConnection`, `testLDAPConnection`, `ldap-server-capabilities`, `identity-provider/import-config`, the evaluation of authorization policies and permissions, `clients/{client}/authz/resource-server/policy/evaluate`, `…/policy/{type}/evaluate`, `…/permission/evaluate` and `…/permission/{type}/evaluate`, and SSF's `ssf/clients/{client}/subjects/check` and `ssf/clients/{client}/stream/verify`, which sends a verification SET as the receiver's `verify` does;

  and under `/realms/{realm}/` every write under Keycloak's own endpoints `account`, `authz`, `authzen`, `broker`, `clients-managements`, `device`, `login-actions`, `protocol`, `scim` and `ssf`, except those that `R-PRX-55` freezes.
  Among them are `clients-managements/register-node` and `unregister-node`, with which adapters register their nodes for the push of revocations; under `ssf/transmitter/` the poll of a stream, `receivers/{client}/streams/{stream}/poll`, which acknowledges the security event tokens (SETs) it delivered, `subjects/add` and `subjects/remove`, which store the subject on the user, and `verify`; the protection API's `POST authz/protection/permission`, which issues a permission ticket without storing it; AuthZen's evaluations and the device endpoint, which change nothing structural; and SCIM's users and searches.
  The admin API of SSF's subjects, `subjects/add`, `subjects/remove` and `subjects/ignore` under `/admin/realms/{realm}/ssf/`, stays frozen, since it also marks organizations.
  `builtin-rules.yaml` holds the exact list, one set for every supported Keycloak minor release (`D-197`), checked against the write endpoints of each (`R-TST-3`).
- **R-PRX-55** THE built-in rules SHALL make these writes frozen:
  - every other write under `/admin/` to an endpoint that Keycloak itself provides, as `builtin-rules.yaml` lists them by provider segment, including admin API v2 under `/admin/api/`, realm creation and deletion, the realm-wide sign-out of all sessions, `logout-all`, which changes the realm's not-before time (`C-14`), the realm's user profile configuration, and the organization invitations, which Switchyard does not replicate (the removed `L-35`);
  - dynamic client registration, every write under `/realms/{realm}/clients-registrations/`, while reads stay open, since a read only signs the registration access token again;
  - the UMA writes of `D-185`: under `/realms/{realm}/authz/protection/` the paths `resource_set`, `permission/ticket` and `uma-policy` with every path under them, and every write under `/realms/{realm}/account/resources/` and `/realms/{realm}/account/{version}/resources/`; `POST /realms/{realm}/authz/protection/permission` stays open, because it stores nothing;
  - the stream management of the Shared Signals Framework (SSF), every write under `/realms/{realm}/ssf/transmitter/streams`, including its status, because Keycloak keeps a stream in the receiver's client attributes;
  - the SCIM API's groups, every write under `/realms/{realm}/scim/v2/Groups` except `POST …/Groups/.search`, because a group is structural, except a `PATCH` of `Groups/{id}` whose operations all change only the group's members, which Switchyard replicates with the users.

  The SCIM exception applies only to a `PATCH` that the built-in rule freezes, not to one that an operator's rule freezes, and only while Switchyard records, as a sleeping proxy forwards the write unread.
  THE proxy SHALL read the body of such a `PATCH` up to 1 MiB, set it back so Keycloak receives it whole, and forward the write when the body is a JSON object whose `Operations` is a non-empty list of operations that each either have a `path` that names `members`, in any case, optionally after the group schema's URN `urn:ietf:params:scim:schemas:core:2.0:Group:` and followed by nothing, a filter (`[`) or a sub-attribute (`.`), or have no `path` and a `value` object whose only key is `members`, in any case; it SHALL freeze it otherwise, also when the body is larger, has a `Content-Encoding` other than `identity`, is not JSON or repeats a key.
  A refusal carries the code `UMA_FREEZE` for the writes of `D-185` and `STRUCTURAL_FREEZE` for every other built-in rule and for every frozen rule of the operator (`R-PRX-56`).
  Why SCIM's groups are frozen and its membership is open (user decision): the SCIM API, enabled by default in Keycloak 26.8, writes groups as well as users; Keycloak changes membership on the user, which Switchyard replicates, and identity providers that provision through SCIM, such as Microsoft Entra ID and Okta, change membership with such a `PATCH`, so the proxy reads that body to tell it from a rename, while a `PUT` replaces the whole group and stays frozen.
  Why 1 MiB, a fixed limit with no option (`D-198`, as `D-79` keeps options few): the membership patches of identity providers stay far below it, and freezing a body it cannot read fails safe.
  Rejected: an option for the limit; streaming the body to Keycloak unread, which cannot tell a membership change from a rename.
  Revisit: if an identity provider sends larger membership patches.
  Why a UMA grant at the token endpoint with `submit_request` stays open (user decision): a permission request missing on the other cluster grants no access, it only drops the request until the requesting party asks again, and refusing it would mean reading each token request's body; this settles what `D-185` left open and narrows `L-26` to it.
  Why the organization invitations are frozen (user decision): Keycloak stores them in a table of its own since 26.5, which Switchyard does not replicate; an invitation sent before the window and accepted during it stays pending on the other cluster, which is harmless, since the membership and the token's single-use record are replicated (the removed `L-35`).

### Refusing writes

- **R-PRX-56** WHILE Switchyard is recording, WHEN a write is frozen, THE proxy SHALL refuse it without contacting any upstream, with `409`, `403` for SSF's stream management, or the status that a matching operator's rule sets, and the code `STRUCTURAL_FREEZE`, or `UMA_FREEZE` for the writes of `D-185`; WHILE Switchyard sleeps, THE proxy SHALL forward frozen writes.
  The code is not in the refusal's body (`R-PRX-59`); the log line (`R-LOG-5`) and the status JSON's counts (`R-STA-18`) name it.
  Why `409` (user decision): the freeze is the current state, and the same request succeeds once Switchyard sleeps, which is what `409 Conflict` means, and the proxy's other refusals that depend on state answer it too (`R-STA-14`); a rule can set another status.
  Rejected: `423 Locked`, which is WebDAV's; `503`, which invites clients and load balancers to retry and monitoring to page; `403`, which points administrators to their roles; `405`, which says the method never works there.
  Why `403` for SSF's stream management (user decision): SSF 1.0 defines `409` on creating a stream as "the receiver's stream exists", after which a receiver updates that stream and fails again, and its other tables list only `400`, `401`, `403` and `404`, besides `202`, which would claim the request was accepted.
  Why the refusal answers from the interceptor (`D-204`): `WriteGate` returns the request's response with the refusal set, without sending the request upstream and without `Connection: close`, so Vert.x discards the rest of the body and the connection stays open on HTTP/1.1 and HTTP/2; a body that a rule reads (`R-PRX-55`) is read up to its limit and set back for Keycloak; so the refusal stays where the classification is (`D-193`), and a client such as the admin console keeps its connection.
  Rejected: a Vert.x Web handler before the proxy, which would need its own body handling; closing the connection after a refusal, which costs the client a new connection and TLS handshake; a reset of the HTTP/2 stream, which a client reports as a network error.
  Revisit: when Quarkus moves to Vert.x 5 and vertx-http-proxy 5, whose interceptor API changes.
- **R-PRX-57** WHILE Switchyard is recording, WHEN a write is unknown, THE proxy SHALL refuse it as `R-PRX-56` does, with `409` and the code `UNKNOWN_WRITE`; WHILE Switchyard sleeps, THE proxy SHALL forward it, count it and warn about it (`R-LOG-4`), so the operator can add a rule before waking Switchyard.
  The key under which the proxy counts an unknown write is its method and its path up to and including the provider segment, with `{realm}` for the realm and `/…` for any rest, such as `POST /admin/realms/{realm}/my-extension/…`, or up to the first segment after `/admin/` outside a realm, cut to 200 characters; a forwarded write counts and warns only when the cluster did not answer `404` or `405` (`R-LOG-4`).
  Why fail closed while recording and warn while asleep (user decision): failing closed keeps an endpoint that the built-in rules miss from changing one cluster only, and the warnings while asleep let the operator find custom endpoints and add rules before waking; this keeps `D-126`'s failing closed and adds the warning.
- **R-PRX-58** THE proxy SHALL classify the path in every form that Keycloak resolves, as `R-PRX-40` does for the extension's paths, and SHALL treat a write as frozen when any of its forms is frozen, and as unknown when any is unknown and none is frozen, so an encoding cannot turn a write into an open one.
  The forms are the path split into segments and then percent-decoded, and the path decoded and then split, so an encoded slash splits a segment only in the second, each without matrix parameters, empty and `.` segments, with `..` resolved and the case kept (`A-70`); a path that does not decode is answered `400` before any classification (`R-PRX-40`).
- **R-PRX-67112** THE paths that the proxy prints, such as the unknown writes on the status page and in its log, the custom endpoints of the preflight check and the `next` texts of refusals, SHALL be relative to Keycloak's relative path, as the operator writes them in the rules file; the `DEBUG` line of each refusal (`R-LOG-8`) is exempt and prints the request's path as it came, so that it matches the user's report.
  The unknown writes' keys come from the forms below the relative path (`R-PRX-67109`), and the preflight builds its custom endpoints from resource IDs as `/realms/{realm}/…`, so neither needs more than the classification below the relative path.
- **R-PRX-59** THE body of a refusal, unless a rule sets its own body (`R-CFG-12`), SHALL say only that the change is blocked for now: `{"errorMessage":"…"}`, as Keycloak's admin API answers an error, and `{"error":"temporarily_unavailable","error_description":"…"}` for the OAuth-style endpoints, dynamic client registration, the protection API and SSF's stream management, which the built-in rules mark with `errorStyle: oauth`; an unknown write gets the first.
  The message SHALL be the rule's message or else the configured one (`R-CFG-14`), followed by the reference of the rule or the unknown key in parentheses, such as `(reference 3f9a2c1d)` (`R-LOG-8`); the body SHALL not name Switchyard, the capture state, the code, the rule, the method or the path, which an operator finds in the log through the reference (`R-LOG-8`); every refusal, also one with a rule's own body, SHALL carry `Cache-Control: no-store`, so no cache along the way keeps a refusal or its reference.
  Why (user decision, `D-205`): the caller may hold no more than a token, sometimes none, and naming Switchyard, its state, the rule or the path would show an attacker the infrastructure, its upgrade schedule and the custom endpoints, and the advice to edit both clusters directly would point at a way around the freeze; the administrator finds the rule through the reference in the log.
  The admin and account APIs get Keycloak's `errorMessage`, and the OAuth-style endpoints OAuth 2.0's `temporarily_unavailable`, the code its endpoints use for a request that may succeed later, because a client knows these better than fields of Switchyard's own, and the consoles show them (`A-69`).
  Anyone, even without a valid token, still learns that changes are paused, since the proxy refuses before Keycloak authenticates the request; the threat model records it.
  Rejected: the code, the rule and the next step in the body, which showed the infrastructure and a way around the freeze (`D-205`).
- **R-PRX-60** WHEN a refused request carries an `Origin` header, THE proxy SHALL answer with `Access-Control-Allow-Origin` set to that origin and `Vary: Origin`, and no credentials header, so a browser client on another origin can read the refusal instead of seeing a network error; the refusal holds nothing secret, and preflight requests reach Keycloak, since `OPTIONS` is not a write.
  An `Origin` that is not a valid header value is not echoed.
  Why (user decision): a browser client on another origin, such as a custom admin UI or an application using the account API, shows the reason instead of a network error.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-126` The proxy enforces the freeze on structural edits (`C-14`): while Switchyard records, it refuses the writes that Switchyard does not replicate, before they reach Keycloak, and a write it does not know fails closed, so an endpoint that a later Keycloak version adds is refused until a rule classifies it (`R-PRX-53` … `R-PRX-57`).
  Admin traffic that bypasses the proxy, against `C-14`, and realm imports at startup, which a blue-green switch does not run, stay outside it.
  As first decided for Milestone 2f, it refused `POST`, `PUT` and `DELETE` to the admin REST API with `409` and a message that named the freeze, except on an allowlist of user data, and dynamic client registration; the 015 spec implemented it with built-in rules and an operator's rules file, refuses `PATCH` too and unknown writes while recording, and answers a neutral message (`D-193`, `D-205`).
  Why: user decision; a structural edit on one cluster, such as a disabled client, a rotated client secret or a removed role, does not reach the other, so a documented freeze alone lets a revocation hold on one cluster only; the proxy sees every admin request at one place, independent of Keycloak's internals, which change between versions.
  Rejected: wrapping the client, realm, role and group providers to reject writes, which catches every path, but Keycloak writes structural data itself at runtime, such as registered nodes, `notBefore`, client secret rotation and default roles, so rejecting writes inside its transactions would break logins and token requests; the documented freeze only.
  Revisit: when the capture of structural edits (`D-105`) shortens the freeze.

## Assumptions

- **A-68** (withdrawn) Keycloak runs without a relative path, as the proxy already assumes for the extension's paths (`R-PRX-39`).
  Withdrawn in 67026: Keycloak may run on a relative path, and `R-PRX-67109` and `R-PRX-67110` replace it.
- **A-69** The admin and account consoles show the `error` or else the `errorMessage` of a response they cannot complete, and its `error_description` below it, as Keycloak's shared UI code does in 26.6 to 26.8.
- **A-70** Keycloak's paths are case-sensitive and it ignores headers that override the method, so the method and the normalized path decide which endpoint answers; the 015 plan confirmed it on each supported version.

## Verification

| Requirements | Verified by |
|---|---|
| `R-PRX-53`, `R-PRX-58`, `A-70` | `KeycloakPathTest` (forms), `WriteGateTest` (classification order, any form frozen, reads never classified, absolute-form target), `PublicBlockIT` |
| `A-68` (withdrawn) | as `R-PRX-67109` and `R-PRX-67110`, in [Routing and cutover](routing-and-cutover.md#verification) |
| `R-PRX-67112` | `ContextPathTest` (an unknown write below the relative path is counted under a key without it, the key that the status page and the log print); the preflight's custom endpoints and the `next` texts have no test of their own below a relative path |
| `R-PRX-54`, `R-PRX-55` | `BuiltInRulesTest` (each write endpoint of each supported version classified as expected, none unknown), `ScimMembersPatchTest` |
| `R-PRX-56`, `R-PRX-57`, `R-PRX-59`, `R-PRX-60`, `A-69` | `WriteGateTest` (status, codes, both body styles with the configured or the rule's message and the reference, nothing else in the body, `Cache-Control: no-store`, CORS, no upstream contacted, the connection reused after a refused body on HTTP/1.1 and HTTP/2, forwarded while asleep) |
| `R-PRX-53` … `R-PRX-59` end to end | `FreezeIT` (refused writes reach neither cluster, the body holds the message and the reference, open writes and the SCIM members `PATCH` pass and replicate, an operator's rule, all forwarded while asleep) |

## History

- [015](../specs/015-security-gaps/spec.md), [plan](../specs/015-security-gaps/plan.md) and [tasks](../specs/015-security-gaps/tasks.md) added the classification and the refusal of writes (`R-PRX-53` to `R-PRX-60`), implementing `D-126` and `D-185` of Milestone 2f, with `D-193`, `D-195`, `D-197`, `D-198`, `D-204` and `D-205`; it removed `L-35` and narrowed `L-26` to permission requests at the token endpoint and `L-27` to traffic that bypasses the proxy.
- [023](../specs/023-review-findings/spec.md) added the freeze while the proxy starts without a state file (`R-PRX-100`, `D-270`), which the proxy's state and status hold.
- [67026](../specs/67026-context-path/spec.md) classified writes below Keycloak's relative path (`R-PRX-67109`, `R-PRX-67110`, which [Routing and cutover](routing-and-cutover.md) holds), printed their paths without it (`R-PRX-67112`) and withdrew `A-68`.
