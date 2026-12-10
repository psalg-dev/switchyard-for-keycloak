# 67026 Keycloak on a context path: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-67301` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

- The open question on a guard until this feature ships is answered by `D-67304`; the roadmap's order stays as the spec's commit put it, before 016 and 017.
- `A-6782` is verified, see below; its text stays.
- After a review with a second model, the spec names the failed logins by authorization code first, withdraws `A-68` of the write freeze, refuses malformed paths in the cluster URLs (`R-CFG-6717`), and adds the management port's paths and the unsupported stripping ingress to `R-DOC-6760`; this needs the spec's approval again.

## Prerequisite

The proxy reads a request's path from `ProxyRequest.getURI()` (`WriteGate.java:129`, `PublicRoutes.java:163` and `:239`), which keeps an absolute-form target such as `POST http://x/admin/realms/…` whole, while `HttpServerRequest.path()` drops the scheme and authority (vertx-core 4.5.35, `HttpUtils.parsePath`, read from the bytecode); the forms then begin with `http:` and `x`, so such a write passes the freeze, and the request is neither held nor routed by its marker.
Keycloak 26.8.2 serves an absolute-form target (`200` for `GET http://x/my-keycloak/realms/master`).
This holds without a relative path, so it is fixed on its own before this feature's tasks: one helper gives the path of the request target, and both places use it; 67026 builds on that helper.
Not yet reproduced through a running proxy.

## What Keycloak does on a relative path

Measured on 2026-12-08 with `quay.io/keycloak/keycloak:26.6.4` and `26.8.2`, each `start-dev --http-relative-path=/my-keycloak`, with the same answers on both:

| Request | Answer |
|---|---|
| `GET /` and `POST /` | `302` to `/my-keycloak` |
| `/realms/master`, `/admin/`, `/resources/x`, `POST /realms/master/protocol/openid-connect/token` | `404` |
| `/my-keycloak/realms/master` | `200` |
| `/my-keycloak-old/realms/master`, `/MY-KEYCLOAK/realms/master`, `/my-keycloak;x=1/realms/master`, `/my-keycloak%2Frealms/master`, `/my-keycloak/%2e%2e/realms/master` | `404` |
| `/foo/../my-keycloak/realms/master`, `/foo/%2e%2e/my-keycloak/…`, `//my-keycloak/…`, `/my-keycloak//realms/…`, `/my-keycloak/./realms/…`, `/my%2Dkeycloak/realms/…` | `400` |
| `/my-keycloak/realms/master/%73witchyard/x`, `/my-keycloak/realms/master;x/…`, `/my-keycloak/realms//master`, `/my-keycloak/realms/x/../master`, `/my-keycloak/realms/%6daster` (26.8.2) | `400` |
| Management port: `/health/ready`, `/my-keycloak/health/ready`, `/my-keycloak/metrics` with metrics enabled (26.8.2) | `404`, `200`, `200` |

So Keycloak serves nothing outside its relative path but a redirect (`A-6782`), matches the relative path case-sensitively by whole segments, and refuses paths that are not normalized; and its management interface moves under the relative path too, as `--http-management-relative-path` defaults to `--http-relative-path`.
The proxy does not rely on the `400`s: it keeps matching every form of a path (`R-PRX-40`, `D-67301`), so a later version that resolves such paths stays covered.

## Versions

Unchanged; no new dependency.
The wire format and the extension don't change; the extension builds no request paths of Keycloak's.

## switchyard-proxy

- **`common.KeycloakRoot`** (new, `R-CFG-6717`, `D-67303`): a record of the relative path's segments, built once from the two cluster URLs.
  - `KeycloakRoot.of(URI blue, URI green)`: the raw path of each URL without trailing slashes, split into segments; empty means the root; a query, a fragment, or a segment that is empty, a dot segment, percent-encoded or holds a `;` throws `IllegalStateException` naming the URL; different segments throw `switchyard.clusters.blue.url has the path /a and switchyard.clusters.green.url has /b; both clusters must serve Keycloak on the same path`.
  - `forms(String rawPath)`: `KeycloakPath.forms(rawPath)`, and each form that begins with all of the root's segments loses them; any other form stays as it is (`R-PRX-67109`, `R-PRX-67110`).
  - `strip(String rawPath)`: the raw path without the root's raw prefix when the path equals it or continues with `/`, otherwise unchanged; for the regex rules of `D-67302`.
    `strip("/my-keycloak")` is the empty string, which matches no pattern.
  - A CDI producer makes it a `@Singleton` bean with `@Startup`, so ArC builds it at start and a mismatch refuses the start; a record is final, so ArC cannot give it the client proxy of a normal scope such as `@ApplicationScoped`.
