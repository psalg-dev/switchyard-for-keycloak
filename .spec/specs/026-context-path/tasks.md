# 026 Keycloak on a context path: tasks

Status: done, awaiting acceptance.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the root and its start check, the rules that guard, the rules that match by pattern, the end-to-end test, the docs and the closing review.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
No task changes the assertion of an existing test; the existing tests run with the root `/` and show that a Keycloak at `/` behaves as before (`R-PRX-110`).
Each task updates the docs that describe what it changes, in the same commit, and a change that operators notice adds its line to the release notes of 0.4.0.
T-289 … T-291 are proxy tasks with fast tests and may go to a Sonnet sub-agent, one after another, as they touch the same classes; T-292 starts Keycloak with other options and runs in the main loop.

## Handover

The spec and the plan are accepted, and the tasks are approved.
The plan's prerequisite, the fix of the absolute-form request target, is merged on `main`.
T-289 is done: `KeycloakRoot` comes from the cluster URLs and stops the start on different or malformed paths, as a run of the proxy with `/auth` and `/my-keycloak` showed; ArC refuses a normal-scoped producer of a record, so the producer is `@Singleton`.
`StatusPageTest` escaped a cluster URL with a query, which `R-CFG-17` now refuses; with the maintainer's agreement, the userinfo carries the characters to escape instead.
The full verify on Windows took 12:40, 7 minutes of it a timeout of `SandboxIT`, which fails on Windows as it runs `dev/status.sh` directly; every other test passed, the proxy's 589 among them; NIO on this machine needs `JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:/tmp`.
T-290 is done: the extension's endpoints, the write freeze and the hold keys read each form below the root; the cases for the extension's paths below the prefix, the frozen write and the unknown write's key failed against the code before the task.
The delivery to the prefixed apply endpoint and the extension's path outside the prefix passed before the task as well, as the deliverer already appends to the cluster URL (`A-84`) and the unprefixed path already answered `404`; they stay as guards against a regression.
`FakeCluster` with a prefix answers nothing outside it, as Keycloak does, and `204` to the apply endpoint, so no batch stays queued for the next test.
The hold reads the forms below the root, but under a prefix only the admin paths and cookies name keys until T-291 matches the token path below the root.
The full verify on Windows without `SandboxIT` took 9:53, every test green.
T-291 is done: the routing by markers, the code's marker removal and the selection of token, logout and SAML requests for holds match the path below the root; the token request whose code loses its marker, the held token request and the flow continuation failed against the code before the task.
The path that reaches the cluster unchanged and the absolute-form write passed before the task as well, as forwarding never changed the path and T-290 already guards the absolute form; they stay as guards against a regression.
In the held token request, `FakeCluster` holds its answer to the apply endpoint, so the proxy's own delivery cannot end the hold before the test checks it.
The full verify on Windows without `SandboxIT` took 9:42, every test green.
T-292 is done: `ContextPathIT` runs both clusters on `/my-keycloak` behind the proxy with `xforwarded` on both sides, on the default upgrade path, and passed twice.
While Switchyard records, it gets a frozen write refused on neither cluster, sees the proxy answer `404` where a node serves the extension's capture endpoint, and logs in across a drain to GREEN: the flow continues on BLUE by its cookie's marker, BLUE redeems the code without its marker, and the refresh during the drain reaches GREEN once the session arrived; after the switch GREEN refreshes the token.
It checks Keycloak's answers to the measured forms on both versions, and that its health check moved under the relative path on the management port.
Keycloak's `--http-relative-path` is a build option, as `kc.sh build --help` of 26.6.4 lists it, so the images take it at `kc.sh build`, not as `KC_HTTP_RELATIVE_PATH` at the start as the plan says; the plan's line needs the maintainer's amendment.
The environment starts in about 61 seconds, above the 40 that `D-305` estimated, and the tests beyond it take 12 seconds, 10 of them the drain; the default build excludes the test, and with the root `/` the environment builds the same images with the same options.
`-Dit.test` overrides the profile's includes and excludes, so the full verifies of T-290 … T-292 ran the extended tests too; the last took 10:49 with every test green.
T-293 is done: the operations guide has a section on Keycloak on a context path under Preconditions, and the sections on blocking the extension's endpoints, the rules file and the metrics name it; the architecture guide, the threat model, the Prometheus example and the release notes follow.
A Keycloak 26.6.4 at `/` with `--hostname=http://localhost:18183/my-keycloak` issued tokens for `…/my-keycloak/realms/master` and ignored an `X-Forwarded-Prefix`, so the guide tells operators whose ingress strips the path to give Keycloak the path in `--hostname`.
`dev/ci.sh docs lint` needs lychee and actionlint, which this Windows machine lacks; markdownlint-cli2, lychee offline with fragments from its container image and `CheckIds.java` passed instead, actionlint was not run, and no workflow changed.
T-294 is done: `R-CFG-17` is folded into the configuration capability with `D-303`, `A-83` and `A-84`; `R-PRX-109` … `R-PRX-111` into routing and cutover with `D-301`, `D-302` and `A-82`; `R-PRX-112` into the write freeze, where `A-68` is marked withdrawn; `R-TST-21` into sandbox and tests with `D-305`; and `R-DOC-60` into the user docs.
`D-304` only scheduled the feature, so the decision log keeps it under Superseded as delivered; no other row of 026 is needed there, and `D-306` was already in the log.
The roadmap lists the feature as done; the PRFAQ's preconditions name the same context path on both clusters, the personas name 026, the code map lists `KeycloakRoot` and `RequestTarget`, and the testing page says that `-Dit.test` replaces the extended profile's includes and excludes.
No limitation is added: an ingress that strips the path in front of a Keycloak with a relative path is an unsupported setup with a documented alternative, not a behaviour of Switchyard.
`dev/ci.sh docs lint` was replaced, as for T-293, by markdownlint-cli2, lychee offline with fragments from its container image and `CheckIds.java`.
The plain `./mvnw -B verify` at the end of the feature took 5:57 on Windows, within the budget, with every test green, `SandboxIT` among them, and without `ContextPathIT`, which the default build excludes.
Next: the maintainer's acceptance.
Open questions for the maintainer, as the implementation differs from the accepted documents:
the plan's `KC_HTTP_RELATIVE_PATH` at the start, where `--http-relative-path` is a build option (T-292); the plan's `@ApplicationScoped` producer with a `StartupEvent` observer, where ArC needs a `@Singleton @Startup` producer for a record (T-289); the spec's and the plan's stripping ingress that already works with `X-Forwarded-Prefix`, where Keycloak with a full `--hostname` ignores the prefix and the guide asks for the path in `--hostname` (T-293); and the plan's 40 seconds for the environment, measured at 61 (T-292).
`R-PRX-112` asks for printed paths below the relative path, while the `DEBUG` line of each refusal (`R-LOG-8`) prints the request's path as it came, with the relative path, so that a user's report matches it; the maintainer decides whether `R-PRX-112` exempts that line.
`R-PRX-62` and `A-71` say the proxy and Quarkus take the first value of `X-Forwarded-Prefix`, while `ForwardedParser` takes the last; this predates 026.

