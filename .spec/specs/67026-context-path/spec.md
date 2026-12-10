# 67026 Keycloak on a context path

Status: accepted; frozen.

The requirements now live in the [configuration](../../capabilities/configuration.md), [routing and cutover](../../capabilities/routing-and-cutover.md), [write freeze](../../capabilities/write-freeze.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md) and [docs](../../capabilities/docs.md) capabilities; this spec is history.

## Goal

Switchyard works with Keycloak served on a context path of a shared host, such as `https://apps.example.org/my-keycloak`, where the ingress passes the path on unchanged and Keycloak runs with `--http-relative-path=/my-keycloak` (user input).
Today the proxy forwards such a path unchanged, and its own calls to Keycloak work when the cluster URLs carry the path, so Switchyard seems to work; but every rule that reads a request's path expects `/realms/…` or `/admin/…` at its start and misses `/my-keycloak/realms/…`.
The first thing users notice is that logins by authorization code fail as soon as Switchyard wakes: the proxy marks the `code` of every redirect while it is not asleep, but removes the marker only from a token request whose path it recognizes, so Keycloak receives `code=…~sy-blue`.
Unnoticed, the proxy also forwards the extension's endpoints on its public port (`R-PRX-8`, `R-PRX-39`), lets frozen and unknown writes through while Switchyard records (`R-PRX-58`), and neither holds nor routes by markers while a switch drains (`R-PRX-19`).
The ingress that strips the path in front of a Keycloak at `/` already works: Keycloak builds its URLs from the path in its `--hostname`, or from the `X-Forwarded-Prefix` that the proxy passes on (`R-PRX-62`) when its `--hostname` has none; this feature documents it beside the new case.

Personas: the administrator new to Switchyard, whose Keycloak shares an ingress with other applications, the security reviewer, who checks that the freeze and the blocked endpoints hold under the path, and the on-call SRE.

## Scope

In scope:

- Keycloak's relative path, taken from the cluster URLs, and every rule of the proxy that reads a public request's path: the blocked extension endpoints, the freeze and its rules file, the holds, the routing by markers while draining, and the handling of token and logout requests.
- A start-up check of the cluster URLs.
- The tests and the operations guide.

Out of scope:

- Rewriting paths, such as BLUE on `/auth` and GREEN on `/`: the proxy forwards a request's path unchanged, so both clusters serve the same path as the public URL.
- An upgrade that changes the relative path.
- The `Forwarded` header type with an ingress that strips the path, as RFC 7239 has no prefix and Keycloak reads none from it; such an ingress needs `switchyard.proxy-headers=xforwarded`, as today.
- Keycloak's management interface and its own relative path (`--http-management-relative-path`), which the proxy does not carry.
- The extension, which does not read request paths.

## Requirements

- **R-CFG-6717** THE proxy SHALL take Keycloak's relative path from the path of `switchyard.clusters.blue.url` and `switchyard.clusters.green.url`, without a trailing slash, with `/` when it is empty; IF the two paths differ, or a path has a query, a fragment, a percent-encoded character, a dot segment, an empty segment or a `;`, THEN THE proxy SHALL refuse to start with a message naming the URLs.
  A path of several segments, such as `/apps/my-keycloak`, is allowed.
  Why from the URLs and not a new option: the proxy already sends its deliveries, capture reads, preflight reads and resyncs to these URLs, so they carry the path anyway, and a second place to set it could disagree with them.
  Why refuse different paths: the proxy forwards a request's path unchanged, so a cluster on another path would answer `404` to every request after a switch.
- **R-PRX-67109** WHERE the relative path is not `/`, WHEN a public request's path, in a form that Keycloak resolves (`R-PRX-40`), begins with the segments of the relative path, THE proxy SHALL apply every rule that reads the path to the rest of that form, as it applies them to the whole path of a Keycloak at `/`; this covers the blocked extension endpoints (`R-PRX-8`, `R-PRX-39`, `R-PRX-40`), the freeze and the paths of the rules file (`R-PRX-58`), the holds (`R-PRX-19`) and the routing by markers while draining.
  The relative path matches whole segments only, in each form, so `/my-keycloak-old/realms/…` and `/my-keycloak/%2e%2e/realms/…` are not under `/my-keycloak`.
- **R-PRX-67110** WHERE the relative path is not `/`, WHEN a public request's path does not begin with the relative path, THE proxy SHALL apply the rules to the path as it is, as it does today.
  Why not skip the rules: a path outside the relative path reaches nothing in Keycloak, so a refusal or a hold costs nothing, while skipping them would open the freeze and the blocked endpoints to any path that the proxy normalizes differently from Keycloak.
- **R-PRX-67111** THE proxy SHALL forward a public request's path unchanged, with or without a relative path.
- **R-PRX-67112** THE paths that the proxy prints, such as the unknown writes on the status page and in its log, the custom endpoints of the preflight check and the `next` texts of refusals, SHALL be relative to Keycloak's relative path, as the operator writes them in the rules file; the `DEBUG` line of each refusal (`R-LOG-8`) is exempt and prints the request's path as it came, so that it matches the user's report.
- **R-TST-6721** The tests SHALL cover each rule of `R-PRX-67109` with a relative path, including encoded slashes, dot segments and a sibling path such as `/my-keycloak-old`, and an end-to-end test SHALL run both clusters with a relative path through a login, a token refresh, a frozen write refused while recording, a `404` for the extension's endpoints and a cutover with a drain.
- **R-DOC-6760** THE operations guide SHALL describe Keycloak on a context path: the ingress that passes the path on, with the cluster URLs that carry it and the same path on both clusters, and the ingress that strips it, with `switchyard.proxy-headers=xforwarded`; its section on blocking the extension's endpoints SHALL name the paths under the context path, its section on the rules file SHALL say that rules leave the context path out; it SHALL name the paths that move under the context path on Keycloak's management port, the health checks and the metrics' scrape path; and it SHALL say that an ingress that strips the path in front of a Keycloak with a relative path is not supported, as the proxy does not add the path back.

## Restated and withdrawn from earlier specs

- `A-68` (withdrawn): Keycloak may run on a relative path; `R-PRX-67109` and `R-PRX-67110` replace it; the last task marks it withdrawn in the [write freeze](../../capabilities/write-freeze.md) capability.

`R-PRX-67109` extends the rules it names without changing their text.

## Assumptions

- **A-6782** Keycloak serves nothing that changes state outside its relative path; with `--http-relative-path`, a request outside it gets a `404` or a redirect to it.
  To verify in the plan against Keycloak's sources, as [Researching Keycloak's internals](../../../docs/development/keycloak-research.md) says.
- **A-6783** BLUE and GREEN of one deployment run with the same relative path, as clients reach both on one public URL.
- **A-6784** The proxy's calls to Keycloak append their paths to the cluster URL and so already work on a relative path; the plan checks each of them (deliveries, capture reads, preflight reads, resyncs).

## Open questions

- Until this feature ships, a deployment like the one in the goal runs without the freeze and with the extension's endpoints open on the proxy's public port.
  Should a cluster URL with a path refuse the proxy's start in the meantime, in a release of its own, or record it as a known limitation?
  Answered by the plan's `D-67304`.
- The roadmap's order: this feature before or after 016 and 017 of Milestone 2.
  Before them, as accepted with this spec.

## Traceability

| Source | Requirements |
|---|---|
| User input: Keycloak on `/my-keycloak` of a shared ingress, the path passed on, `proxy-headers=xforwarded` | `R-CFG-6717`, `R-PRX-67109` … `R-PRX-67112`, `R-TST-6721`, `R-DOC-6760` |