- **Rules that read segments** (`D-67301`) take the root and call `root.forms` instead of `KeycloakPath.forms`:
  - `ExtensionPaths.matches(root, rawPath)` (`R-PRX-8`, `R-PRX-39`, `R-PRX-40`);
  - `WriteGate.check`, so the freeze, the rules file and the unknown write's key all see the path below the root (`R-PRX-58`, `R-PRX-67112`);
  - `RequestHold.realmOf(root, path)` and `RequestHold.adminKeys(root, path)` (`R-PRX-19`).
- **Rules that read the raw path by pattern** (`D-67302`): `PublicRoutes` computes `root.strip(pathOf(uri))` once per request and passes it to `Routing.route`, `Routing.isSamlEndpoint` and its own `TOKEN_PATH`, `HOLD_FORM_PATH` and `LOGOUT_PATH`; the patterns don't change.
- **Forwarding** (`R-PRX-67111`): unchanged; `originRequest` takes only the host and port of the cluster URL and keeps the request's path.
  The deliveries, capture reads, preflight reads and resyncs already append their paths to the whole cluster URL (`A-6784`, checked in `Deliverer`, `CaptureMonitor`, `Preflight` and `ParkedKeyResync`), so the cluster's readiness, which comes from the capture read, works on a relative path too.
- **Printed paths** (`R-PRX-67112`): the unknown writes on the status page and in the log come from the forms below the root, and the preflight's custom endpoints are built from resource IDs as `/realms/{realm}/…`, so neither needs more than the change of `WriteGate`.

## Tests

- **Unit**, `common/KeycloakRootTest`: the root from equal paths, a trailing slash and no path; refusal of different paths; `forms` of `/my-keycloak/realms/x`, of the sibling `/my-keycloak-old/realms/x`, of `/foo/../my-keycloak/realms/x`, `/my-keycloak/%2e%2e/realms/x`, `//my-keycloak/realms/x`, `/my-keycloak;p/realms/x`, `/my%2Dkeycloak/realms/x`, and of a path without the root; `strip` of the same.
- **Proxy**, `routing/ContextPathTest`, a `@QuarkusTest` with a profile of its own whose cluster URLs end in `/my-keycloak`, as no other class shares them: `FakeCluster` gets an optional path prefix for its capture and resync endpoints, so readiness and delivery run through the prefix.
  It checks that a token request under the prefix with `code=…~sy-blue` reaches the fake cluster without the marker, while recording; that the public port answers `404` for the extension's paths under the prefix and outside it; that an absolute-form write under the prefix is refused while recording, after the prerequisite; that a frozen write under the prefix is refused while recording and an unknown one keyed without the prefix; that a token request under the prefix is held while a batch for its user is queued, during a drain; that a flow continuation under the prefix follows its marker; that the fake cluster receives the path unchanged; and that a batch is delivered to `/my-keycloak/realms/{realm}/switchyard/apply`.
  The existing tests of `ExtensionPaths`, `WriteGate`, `RequestHold` and `Routing` run with the root `/`, which keeps today's behaviour covered.
- **End to end**, `ContextPathIT` in the extended profile (`R-TST-6721`, `D-67305`): `SwitchyardEnvironment.startWithProxy` gets a relative path; with one, both clusters run on images built with `--http-relative-path=/my-keycloak`, a build option of Keycloak given to `kc.sh build`, and start with `KC_HOSTNAME` = the proxy's public URL plus the path and `KC_PROXY_HEADERS=xforwarded`, the proxy with the cluster URLs plus the path and `SWITCHYARD_PROXY_HEADERS=xforwarded`, as in the maintainer's production, and the wait strategy reads `/my-keycloak/health/ready`.
  `KeycloakNode.baseUrl()` and `ProxyNode.publicUrl()` include the path, so the helpers that append `/realms/…` keep working.
  While Switchyard records, as the markers and their removal run only then, the test logs in by authorization code through the proxy, refreshes a token, gets a frozen admin write refused while recording, gets `404` for `/my-keycloak/realms/master/switchyard/capture` on the proxy's public port, and switches to GREEN with a drain, after which the refreshed token still works.
  It also sends the measured forms straight to a node, without the proxy, and checks Keycloak's answers: `404` or `302` outside the path, `400` for the forms above that are not normalized; a Keycloak minor that starts to serve one of them fails the test, which is the trigger to revisit `D-67301` and `D-67302`.
  The environment starts once; this costs no second start.

## Documentation

- `docs/operations.md` (`R-DOC-6760`): a section "Keycloak on a context path" under Preconditions, with both ingress types: one that passes the path on, with both clusters on the same `--http-relative-path` and the path in both cluster URLs and in `--hostname`, and one that strips it, with `switchyard.proxy-headers=xforwarded` and Keycloak's `--proxy-headers=xforwarded`.
  It says that the management interface moves under the relative path, so probes read `/my-keycloak/health/ready` and Prometheus scrapes `/my-keycloak/metrics`, and that an ingress that strips the path in front of a Keycloak with a relative path is not supported.
- "Metrics" in `docs/operations.md` and a comment in `examples/metrics/prometheus/prometheus.yaml`: the scrape path of Keycloak's metrics under a relative path.
  "Block the extension's endpoints" names the paths under the context path, and "The rules file" says that rules leave the context path out.