## Tasks

- [x] **T-289 The proxy knows Keycloak's relative path.**
  `common.KeycloakRoot` with `of`, `forms` and `strip`, its producer and the check at start that refuses different or malformed paths in the cluster URLs (`R-CFG-17`, `D-303`); `KeycloakRootTest` as the plan's tests say; the row of `switchyard.clusters.<cluster>.url` in `docs/reference.md`, and the Upgrading line of the release notes.
  No rule uses the root yet.
  May go to a Sonnet sub-agent.
  Done when: `KeycloakRootTest` covers each case of the plan's mapping for `R-CFG-17` and the forms of `R-PRX-109` and `R-PRX-110`, a proxy with different cluster paths refuses to start with both URLs in its message, and the full verify is green.

- [x] **T-290 The rules that guard read the path below the root.**
  `ExtensionPaths`, `WriteGate` and `RequestHold.realmOf` and `adminKeys` take the root and use `root.forms` (`R-PRX-109`, `R-PRX-110`, `R-PRX-112`, `D-301`); `FakeCluster` gets an optional path prefix; `ContextPathTest` with its own profile and the cases for the extension's paths inside and outside the prefix, the frozen write, the unknown write's key and the delivery to the prefixed apply endpoint.
  May go to a Sonnet sub-agent.
  Prerequisites: T-289.
  Done when: each new case is shown failing once against the code before the task, reported and then reverted, no existing assertion changed, and the full verify is green.

- [x] **T-291 The rules that match by pattern read the path below the root.**
  `PublicRoutes` computes `root.strip` of the path once per request and gives it to `Routing`, `TOKEN_PATH`, `HOLD_FORM_PATH` and `LOGOUT_PATH` (`D-302`); `ContextPathTest` adds the token request whose `code` loses its marker while recording, the held token request during a drain, the flow continuation that follows its marker, the path that reaches the fake cluster unchanged (`R-PRX-111`) and the absolute-form write refused while recording.
  May go to a Sonnet sub-agent.
  Prerequisites: T-290, and the fix of the absolute-form request target on `main`.
  Done when: each new case is shown failing once against the code before the task, reported and then reverted, and the full verify is green.

- [x] **T-292 The end-to-end test on a relative path.**
  `SwitchyardEnvironment.startWithProxy` with a relative path, `KeycloakNode.baseUrl()` and `ProxyNode.publicUrl()` with the path, the wait for `/my-keycloak/health/ready`; `ContextPathIT` in the extended profile's includes and the default build's excludes, with the login by authorization code while recording, the refresh, the refused frozen write, the `404` for the extension's endpoints, the cutover with a drain, and the measured forms sent straight to a node (`R-TST-21`, `D-305`).
  Runs in the main loop.
  Prerequisites: T-291.
  Done when: `ContextPathIT` passes with `./mvnw -B verify -Pextended` on the default upgrade path, its runtime beyond the environment's start is reported, and the default build's runtime is unchanged within noise.

- [x] **T-293 The operations guide describes Keycloak on a context path.**
  The section of the plan's documentation under Preconditions, the paths to block under the context path, the rules file without the context path, the health checks and the metrics' scrape path on the management port, the unsupported stripping ingress (`R-DOC-60`); the comment in `examples/metrics/prometheus/prometheus.yaml`, the paragraph in `docs/architecture.md`, the threat model's mitigation of bypassing the proxy, and the Highlights line of the release notes.
  Prerequisites: T-292.
  Done when: `dev/ci.sh docs lint` passes.

- [x] **T-294 Closing review.**
  The living documents against the feature's commits, as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) says; `R-CFG-17`, `R-PRX-109` … `R-PRX-112`, `R-TST-21` and `R-DOC-60` folded into the capability files of their areas, with `D-301` … `D-305` under the requirements they shaped or, if one spans capabilities, in the decision log; `A-68` marked withdrawn in the [write freeze](../../capabilities/write-freeze.md) capability; the roadmap lists the feature as done.
  Prerequisites: T-293.
  Done when: `CheckIds.java` and `dev/ci.sh docs lint` pass, and the spec, plan and tasks are done and awaiting acceptance.
