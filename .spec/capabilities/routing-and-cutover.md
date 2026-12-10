# Routing and cutover

Status: living; moved from the specs 001 to 004, 009, 013, 022, 023 and 67026 (`D-278`).

This is the current contract of how the Switchyard proxy routes public traffic and switches it between `BLUE` and `GREEN`: the routing by mode, the login markers, the forwarded headers, the block of the extension's paths, the path below Keycloak's relative path, the hold of a request while draining, and the cutover with its endpoint, its transitions, the entry step, the drain, the closing step and `force`.
Its code home is the module `switchyard-proxy`, package `org.keycloak.switchyard.proxy.routing`: `PublicRoutes`, `Routing`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `CutoverCheck`, `CutoverRun`, `Cutover`, `ForcedCutover` and `RoutingReadiness`; `Mode`, `HttpClients`, `KeycloakPath`, `KeycloakRoot` and `RequestTarget`, shared with the freeze, sit in `….proxy.common`, and the cutover endpoint in `ManagementRoutes` in the root package ([code map](../../docs/development/code-map.md)).
It collects the routing and cutover requirements (`R-PRX-*`, and `R-DLV-12`, `R-DLV-13` and `R-DLV-19` of the entry step) of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [009](../specs/009-hardening/spec.md), [013](../specs/013-completeness/spec.md), [018](../specs/018-queue-spill/spec.md), [022](../specs/022-cutover-body/spec.md), [023](../specs/023-review-findings/spec.md), [026](../specs/026-durable-replication/spec.md) and [67026](../specs/67026-context-path/spec.md), as they hold now, with the latest restatement of each.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Users keep their sessions, tokens and logins in progress while an operator switches the traffic from one cluster to the other and back, with one request per switch (`C-10`).
Before the target gets regular traffic, it holds every change that the other cluster made, and a login that started on the cluster being left finishes there while the switch drains.
While Switchyard sleeps, the proxy leaves no trace in cookies and codes, so an operator can take it out of the traffic path.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who switches and rolls back, the [on-call SRE](../personas.md#on-call-sre), who watches a switch and forces one in an emergency, and the [security reviewer](../personas.md#security-reviewer), who checks that the public listener exposes none of Switchyard's endpoints and that a marker routes only what it must.

## Scope

In scope: the public listener, the routing by mode and while draining, the markers on the `AUTH_SESSION_ID` cookie and the authorization code, the forwarded headers it reads from a trusted proxy and sends to the clusters, the block of the extension's paths, the path below Keycloak's relative path, the lifetime of pooled connections, the hold of a request while draining, the cutover endpoint and its body, the transitions, the entry step, the drain, the closing step and the forced cutover; the route of replication, its choice, its switch and its handover to the proxy in a drain.

Out of scope:

- The classification of public writes and their refusal while Switchyard records (`R-PRX-53` … `R-PRX-60`), which [Write freeze](write-freeze.md) holds; that check runs before the routing.
- The queue, the delivery, its order and retries, the hold's waiter inside the queue and the futures it waits on (`R-DLV-*`, `R-PRX-91` … `R-PRX-99`), which [Queue and delivery](queue-and-delivery.md) holds.
- The state file, the status JSON and page, the advice, the codes and the timeline (`R-PRX-28` … `R-PRX-35`, `R-STA-*`), which [State and status](state-and-status.md) holds; this file names where a cutover writes to them.
- The ingestion of batches, the readiness of a cluster and the logout rules at ingestion (`R-ING-*`, `R-DLV-11`, `R-PRX-24` … `R-PRX-27`), which [Ingestion and nodes](ingestion-and-nodes.md) holds.
- The capture state and the refusal of a cutover while a node does not record (`R-CAP-11`), which [Capture](capture.md) holds, and the preflight check's blocks (`R-PRE-2`, `R-PRE-17`), which [Preflight and hardening](preflight-and-hardening.md) holds, as it holds the SAML logout across a switch (`R-SML-2`).
- The options of the proxy (`R-CFG-*`), which [Configuration](configuration.md) holds.
- A canary that routes chosen traffic to the other cluster (`D-129`), and signed markers (`D-132`), both ideas without a milestone.

## Requirements

### Public routing and the forwarded headers

- **R-PRX-1** (restated, 002) THE proxy SHALL reverse-proxy every public request to exactly one cluster chosen by the current mode, preserve the request's method, path, query, body, `Host` header and cookies, and send the client's address, protocol and host in the forwarded headers of `R-PRX-61`.
  It replaces any `Forwarded` and `X-Forwarded-*` headers it receives, and takes the client from them only for a trusted proxy (`R-PRX-17`), because it is the trust boundary in front of Keycloak (`C-11`).
- **R-PRX-2** WHILE the mode is `BLUE`, THE proxy SHALL route all public requests to `BLUE`; WHILE the mode is `GREEN`, to `GREEN`.
- **R-PRX-14** WHEN the mode changes, THE proxy SHALL let requests already in progress finish on their original upstream (`C-10`).
  The proxy reads the mode once per request, when it routes the request and counts it as in flight to the chosen cluster in one step (`R-PRX-44`).
- **R-PRX-16** THE proxy SHALL, on a best-effort basis, handle requests without blocking the Vert.x event loop or holding a worker thread while it waits for an upstream, a delivery before the answer (`R-DLV-8`) or a retry backoff, and SHALL stream public request and response bodies without buffering them.
  The exceptions are form bodies up to `switchyard.token-body-limit`, 64 KiB by default: those of token requests, to read and remove the code marker (`R-PRX-6`) and for the hold, and while draining those of revocation, introspection and logout requests, for the hold (`R-PRX-20`), and those of requests to a realm's SAML endpoint, to route a `LogoutResponse` (`R-PRX-23`).
  A larger body is streamed unchanged, routed by the mode and not held; a form without `Content-Length` is read as `R-PRX-103` states.
  Rewriting `AUTH_SESSION_ID` cookies and `Location` headers (`R-PRX-3` … `R-PRX-5`) touches headers only.
- **R-PRX-103** WHEN a token request, or while draining a revocation, introspection, logout or SAML request, has a form body without `Content-Length`, THE proxy SHALL read the form up to the size limit of the token body, as it does for a form with a length, and stream the body untouched only once the limit is passed.
  Such a form comes over HTTP/2 or as chunked HTTP/1.1; the proxy reads what arrives up to `switchyard.token-body-limit`, and past it forwards what it read followed by the rest of the stream, and skips the marker and the hold as for a larger form with a length (`R-PRX-16`).
  Why (`D-274`): HTTP/2 and chunked requests need no length, so refusing them would break clients, and streaming them skipped the hold and left the code marker on the code of a token request; browsers send a length (`A-80`), so a form without one mostly comes from a scripted client.
  Rejected: refusing a form without a length; streaming it unread.
- **R-PRX-9** THE proxy SHALL expose no Switchyard endpoint on the public listener; its endpoints are on the management interface (`C-11`).
- **R-PRX-17** WHEN the peer of a public connection is a trusted proxy, THE proxy SHALL take the client from the received headers of the type that `switchyard.proxy-headers` sets (`R-CFG-15`), `forwarded` or `xforwarded`:
  - the address is the first `for` or `X-Forwarded-For` value, walking from right to left, that is not a trusted proxy, or the leftmost one if all are;
  - `proto` and `host` come from the same `Forwarded` element, or from the last `X-Forwarded-Proto` and `X-Forwarded-Host` values, with `R-PRX-63`.

  Trusted proxies are IP literals or CIDR ranges in `switchyard.trusted-proxies`; the proxy never resolves names.
- **R-PRX-18** IF the peer is a trusted proxy and the received headers are missing or malformed, such as a `for` that is not an IP literal, THEN THE proxy SHALL use the peer as the client, as for an untrusted peer.
- **R-PRX-61** THE proxy SHALL send the client's address, protocol and host to the clusters in the headers of the type that `switchyard.proxy-headers` sets (`R-CFG-15`), in the form that Keycloak's Quarkus reads:
  - for `forwarded`, one RFC 7239 `Forwarded` element with `for`, `proto` and `host`, with the port within `host`;
  - for `xforwarded`, one value each of `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, with the port within `X-Forwarded-Host`, and no `X-Forwarded-Port`.

  It SHALL keep removing every `Forwarded` and `X-Forwarded-*` header it receives, whatever the type, and send the client alone, not the chain of proxies, because Keycloak takes these values only from a peer it trusts (`A-4`, `A-71`).
- **R-PRX-62** WHERE the type is `xforwarded`, WHEN the peer is a trusted proxy that sent `X-Forwarded-Prefix`, THE proxy SHALL send its last value on, so a load balancer that strips a path prefix keeps working through the proxy.
  Why the last value, as of `-Proto`, `-Host`, `-Port` and `-Ssl` too, where Quarkus takes the first (`A-71`): a trusted proxy that appends to the headers puts its own value last, and a first value it did not overwrite came from the client; a trusted proxy that overwrites sends one value, where both agree (maintainer's decision in 67026).
  Rejected: the first value, as Quarkus, which would pass on a value the client chose.
- **R-PRX-63** WHEN the proxy takes the client from the `X-Forwarded-*` headers of a trusted proxy (`R-PRX-17`), it SHALL also read `X-Forwarded-Port`, which replaces the port within the host, and `X-Forwarded-Ssl: on`, which sets the protocol to `https` even over `X-Forwarded-Proto`, as Quarkus does, so Keycloak sees the same client through the proxy as without it (`A-71`).
- **R-PRX-48** THE proxy SHALL close each pooled connection to a cluster, for public traffic and for deliveries, once it has been open for a maximum lifetime, `switchyard.connection.max-lifetime`, 2 minutes by default, after the requests on it have finished.
  Why: a Kubernetes Service, like any TCP load balancer, picks a node per connection, so without a lifetime a node that restarts or joins gets no requests while the proxy keeps its connections; with up to 256 connections per cluster, 2 minutes means about two new connections per second at most.

### Login markers

- **R-PRX-3** WHEN an upstream response sets the `AUTH_SESSION_ID` cookie, THE proxy SHALL append a marker that names that upstream to the cookie value and leave all cookie attributes unchanged, so the marker shares the cookie's lifecycle (`D-9`, `A-6`).
  The marker follows a separator that is neither part of the base64url alphabet nor `.`, which Keycloak uses for its own route suffix.
  Browser authentication flow steps always run in the browser, so this works for every client type.
- **R-PRX-4** WHEN a public request carries an `AUTH_SESSION_ID` cookie with a known marker, THE proxy SHALL remove the marker before forwarding, in every mode.
- **R-PRX-5** WHEN an upstream redirect response carries an authorization `code` in the `Location` query or fragment, and carries neither an `id_token` nor a `response` (JARM) parameter, THE proxy SHALL append a marker that names the upstream to the code.
  Hybrid flows bind the original code through `c_hash`, and JARM responses are signed, so these and `form_post` responses stay unchanged and fall back to the mode's default routing.
  Why a suffix like the cookie's (`code~sy-blue`, not `sy-blue~code`): one format is easier to recognize in logs and to explain, and nothing depended on the code marker being a prefix (`D-17`).
  Rejected: keeping the prefix, which made no functional difference.
- **R-PRX-6** WHEN a token request with `grant_type=authorization_code` carries a code with a known marker, THE proxy SHALL remove the marker before forwarding, in every mode.
- **R-PRX-7** WHILE the mode is draining, THE proxy SHALL route a request to the drained-from cluster when it is a flow continuation request whose `AUTH_SESSION_ID` cookie marker names that cluster, or when it is a token request whose code marker names that cluster, and route every other request to the drained-to cluster, except as `R-PRX-23` and `R-PRX-44` state.
  A flow continuation request is a request whose path starts with `/realms/{realm}/login-actions/` or `/realms/{realm}/broker/`; `R-PRX-23` adds the confirmation of a logout and a SAML `LogoutResponse`.
  Why only flow continuations: Keycloak keeps the cookie for the whole browser session, so pinning every request with it kept new logins, for example after a page refresh, on the drained-from cluster, and the drain never finished for that browser (`D-16`).
  The trade-off: a second tab whose flow started on the drained-from cluster may see "page expired" when a new flow in another tab replaces the cookie; Keycloak's check of logins in other tabs restarts it through `login-actions/restart`, a continuation that follows the current cookie.
  No test covers two tabs, as it needs a real browser with JavaScript, and the case is rare and has no security impact.
  Rejected: pinning by cookie on every path, the original rule, which drains too slowly; tracking flows by `tab_id` in the proxy, which keeps state in the proxy.
  Revisit: if users report expired login pages during draining.
  A client can put the drained-from cluster's marker on a request on purpose; the threat model accepts this for the drain time (`TM-5`), and signed markers would narrow it (`D-132`).
- **R-PRX-47** WHILE Switchyard sleeps, by the desired capture state that the proxy keeps (`R-CAP-7`), THE proxy SHALL add no markers to the `AUTH_SESSION_ID` cookie or to authorization codes, and keep stripping the markers of requests, so that once the logins started while it recorded have ended, the operator can remove the proxy from the traffic path without breaking a login.

### The extension's paths

- **R-PRX-8** WHEN a public request targets a path under `/realms/{realm}/switchyard/`, THE proxy SHALL respond `404` without contacting any upstream (`C-11`).
- **R-PRX-39** WHEN a public request targets a path under `/admin/realms/{realm}/switchyard/`, THE proxy SHALL respond `404` without contacting any upstream, as it does for the extension's endpoints under `/realms/{realm}/switchyard/` (`R-PRX-8`).
- **R-PRX-40** THE proxy SHALL apply `R-PRX-8` and `R-PRX-39` to every form of a path that Keycloak resolves to an endpoint of the extension, including percent-encoded characters, dot segments, repeated slashes and path parameters, and SHALL answer `400` without contacting any upstream for a path whose percent-encoding does not decode as UTF-8.
  Why on the path as Keycloak resolves it: nothing outside needs the extension's endpoints, and a match on the raw path lets encoded or dot-segment variants through; administrators send a resync to the cluster's URL on the internal network (`D-85`).
  Rejected: keeping the resync public, as an admin token suffices; rejecting all encoded slashes and path parameters.
  Revisit: when administrators need the resync from outside, or when the extension adds a path outside these prefixes.

### Keycloak on a relative path

- **R-PRX-67109** WHERE the relative path is not `/`, WHEN a public request's path, in a form that Keycloak resolves (`R-PRX-40`), begins with the segments of the relative path, THE proxy SHALL apply every rule that reads the path to the rest of that form, as it applies them to the whole path of a Keycloak at `/`; this covers the blocked extension endpoints (`R-PRX-8`, `R-PRX-39`, `R-PRX-40`), the freeze and the paths of the rules file (`R-PRX-58`), the holds (`R-PRX-19`) and the routing by markers while draining.
  The relative path matches whole segments only, in each form, so `/my-keycloak-old/realms/…` and `/my-keycloak/%2e%2e/realms/…` are not under `/my-keycloak`.
  The proxy takes the relative path from the cluster URLs (`R-CFG-6717`); this requirement extends the rules it names without changing their text.
  Why the rules that guard something, the blocked extension endpoints, the freeze and the hold's keys, remove the relative path from each normalized form of the path, not from the raw path (`D-67301`): a raw prefix check misses `/foo/../my-keycloak/realms/x/switchyard/apply`, whose raw path does not begin with the prefix but which a Keycloak that resolves dot segments would serve; the proxy already matches every form for this reason (`R-PRX-40`, `D-85`), and Keycloak 26.6 and 26.8 answering `400` to such paths is not a guarantee.
  Rejected: stripping the raw prefix once per request and giving every rule the rest, for the bypass above.
  Why the rules that match the raw path by pattern, the routing by markers and the selection of token and logout requests for the holds, get the raw path with the raw prefix removed (`D-67302`): they match only the normalized form, and Keycloak answers `400` to the others, so the request they would miss reaches nothing; they guard consistency, not access, and the freeze and the extension block stay on `D-67301`.
  Rejected: rewriting them to match segments, a larger change that brings nothing today; the proxy answering `400` itself for a path that is not normalized, as Keycloak's own check also refuses encoded characters such as `%6d` in a realm name, which the proxy would have to reproduce without knowing it fully, and a wrong `400` would break a legitimate admin path.
  Revisit: if Keycloak resolves paths in a way `KeycloakPath` does not model, if a hop between the proxy and Keycloak normalizes paths, or if Keycloak stops answering `400` to the forms that are not normalized, which `ContextPathIT` checks on each run of the extended tests.
- **R-PRX-67110** WHERE the relative path is not `/`, WHEN a public request's path does not begin with the relative path, THE proxy SHALL apply the rules to the path as it is, as it does today.
  Why not skip the rules: a path outside the relative path reaches nothing in Keycloak (`A-6782`), so a refusal or a hold costs nothing, while skipping them would open the freeze and the blocked endpoints to any path that the proxy normalizes differently from Keycloak.
  With `R-PRX-67109` it replaces the write freeze's withdrawn `A-68`.
- **R-PRX-67111** THE proxy SHALL forward a public request's path unchanged, with or without a relative path.
  So both clusters serve the same path as the public URL, and the proxy refuses to start when their paths differ (`R-CFG-6717`); rewriting paths, such as `BLUE` on `/auth` and `GREEN` on `/`, and an upgrade that changes the relative path are out of scope.

### Routing while draining

- **R-PRX-23** (restated, 009) WHILE the mode is draining, THE proxy SHALL route the protocol steps of the table below as it states, and every other request under `R-PRX-7`.
  A step that falls back to the mode goes to the drained-to cluster, where it works because the state it needs is replicated (`C-10`).

  | Step | Attributed by | Works on the drained-to cluster because |
  |---|---|---|
  | Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker (`R-PRX-7`) | attributed |
  | Authorization code redemption | code marker (`R-PRX-5`, `R-PRX-6`) | attributed |
  | Refresh, revocation, introspection, user info, logout | falls back | sessions are replicated |
  | Device authorization: verification and polling | falls back | the device and user code records are replicated (`R-SPI-34`) |
  | CIBA: callback and polling | falls back | the request and result records are replicated (`R-SPI-34`) |
  | Pushed authorization request, then authorization | falls back | the request record is replicated, with its key translated between the versions (`D-51`); the authorization request starts a browser flow on the drained-to cluster |
  | SAML artifact resolution | falls back | the artifact record and the client session note that holds the response are replicated |
  | Confirmation of an OIDC logout without an ID token hint, `/realms/{realm}/protocol/openid-connect/logout/logout-confirm` | `AUTH_SESSION_ID` marker | attributed (`D-183`) |
  | SAML single logout: an application's `LogoutResponse` to the realm's SAML endpoint, with `SAMLResponse` in the query or the form | `AUTH_SESSION_ID` marker | attributed (`D-182`, `R-SML-2`); a front-channel logout that outlasts the drain with sessions kept only in memory fails at its next application (`L-34`) |
  | Action token link from an email | `AUTH_SESSION_ID` marker (`R-PRX-7`) if the browser has one, otherwise falls back | attributed, or the token is signed with the shared keys (`C-14`) and its single-use record is replicated; a token bound to an authentication session (`asid`) that only the other cluster has starts a new flow there, or fails for an account link (`L-16`) |

  Why the logout confirmation: it needs the logout's authentication session, which only the cluster that showed the page has, so without the pin a logout confirmed after the drain started fails and the user stays signed in, for any drain time (`D-183`).
  Rejected: naming it as a limitation, since the fix is the routing rule of a login.
  Revisit: with the replication of authentication sessions (`D-133`).

### The hold

- **R-PRX-19** WHILE the mode is draining or in its closing step, WHEN a public request names a user or a session that a batch still queued for the request's target cluster also names, THE proxy SHALL hold the request until no such batch is queued or the hold timeout `switchyard.hold.timeout`, 2 seconds by default, expires, and then forward it (`C-5`).
  This removed `L-2`, a request routed to a cluster before a queued batch it depends on.
  The hold orders a request after the batches queued before it; when both clusters change the same user or session at the same moment, the last write wins on each and they disagree until the next change or a resync (`L-37`).
- **R-PRX-20** THE proxy SHALL take the names from the payload of the `KEYCLOAK_IDENTITY` cookie (`sub`, `sid`), and for token, revocation, introspection and logout requests from the payload of the `refresh_token`, `token` or `id_token_hint` parameter (`sub`, `sid`) in the form body, or for a logout also in the query, without verifying signatures, because they serve only to delay a request (`D-47`, `A-28`).
- **R-PRX-21** IF the number of requests held for a target reaches `switchyard.hold.max-requests`, 1000 by default, THEN THE proxy SHALL forward further requests without holding them and count them, as `holdOverflows` in the status.
  A held request that ends before its batch, because its hold timed out or its client disconnected, frees its slot at once, but leaves a small registration on the batch until the batch ends (`L-42`, `R-PRX-98`).
- **R-PRX-22** THE proxy SHALL count held requests, and requests whose hold timed out, per target cluster in the status, as `held` and `holdTimeouts`.
- **R-PRX-64** WHILE the mode is draining, WHEN a token request polls with a `device_code`, THE proxy SHALL hold it as `R-PRX-19` does while a batch still queued for the request's target puts or removes the single-use record whose key is `dc.<device_code>`, found by that key's hash in the batch's envelope (`D-97`, `A-72`).
- **R-PRX-65** WHILE the mode is draining, WHEN a token request has the `grant_type` `urn:openid:params:grant-type:ciba`, THE proxy SHALL hold it as `R-PRX-19` does while a batch still queued for the request's target names the poll's realm, the realm of its path `/realms/{realm}/…`, and puts or removes any single-use record (`A-72`).
  Why a key per realm, `r:` and the realm's name, which the store adds to a batch's hold keys only, and only when the batch has a single-use key: `SwitchyardEventStore.blocking` keeps its signature, so the seam of `C-12` and a later persistent store need nothing new, and batches of one realm still deliver in parallel, as the delivery order keeps the keys of `C-8` (`D-210`).
  Rejected: a query by realm in the store; the realm key among the ordering keys, which would serialize every batch with a single-use record in a realm.
  Revisit: if a persistent store is planned again (`D-206`) and needs the hold keys in its index.
- **R-PRX-66** WHILE the mode is draining, WHEN a request to one of Keycloak's administrative APIs names a user or a session in its path, in any form that Keycloak resolves (`R-PRX-58`), THE proxy SHALL hold it as `R-PRX-19` does for that user or session:
  - the admin API and the realm's admin extensions, such as the admin console's `ui-ext` and attack detection: every pair of segments `users/{id}` below `/admin/realms/{realm}/`, and `/admin/realms/{realm}/sessions/{id}`;
  - the admin API v2, `/admin/api/{realm}/…`, by the same pairs of segments `users/{id}` and `sessions/{id}` below the realm, so that a later version's resource for users or sessions is held without a change, although 26.6.4, 26.7.5 and 26.8.2 have none (`A-73`; user input: hold it now);
  - the SCIM API's `/realms/{realm}/scim/v2/Users/{id}`.

  Why every pair `users/{id}` and not a list of endpoints: the admin API, the admin console's `ui-ext`, attack detection and an extension's own endpoints all name a user this way, and a segment such as `count` after `users` names no user of a batch (`D-212`).
  Rejected: a list of user paths per version (`D-201`), which an extension's endpoints would miss.
  Revisit: when the admin API v2 adds users.
- **R-PRX-67** WHILE the mode is draining, WHEN a request carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL take `sub` and `sid` from its payload without verifying it, as it does for logging (`R-LOG-6`), and hold the request as `R-PRX-19` does; an opaque, encrypted, malformed or oversized token names nothing.

The hold's timeout, its maximum (`R-PRX-21`) and its span (`R-TRC-8`) apply to every hold; an ID read from a path or a token is unverified, like the cookie's, so a forged one only delays the request.

### The cutover endpoint

- **R-PRX-10** (restated, 022) WHEN the proxy receives `POST /q/switchyard/cutover` on the management interface with a valid secret, a mode in its body (`R-PRX-87`) or, until 1.0, in the query parameter `mode` (`R-PRX-89`), and an allowed transition (`R-PRX-11`), THE proxy SHALL switch to that mode for requests arriving afterwards and respond `200` with the `mode` and, when the request starts or moves a drain, the drain's deadline as `drainDeadline` (009).
  IF the proxy cannot write the new state to its state file, THEN it answers `503` and keeps the mode (`R-PRX-32`).
- **R-PRX-87** WHEN the proxy receives `POST /q/switchyard/cutover` with a body `{"mode": "<mode>", "drain": "<duration>", "force": true}`, of which `drain` and `force` are optional, THE proxy SHALL handle it as it handles the query parameters of the same names, with the same answers and refusals.
  `drain` is a duration as the option `switchyard.drain.time` takes it, such as `0s` or `5m`; `force` is a JSON boolean.
  Why the body: every management call that changes something takes its values as a JSON body, as a REST API does, so operators and scripts write each call the same way (user input).
  Why whatever the `Content-Type`: the proxy reads the body as JSON as it does for the capture and the purge calls, so one rule holds for all management calls, and refusing a body without the header would break `curl --data` without `-H` for no gain, as the endpoint takes only JSON (`D-253`).
  Rejected: answering `415` without `application/json`, as the capture and purge calls would then differ again.
  Revisit: if a management call takes a second format.
- **R-PRX-88** IF the body of a cutover request is not a JSON object, names a field other than `mode`, `drain` and `force`, or has a field of the wrong type, or the mode is missing or unknown, or `drain` is not a duration of zero or more, THEN THE proxy SHALL answer `400` with the reason and change nothing.
  Why unknown fields too: a typo such as `"drian"` would otherwise switch with the default drain time.
- **R-PRX-89** WHEN a cutover request has no body and has the query parameter `mode`, THE proxy SHALL handle it as before and log a `WARN` line for each such request that the query parameters are deprecated and removed in 1.0, naming the body that replaces them; IF a request has both a body and any of the query parameters `mode`, `drain` or `force`, THEN THE proxy SHALL answer `400` and change nothing (`A-78`).
  Why both refused: the proxy would otherwise have to pick one, and the operator would not know which.
  The query parameters stay through the 0.x releases, and 1.0 removes them; each 0.x release's notes say so under Upgrading, and 1.0's notes say they are gone (user input).
  Why a line per request: an operator who reads the log after an upgrade finds the warning next to the call that caused it, and cutovers are rare, so the lines don't flood the log (`D-254`).
  Rejected: once per start, as a script that runs weeks after the start would leave no trace.
- **R-PRX-90** THE proxy SHALL write the cutover call with a body wherever it prints one, such as in the status page's advice and in the `next` text of a refusal.
- **R-PRX-13** IF a cutover request has a missing or wrong secret, THEN THE proxy SHALL respond `401` and keep the current mode (`C-11`).

### Transitions and refusals

- **R-PRX-11** (restated, 009) THE proxy SHALL accept from an operator only a request for `BLUE` or `GREEN`; a request for the other cluster's mode SHALL start a cutover through the entry step (`R-DLV-12`) and the draining mode toward it, a request for the drained-to cluster's mode during the drain or its closing step SHALL move the drain's deadline (`R-PRX-42`), and a request for the mode it came from during the drain or its closing step SHALL return to that mode at once, under the refusals of `R-PRX-12`.
  The modes and their transitions: `BLUE`→`DRAINING_TO_GREEN`→`GREEN`, `GREEN`→`DRAINING_TO_BLUE`→`BLUE`, and from each draining mode back to the mode it came from.
- **R-PRX-43** IF an operator requests a draining mode, THEN THE proxy SHALL respond `400`, naming the cluster's mode to request instead; the draining modes stay states that the status and the timeline show.
  Why: one request per switch, every drain ends through the closing step, and the guides and the advice explain fewer states.
- **R-PRX-12** (restated, 018) IF a cutover request names a disallowed transition, such as the mode the proxy is in, would route regular traffic to a cluster that is not ready, or, when it starts a cutover, meets a refusal of `R-STA-10`, `R-PRE-17`, `R-CAP-11` or `R-DLV-13`, THEN THE proxy SHALL respond `409` with the reason, the code (`R-STA-15`) and the next step (`R-STA-14`), and keep the current mode; AND IF it starts a cutover while a target has spilled batches, parked keys or a resync of them in progress, THEN THE proxy SHALL respond `409` with the code `BACKLOG_SPILLED`, naming the target, its spilled batches and its parked keys, also for a forced request.
  The refusals of a request that starts a cutover are checked before the entry step; a request during the drain is refused only for a target that is not ready, as the closing step waits for the queue.
  Why `BACKLOG_SPILLED`: the drain needs the keys and the items of every queued batch, which the spill does not keep in memory, so every rule of the drain, the hold (`R-PRX-19`) and the echo of logouts (`R-PRX-27`), meets only batches in memory; and a switch never leaves the cluster that served the users without the other cluster's changes; the operator waits until the spill is read back and the keys resynced, as the cutover already waits for a backlog.
- **R-PRX-101** WHILE a cutover request waits in its entry step, THE proxy SHALL refuse every other cutover request, forced or not, with `409` and the code `ENTRY_STEP_RUNNING`; WHEN a request leaves its entry step and the mode changed meanwhile, THE proxy SHALL refuse it with `409` and the code `MODE_CHANGED_CONCURRENTLY`.
  The entry step lasts from its start until the request has changed the mode, or has been refused or abandoned, so it covers the preflight and the refusals that the request checks again after the wait (`R-DLV-19`, `R-PRX-104`); the check comes before a request's own preflight and refusals.
  A request whose change of the mode loses to another change in the state store is refused with `MODE_CHANGED_CONCURRENTLY` as well.
  Why (`D-271`): one cutover request at a time from the start of its entry step to its mode change, and a request that waited applies only to the mode it saw, as a forced request that overtook a waiting one changed the state that the waiting one had checked, which then applied against the changed mode and could clear the force.

### The entry step

- **R-DLV-12** WHEN an operator requests a cutover to the other cluster, THE proxy SHALL enter the entry step: keep routing to the active cluster, deliver each new batch for the target before it answers (`R-DLV-8`), and enter the draining mode once the batches that were queued toward the target at the request have been applied or failed; the request answers once the drain begins.
  Why: under load, the queue of a background delivery is rarely empty, so a refusal of any pending batch would refuse the cutover again and again; once new batches are delivered before the answer, the queue only shrinks.
  The entry step is memory only, as no mode keeps it (`D-173`); IF the caller closes the connection, THEN the proxy abandons the request, logs a `WARN` line and keeps the mode.
- **R-DLV-13** IF a batch queued toward the target is older than 10 seconds at the request, by the time the proxy accepted it, or the batches queued at the request are not applied within 10 seconds, THEN THE proxy SHALL return to answering after queueing, keep the active cluster's mode, refuse the cutover with `409` naming the pending count, with the code `BACKLOG_TOO_OLD` or `BACKLOG`, and record the attempt in the timeline.
  Why: a queue that old shows a target that is behind rather than one that keeps up under load.
- **R-DLV-19** THE proxy SHALL keep delivering each new batch before it answers until the mode has changed to the draining mode, also while the switch's preflight runs after the entry step (`R-DLV-12`).
  The request that leaves its entry step changes the mode before the entry step ends, so a batch accepted between the end of the wait and the mode change is not answered before it is delivered.
- **R-PRX-104** WHEN a cutover's preflight has run, THE proxy SHALL check the clusters' readiness and capture states again before it changes the mode.
  The proxy runs the preflight first and computes the refusals of `R-PRX-12` after it, so a cluster that becomes not ready, or a node that stops recording, during the preflight refuses the cutover; a request that waited in its entry step runs both again after the wait.

### The drain and the closing step

- **R-PRX-42** WHEN a cutover enters the draining mode, THE proxy SHALL end the drain through the closing step once the drain time has passed, `switchyard.drain.time`, 60 seconds by default; a request MAY name its own drain time, such as `"drain": "300s"`, and a new request for the same target during the drain or its closing step SHALL move the deadline to its own drain time from now, so `"drain": "0s"` ends the drain at once.
  THE status SHALL show the drain and the time left, the timeline records it, and the state file keeps the deadline, so a restarted proxy resumes the drain, or goes on to the closing step if the deadline has passed (`D-173`).
  Why a fixed time: it is simple to explain and to show in a demo.
- **R-PRX-44** WHEN a drain ends, THE proxy SHALL enter the closing step: send no request to the drained-from cluster, also none that a login marker would route back, keep delivering before it answers and keep the per-request hold as while draining, and switch to the target's mode once the requests in flight to the drained-from cluster have finished, the target's queue is empty and the target is ready.
  Why: the extension dispatches after the commit and Keycloak answers only after the dispatch (`A-63`, `D-176`), and while draining the proxy answers only once the target applied the batch, so once the drained-from cluster's requests in flight have finished, their batches are applied or failed open; the end of a drain then needs no refusal for pending batches and no global hold.
  The proxy counts a request as in flight at the moment it routes it, so no request reaches the drained-from cluster without being counted (`R-PRX-14`).
  A login still open on the drained-from cluster starts again on the target.
  After a switch between Keycloak versions, an Admin Console or Account Console open in a browser can fail to load parts of the other version or have its tokens refused (`L-30`).
- **R-PRX-45** WHILE the target's queue does not empty in the closing step, such as for a delivery that keeps failing, THE proxy SHALL stay in the closing step without routing to the drained-from cluster, and the status SHALL say what it waits for: requests in flight, pending batches or a target that is not ready; the maximum retry time of `R-DLV-5` ends the wait for a failing batch.
- **R-PRX-46** WHEN an operator requests a cutover with `force`, THE proxy SHALL skip only the waits and refusals for pending batches toward the target, the entry step (`R-DLV-12`, `R-DLV-13`) and the closing step's wait for the target's queue, drain for the request's drain time, keep delivering the queue in the background, log the users and sessions of the pending batches as a resync body, keep them as `forcedCutover` in the authenticated status JSON, and record the forced cutover with the pending count in the timeline.
  It still refuses a target that is not ready, a node that does not record and a spilled backlog (`R-PRX-12`), and the closing step still waits for the requests in flight to the drained-from cluster.
  A forced request for the same target during a drain or its closing step makes that switch forced, and a later request without `force` makes the closing step wait for the queue again.
  Why, though it breaks the guarantee that the target holds all changes before it gets traffic: it is the emergency procedure, and the operator or SRE on duty may have no access to the load balancer to bypass the proxy.
  A batch delivered after the switch can overwrite a change that the target made to the same user since (`L-32`); the operator can purge the queue and resync from the logged body instead.

### The route of replication

- **R-PRX-110** THE operator SHALL choose the route of replication on the proxy, `proxy`, as today and the default, or `direct`; WHEN the operator chooses `direct`, THE proxy SHALL accept it only when both clusters are ready and the node report shows every node of both reaching the other cluster, and SHALL refuse it otherwise with the nodes that do not (`C-16`); THE proxy SHALL NOT change the chosen route on its own, and SHALL change the route the nodes use only for the drain, to `proxy` when it starts and back to the chosen route when its closing step ends (`R-PRX-111`, `R-PRX-112`), and while it switches them to `direct` (`R-PRX-114`).
- **R-PRX-111** WHEN the operator starts the drain while the route is `direct`, THE proxy SHALL have every node of both clusters send to the proxy, and SHALL start routing users to the drained-to cluster only when the node report shows every node sending to the proxy and the outbox of both clusters is empty; IF this does not hold within the bound of the entry step, THEN THE proxy SHALL refuse the drain with the nodes and the entries it waited for.
  Why: the hold then knows each change in flight from the queue alone, without a list of keys.
- **R-PRX-112** THE proxy SHALL refuse the start of a cutover, a rollback included, while the outbox of either cluster has an entry, a dead letter included, and the refusal SHALL name the cluster, the number of entries and the calls of `R-APL-33`; THE proxy SHALL NOT make the drain's closing step wait for an outbox entry that arose after the drain started; WHEN the closing step ends, THE proxy SHALL restore the route the operator chose.
  Why: an entry sent after the switch would send a snapshot of the old source over newer changes of the new one (`R-RSY-3`, `L-6`).
  The closing step does not wait for an entry that arises during the drain, as a failing send would otherwise hold the switch for the outbox's whole retry time; the operator sees such an entry in the status and the alerts, and the next cutover refuses until it is sent or removed.
- **R-PRX-113** WHEN the proxy checks the outboxes for the start of a cutover, THE proxy SHALL read each cluster's capture report at that time (`R-SPI-93`), and SHALL fall back to the report it last observed when that call fails.
  Why: with the counts of the relay's last read, a cutover right after an outbox empties was refused with `OUTBOX_NOT_EMPTY`.
- **R-PRX-114** WHEN the route the nodes use is to change from `proxy` to `direct`, as the operator chose `direct`, the drain's closing step ended with the route `direct` or the proxy started with it, THE proxy SHALL deliver each batch toward either cluster before it answers, SHALL keep the nodes on `proxy` until neither cluster's queue has a pending or in-flight batch, SHALL then have the nodes send directly, and SHALL stop delivering before it answers once the node report shows every live node of both clusters using `direct`; WHEN the route the nodes use changes back from `direct` to `proxy`, THE proxy SHALL likewise deliver each batch toward either cluster before it answers until the node report shows every live node of both clusters using `proxy`.
  WHEN the operator chose `direct` and this does not complete within the bound of the entry step, THE proxy SHALL keep the route `proxy` and refuse the choice with `QUEUE_NOT_EMPTY` and the batches of each queue, or with `ROUTE_NOT_CONFIRMED` and the nodes that do not use `direct`; WHILE a choice of `direct` waits, THE proxy SHALL refuse another choice of the route and a cutover with `ROUTE_CHANGE_RUNNING`.
  IF a batch is answered before it was applied while the nodes switch between the routes, THEN THE proxy SHALL log a `WARN` line with the resync body of its users and sessions (`L-50`).
  Why: the apply has no check against an older snapshot, so a batch that waits in the proxy's queue and is delivered after a newer direct send of the same user or session would undo that change; the queues hold batches when the other cluster was not ready, a delivery was retried, or a batch was simply still on its way, and a node takes the direct route as soon as its capture record names it; on the way back, one node may still send directly while another already sends to the proxy, so a batch queued at the proxy can arrive after a newer direct send of another node.
  Alternatives rejected: refusing `direct` while a queue has batches, as batches accepted between the check and the nodes' switch are delivered in the background and can still arrive after a direct send; switching at once and relying on the operator to wait for empty queues, which the drain's end cannot do.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-9` The markers are the suffix `~sy-blue` or `~sy-green` on the `AUTH_SESSION_ID` value and on the authorization code (`R-PRX-3` … `R-PRX-6`, `D-17`).
  Why: `~` is neither base64url nor `.`, which Keycloak uses for its own route suffix, so a marker is found and stripped without parsing the value, and the routing keeps no per-flow state (`A-5`, `A-6`).
- `D-47` The hold reads `sub` and `sid` from the identity cookie and the token parameters without checking the signature (`R-PRX-19`, `R-PRX-20`).
  Why: the names serve only to delay a request, so a forged one costs its sender at most the hold timeout.
  It first polled the store every 25 ms until no open batch for the target shared a key; the hold now waits for the future of the latest batch that names its keys (`D-257`, `R-PRX-91`).
  Rejected at first: completion listeners per key, which `D-257` adopted in a form that runs outside the store's lock.
- `D-173` A cutover runs as one state machine on the proxy, `CutoverRun`, with an entry step, the drain and a closing step, and only the drain is a mode that the state file keeps, with its deadline (`R-DLV-12`, `R-PRX-42`, `R-PRX-44`).
  Why: a restarted proxy repeats the entry step's checks on the next request, and the closing step follows from the deadline.
  Rejected: persisting every step; keeping the draining modes as operator requests.
  Revisit: if a restart during a cutover confuses operators.
- `D-129` A future milestone, not scheduled, lets the proxy route chosen traffic to the cluster that does not serve the rest, as a canary: by client IP address, a special cookie, a user ID or chosen session IDs ([012](../specs/012-canary/spec.md)).
  Why: before the switch, an operator or an application team wants to try the new version with real users and applications, and since sessions replicate in both directions, a canary user can return to the serving cluster without signing in again.
  Rejected: a canary by percentage of traffic, which spreads one user across both versions; testing only in a staging environment, which misses the production data and integrations.
  Revisit: when the tests of 008 show how applications verify a new version today, or when `keycloak/keycloak#50802` settles on an upgrade mode in Keycloak.
- `D-132` A future enhancement, not scheduled, signs the cluster markers on the `AUTH_SESSION_ID` cookie and the authorization code with an HMAC over the marker and the value it marks, under a key that the proxy generates at each start and keeps only in memory, so only a marker that the proxy issued routes a request back to the drained-from cluster.
  Why: it narrows `TM-5` from any client to one that started a login on the drained-from cluster before the drain; a restart of the proxy only makes the open logins start again.
  Rejected: none; unsigned markers stay, with the drain bounded in time (`R-PRX-42`).
  Revisit: if the window of `TM-5` grows (user decision on the marker review).

## Assumptions

- **A-4** Both clusters are configured with the same full `--hostname` and with `--proxy-headers` set to the type of `switchyard.proxy-headers` (`R-CFG-15`), so `iss` and cookie attributes do not depend on which upstream served a request.
  001 assumed `forwarded`; 013 added `xforwarded`.
- **A-6** Clients treat authorization codes as opaque strings, and browsers return cookie values unchanged, so markers that the proxy adds and removes are invisible to clients, browsers and Keycloak.
  In Keycloak 26.8.2 the `AUTH_SESSION_ID` value is `base64url(id.signature)` with an optional `.route` suffix, and the companion cookie `KC_AUTH_SESSION_HASH` is computed on the server from the decoded ID, so it does not see the marker.
- **A-28** The payloads of the `KEYCLOAK_IDENTITY` cookie and of refresh, access and ID tokens are JWTs whose `sub` and `sid` the proxy can read without a key (`AuthenticationManager` in 26.8.2); lightweight access tokens and some grants omit `sid`, and requests without these names are not held.
- **A-71** Keycloak 26.6.4, 26.7.5 and 26.8.2 map `--proxy-headers=xforwarded` to Quarkus's `allow-x-forwarded`, `enable-forwarded-host` and `enable-forwarded-prefix`, and `forwarded` to `allow-forwarded` and `enable-forwarded-host` (`ProxyPropertyMappers`); Quarkus 3.33 and 3.40 (`ForwardedParser`) read from `Forwarded` the first `for`, `proto` and `host`, with the port within the host, and no prefix, and from `X-Forwarded-*` the first value of `-For`, `-Proto`, `-Host` with the port within it, `-Port`, which overrides that port, `-Ssl: on` as `https`, and `-Prefix`, while the proxy takes the last (`R-PRX-62`); Quarkus 3.40.1.2 reads `-Prefix` from the first header line whole; the plan of 013 confirmed it for the Quarkus of 26.6.4, 3.33.2.1, which was not compared directly.
- **A-72** Keycloak 26.6.4, 26.7.5 and 26.8.2 store a device authorization under `dc.<device_code>`, without the realm (`OAuth2DeviceCodeModel.createKey`), and the code is random; a CIBA request under `dc.<id>`, where the ID is the `jti` of the request, while the poll's `auth_req_id` is that request encrypted under the realm's AES key (`CIBAAuthenticationRequest.serialize`), so the proxy cannot derive the record's key from a CIBA poll.
- **A-73** In Keycloak 26.6.4, 26.7.5 and 26.8.2, the admin API names a user as `users/{id}` under `/admin/realms/{realm}/`, and so do the admin extensions that name one, such as `ui-ext/effective-roles/users/{id}`, `ui-ext/role-mapping-delete/users/{id}` and `attack-detection/brute-force/users/{id}`, while the admin API v2 has only clients (`AdminApi` in 26.8.2) or is missing (26.6.4).
- **A-78** No script sent both a body and the query parameters to the cutover before 022; the proxy ignored the cutover's body then, so a script that sent one did so by accident.
- **A-80** Browsers send `Content-Length` with a form, also over HTTP/2, so a form without a length (`R-PRX-103`) comes from scripted clients rather than from users' browsers.
- **A-6782** Keycloak serves nothing that changes state outside its relative path; with `--http-relative-path`, a request outside it gets a `404` or a redirect to it.
  The 67026 plan measured it on 26.6.4 and 26.8.2: `/` answers `302` to the relative path and every other path outside it `404`; the relative path matches case-sensitively by whole segments; paths that are not normalized, such as `/foo/../my-keycloak/…`, `//my-keycloak/…` or `/my-keycloak/realms/master/%73witchyard/x`, answer `400`; and the management interface moves under the relative path too, as `--http-management-relative-path` defaults to `--http-relative-path`.

## Verification

| Requirements | Verified by |
|---|---|
| `R-PRX-1` … `R-PRX-9`, `R-PRX-16`, `R-PRX-23` | `RoutingTest`, `MarkerTest` |
| `R-PRX-1`, `R-PRX-17`, `R-PRX-18` | `RoutingTest`, `TrustedProxiesTest`, `ForwardedParserTest` |
| `R-PRX-61`, `R-PRX-62` | `ForwardedHeadersTest`, `ForwardedParserTest` (the last prefix counts), `XForwardedIT` |
| `R-PRX-63`, `A-71` | `ForwardedParserTest`, `XForwardedRoutingTest` |
| `R-PRX-39`, `R-PRX-40` | `RoutingTest`, `KeycloakPathTest`, `PublicBlockIT` |
| `R-PRX-47` | `MarkerTest` |
| `R-PRX-48` | `RoutingTest`, `DeliveryTest` |
| `R-PRX-19` … `R-PRX-22` | `HoldTest`, `RequestHoldTest`, `FlowsIT` |
| `R-PRX-64`, `R-PRX-65`, `A-72` | `RequestHoldTest`, `InMemoryEventStoreTest`, `FlowsIT`, `DrainingIT` |
| `R-PRX-66`, `R-PRX-67` | `RequestHoldTest`, `FlowsIT`, `DrainingIT` |
| `R-PRX-10` … `R-PRX-14`, `R-PRX-42` … `R-PRX-46` | `CutoverTest`, `DrainingIT` |
| `R-PRX-44`, `A-63` | `DrainingIT`, on each supported version |
| `R-DLV-12`, `R-DLV-13` | `IngestionTest`, `CutoverTest`, `DrainingIT` |
| `R-PRX-101`, `R-DLV-19`, `R-PRX-104` | `CutoverTest` (a forced request during an entry step is refused; a request whose mode changed during its entry step is refused; a batch ingested during the preflight after the entry step is delivered before it is answered; a cluster that becomes not ready during the preflight refuses the cutover) |
| `R-PRX-103` | `HoldTest` (a token request over HTTP/2 without a length is held and its marker stripped; a form past the limit arrives whole) |
| `R-PRX-87` … `R-PRX-89` | `CutoverTest` |
| `R-PRX-90` | `AdviceTest`, `ManagementLogTest` |
| `R-PRX-110` | `RouteRoutesTest` (including a member named by a live view without a report), `NodeDepartureIT` (an independent import departs without holding the direct route back) |
| `R-PRX-111`, `R-PRX-112` | `CutoverCheckTest`, `DirectRouteIT` |
| `R-PRX-113` | `CutoverTest` |
| `R-PRX-114` | `RouteRoutesTest`, `IngestionTest`, `dev/ci.sh compose kubernetes` |
| `R-PRX-67109` | `KeycloakRootTest` (the forms below the root, also of `/foo/../my-keycloak/…`, `//my-keycloak/…`, a path parameter and an encoded character, and `strip` of whole segments); `ContextPathTest` (below the root: the extension's paths answer `404`, also through a dot segment, a frozen write and an absolute-form write are refused while recording, a token request's code loses its marker, a token request is held during a drain, and a flow continuation follows its marker); `RequestHoldTest` (the admin keys and the realm below the root); `ContextPathIT` |
| `R-PRX-67110` | `KeycloakRootTest` (a path without the root, and the sibling `/my-keycloak-old` keep all their segments, and `/my-keycloak/%2e%2e/…` resolves to a path that is not below the root); `ContextPathTest` (the extension's path outside the root answers `404`); the existing tests, which run with the root `/` |
| `R-PRX-67111` | `ContextPathTest` (the fake cluster receives the path unchanged); `ContextPathIT` |
| `A-6782` | `ContextPathIT` (the measured forms sent straight to a node answer `404`, `302` or `400`; the health check below the relative path on the management port) |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the routing by mode, the markers, the block of `/realms/{realm}/switchyard/` and the cutover endpoint (`R-PRX-1` to `R-PRX-14`, `R-PRX-16`), with `D-9`, `D-16` and `D-17`.
- [002](../specs/002-single-upgrade/spec.md) added the trusted proxies (`R-PRX-17`, `R-PRX-18`) and restated `R-PRX-1`.
- [003](../specs/003-multi-node/spec.md) added the hold and the routing table of protocol steps (`R-PRX-19` to `R-PRX-23`), removing `L-2`, with `D-47`.
- [004](../specs/004-operating/spec.md) added the block of `/admin/realms/{realm}/switchyard/` in every form Keycloak resolves (`R-PRX-39`, `R-PRX-40`), with `D-85`.
- [009](../specs/009-hardening/spec.md) made the cutover one request per switch with the entry step, the drain time and the closing step (`R-PRX-42` to `R-PRX-46`, `R-DLV-12`, `R-DLV-13`), added the markers' rule while asleep and the connections' lifetime (`R-PRX-47`, `R-PRX-48`), and restated `R-PRX-10`, `R-PRX-11`, `R-PRX-12` and `R-PRX-23`, with `D-173`, `D-176`, `D-182` and `D-183`.
- [013](../specs/013-completeness/spec.md) added the `X-Forwarded-*` headers (`R-PRX-61` to `R-PRX-63`) and the holds of device and CIBA polls, admin paths and bearer tokens (`R-PRX-64` to `R-PRX-67`), with `D-210` and `D-212`.
- [018](../specs/018-queue-spill/spec.md) restated `R-PRX-12` with the refusal `BACKLOG_SPILLED`.
- [022](../specs/022-cutover-body/spec.md) moved the cutover's values into a JSON body (`R-PRX-87` to `R-PRX-90`) and restated `R-PRX-10`, with `D-253` and `D-254`.
- [023](../specs/023-review-findings/spec.md) allowed one cutover request at a time through the entry step and checked the clusters again after the preflight (`R-PRX-101`, `R-PRX-104`), kept delivering before the answer until the drain (`R-DLV-19`), and read forms without a length (`R-PRX-103`), with `D-271`, `D-274` and `A-80`.
- [026](../specs/026-durable-replication/spec.md) added the route of replication, its handover in a drain, the outbox's refusal of a cutover and the switch between the routes (`R-PRX-110` to `R-PRX-114`).
- [029](../specs/029-node-departure/spec.md) restored the direct-route check for expected members without reports (`R-PRX-110`).
- [67026](../specs/67026-context-path/spec.md) applied the rules that read a path below Keycloak's relative path and forwarded the path unchanged (`R-PRX-67109` to `R-PRX-67111`), with `D-67301`, `D-67302` and `A-6782`, folded in above.