- `docs/reference.md`: the row of `switchyard.clusters.<cluster>.url` says that its path is Keycloak's relative path and must be the same for both.
- `docs/architecture.md`: one paragraph in the proxy's routing on how the rules read the path below the relative path, with `D-67301`.
- The release notes of the next release: under Highlights, Keycloak on a context path; under Upgrading, that a proxy whose cluster URLs have different paths no longer starts.
- The threat model: the mitigation of bypassing the proxy names the extension's paths under a context path; no threat changes.

## Decisions

- **D-67301** The rules that guard something, the blocked extension endpoints, the freeze and the hold's keys, remove the relative path from each normalized form of the path, not from the raw path.
  Why: a raw prefix check misses `/foo/../my-keycloak/realms/x/switchyard/apply`, whose raw path does not begin with the prefix but which a Keycloak that resolves dot segments would serve; the proxy already matches every form for this reason (`R-PRX-40`, `D-85`), and Keycloak 26.6 and 26.8 answering `400` to such paths is not a guarantee.
  Alternative: strip the raw prefix once per request and give every rule the rest; rejected for the bypass above.
  Revisit if Keycloak resolves paths in a way `KeycloakPath` does not model.
- **D-67302** The rules that match the raw path by pattern, the routing by markers and the selection of token and logout requests for holds, get the raw path with the raw prefix removed.
  Why: they match only the normalized form today, and Keycloak answers `400` to the others, so the request they would miss reaches nothing; they guard consistency, not access, and the freeze and the extension block stay on `D-67301`.
  Alternative: rewrite them to match segments; rejected as a larger change that brings nothing today.
  Alternative: the proxy answers `400` itself for a path that is not normalized; rejected, as Keycloak's own check also refuses encoded characters such as `%6d` in a realm name, which the proxy would have to reproduce without knowing it fully, and a wrong `400` would break a legitimate admin path.
  Revisit with `D-67301`, or if a hop between the proxy and Keycloak normalizes paths, or Keycloak stops answering `400` to the forms above.
- **D-67303** One bean, `KeycloakRoot`, holds the relative path, derived from the cluster URLs, and the static rules take it as a parameter.
  Why: the URLs already carry the path for the proxy's own calls (`R-CFG-6717`), and a parameter keeps the rules static and testable without a global.
  Alternative: a static field set at start; rejected, as the proxy's tests share one JVM across profiles.
- **D-67304** No interim release that refuses a cluster URL with a path; the feature ships in the next release.
  Why: the feature is small, and a guard would itself need a release; until then, the deployment that needs this does not record yet, and its ingress blocks the extension's endpoints under the context path, `/my-keycloak/realms/*/switchyard` and `/my-keycloak/admin/realms/*/switchyard`, which the operations guide does not name yet.
  Alternative: a patch release whose proxy refuses to start with a path in a cluster URL; the maintainer may choose it at the plan's review.
- **D-67305** The end-to-end test runs in the extended profile, with an environment of its own.
  Why: it needs clusters built and started with other options, which costs 60 to 90 seconds, depending on the machine, above the runtime budget's room in the default build; the proxy's `ContextPathTest` covers each rule in the default build.
  Alternative: run the shared environment on a relative path; rejected, as every other end-to-end test would then stop covering Keycloak at `/`, the default.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-CFG-6717` | `KeycloakRootTest`: equal paths, a trailing slash, no path, several segments, and the refusal of different paths, a query and malformed segments |
| `A-68` (withdrawn) | as `R-PRX-67109` and `R-PRX-67110` |
| `R-PRX-67109` | `KeycloakRootTest` for the forms; `ContextPathTest`: the extension's paths, a frozen write, a held token request and a flow continuation under the prefix; `ContextPathIT` |
| `R-PRX-67110` | `KeycloakRootTest`: a path without the root and the sibling path keep all segments; `ContextPathTest`: the extension's paths without the prefix still answer `404`; the existing tests with the root `/` |
| `R-PRX-67111` | `ContextPathTest`: the fake cluster receives the path unchanged; `ContextPathIT` |
| `R-PRX-67112` | `ContextPathTest`: the unknown write's key on the status page has no prefix |
| `R-TST-6721` | `ContextPathIT`, run with `./mvnw -B verify -Pextended` |
| `R-DOC-6760` | `dev/ci.sh docs` and the feature's last task, which reviews the living documents |

## Risks

- A deployment whose two cluster URLs differ only by a trailing path that Keycloak ignores today, such as `http://kc:8080/` and `http://kc:8080`, must keep starting; `KeycloakRoot` treats both as the root, and `KeycloakRootTest` covers it.
- A deployment that puts a path in a cluster URL for another reason, such as a load balancer that routes by path to a Keycloak at `/`, would break today already, as the proxy forwards public requests without that path; the release notes name it.
