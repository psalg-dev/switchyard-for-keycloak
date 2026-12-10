# Sandbox and tests

Status: living; moved from the specs 001, 004, 006, 008, 009, 013, 015, 018, 019, 022, 023, 025 and 67026 (`D-278`).

This is the current contract of the places where people try Switchyard and where its tests run: the developer sandbox and its helper scripts, the container environment that the sandbox and the end-to-end tests share, the rules every test follows, the tests that later features asked for, the Docker Compose example with its smoke test, and the Kubernetes example.
Its code home is `dev/` (the sandbox's scripts and the helper scripts), the module `switchyard-e2e` (the shared environment and `SandboxMain` in `src/main`, the end-to-end tests, the `*IT` classes, in `src/test`), the module `switchyard-e2e-providers`, `examples/compose/` with `examples/smoke-test.sh`, `examples/kubernetes/`, `docs/sandbox.md`, and the developer guide's page [Testing](../../docs/development/testing.md).
It collects the requirements `R-SBX-*`, `R-TST-*`, `R-CMP-*` and `R-K8S-*` of [001](../specs/001-walking-skeleton/spec.md), [004](../specs/004-operating/spec.md), [006](../specs/006-federated-users/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [013](../specs/013-completeness/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [019](../specs/019-queue-complexity/spec.md), [022](../specs/022-cutover-body/spec.md), [023](../specs/023-review-findings/spec.md), [025](../specs/025-proxy-packages/spec.md), [026](../specs/026-durable-replication/spec.md) and [67026](../specs/67026-context-path/spec.md), as they hold now, with the latest restatement of each.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-SBX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

A developer, a presenter or a first-time administrator starts both clusters, the proxy and their tools with one command, logs in with a browser, switches, rolls back and watches the queue, on the same environment that the end-to-end tests verify, so what a person explores is what the tests check.
An administrator who wants to see each piece they configure runs the Compose example with TLS, follows its guide through an upgrade and a rollback, and copies it into their own deployment.
Every requirement has an automated test, against real Keycloak containers, without fixed sleeps, and fast enough to run on every commit; the tests that need more run in the extended profile (`C-15`, `CA-10`).

Personas: the [new contributor](../personas.md#new-contributor) and the [contributor without the history](../personas.md#contributor-without-the-history), who run the sandbox and the tests; the [administrator](../personas.md#administrator-new-to-switchyard) and the [on-call SRE](../personas.md#on-call-sre), who rehearse an upgrade in the sandbox or the Compose example; and the [community evangelist](../personas.md#community-evangelist), who presents from the sandbox.

## Scope

In scope:

- The sandbox: its start, its console, its generated file, its theme, its LDAP directory, its rules file and its settings, and its guide `docs/sandbox.md`.
- The helper scripts in `dev/`, which the Compose example ships too.
- The environment that the sandbox and the end-to-end tests share, and the rules of the tests: the kinds of tests, the shared environment, waiting without fixed sleeps, the extended profile.
- The tests that a feature's spec asked for as requirements of their own (`R-TST-*`).
- The Docker Compose example, its guide and its smoke test.
- The Kubernetes example, its manifests and the smoke test that CI runs against it.

Out of scope:

- The sandbox's debug ports and progress lines, which [CI and release](ci-and-release.md#around-the-release-contributing-and-the-sandbox) holds (`R-SBX-13`, `R-SBX-14`).
- Prometheus and Grafana in the sandbox and the checks of the metrics' names, which [Observability](observability.md#around-the-metrics-sandbox-tests-and-documentation) holds (`R-SBX-24`, `R-SBX-25`, `R-TST-5`, `R-TST-6`).
- The CI workflows, the jobs that run the tests and the matrix of upgrade paths, which [CI and release](ci-and-release.md) holds; this file holds only what the smoke tests of the examples check and when CI runs them (`R-CMP-4`, `R-K8S-2`).
- The operations guide's Kubernetes notes, which [User docs](docs.md#operations-guide-kubernetes-notes) holds (`R-DOC-28`).
- The local runner `dev/ci.sh`, which the [developer guide](developer-guide.md) holds.
- The end-to-end scenarios of the walking skeleton (`R-E2E-1`, `R-E2E-2`), which stay in [001](../specs/001-walking-skeleton/spec.md#end-to-end-scenario).
- The scenario script for the slides' screenshots and video, which [Slides](slides.md) holds.

## Requirements

### The shared environment

- **R-SBX-1** THE SYSTEM SHALL start the sandbox from the same environment definition (containers, realm, configuration, secret generation, database clone) as the end-to-end tests, shared as code and not copied.
  `R-SBX-17` amends it: on the loopback interface, the logins a person types in the browser have fixed passwords.
  Why: a fourth module, `switchyard-e2e`, holds the shared test environment in `src/main` and the end-to-end and SPI container tests in `src/test`, with the sandbox launcher in its `src/main` too; it is never deployed, so `C-1`'s three production modules stay unchanged (`D-3`).
- **R-SBX-11** THE sandbox and the end-to-end tests SHALL generate the encryption key at runtime, the sandbox in `dev/.generated/` like the shared secret, and give the same key to both clusters (`C-15`).

### The sandbox

- **R-SBX-2** WHEN a developer runs the sandbox start script, THE SYSTEM SHALL build what is needed, start PostgreSQL for `BLUE`, `BLUE` and the proxy in mode `BLUE`, and keep them running in one foreground process until the developer stops it.
- **R-SBX-3** WHEN the sandbox is ready, THE SYSTEM SHALL write the public URL, the management URL, the `BLUE` and `GREEN` admin console URLs, the admin and test user credentials and the shared secret to a git-ignored file under `dev/.generated/`, and print the URLs and the file's path, but no secrets, to the console (`C-11`).
  The admin consoles are reached directly, not through the proxy, so each shows its own cluster; this is the observation exception of `C-14` and may change once the proxy blocks admin APIs (`CA-2`).
  `R-SBX-17` amends it: the file keeps listing all credentials, also the fixed passwords.
- **R-SBX-4** WHEN the developer requests it from the running sandbox, THE SYSTEM SHALL clone the `BLUE` database and start `GREEN` on the clone, so the buffered catch-up of the end-to-end scenario can be observed.
  The console's command for it is `rebuild-green` (`R-SBX-15`).
- **R-SBX-6** WHEN the sandbox process stops, THE SYSTEM SHALL remove every container and network it started.
- **R-SBX-7** THE SYSTEM SHALL serve the sandbox's public URL at a configurable address, `http://localhost:8080` by default, which is also the `--hostname` of both clusters (`A-4`), so a browser on the developer's machine can use it.
- **R-SBX-12** THE sandbox SHALL run the LDAP directory of the end-to-end tests, with the realm `switchyard-ldap` and its user federation without import, and one directory user whose generated password it writes to `dev/.generated/sandbox.env` (`C-15`).
  Why: a developer can try users without import only with an external federation; `sandbox.env` gains `LDAP_URL`, `LDAP_BIND_DN`, `LDAP_BIND_PASSWORD`, `LDAP_USERNAME` and `LDAP_PASSWORD` (`D-121`).
  The directory is the one of `LdapIT` (`D-120`).
  Rejected: the test provider, which has fixed passwords and no password change; no LDAP in the sandbox.
  Revisit: if the sandbox's startup time grows noticeably.
- **R-SBX-15** WHILE the mode is `BLUE`, THE sandbox's command `rebuild-green` SHALL rebuild `GREEN`'s image from the current build of the extension and start `GREEN` again on a fresh clone of `BLUE`'s database, while `BLUE` and the proxy keep running; the first time, it starts `GREEN`.
  Why: an administrator or an on-call SRE trains the upgrade and the rollback several times in a row, and a developer tries a changed extension, without restarting `BLUE`, its sessions and the proxy; before, `green` cloned again, but with the image it built at startup.
  Only `GREEN` is rebuilt: Keycloak migrates a database only forward, so `BLUE`'s older version cannot start on a clone of `GREEN`'s database.
- **R-SBX-16** THE sandbox's console SHALL stop the sandbox on `stop`, `exit` and `quit`, and list its commands on `help`, an empty line and an unknown command; an empty line SHALL no longer stop it.
  Why: "type `green`" names a colour, not an action, which reads oddly in a demo; `exit` and `quit` are what people type first; and an Enter pressed by accident, for example while presenting, tore down the whole sandbox.
- **R-SBX-17** WHILE the sandbox binds to the loopback interface, its default, THE sandbox SHALL use fixed passwords for every login a person types in the browser, the admin's and those of all users in the realms and in LDAP, and list them in the sandbox guide; it SHALL keep generating the shared secret, the client secret, the database and LDAP bind passwords and the encryption key, which only scripts and containers read, and generate every password when it binds to another address.
  Why: a presenter and a first-time user can log in without looking up a password, while nothing reachable from the network has a known password; the end-to-end tests keep generating all secrets.
  The fixed passwords are `admin` and `password`, which presenters type without looking them up (`D-163`).
  It amends `R-SBX-1` and `R-SBX-3`, which share the secret generation with the end-to-end tests and write all credentials to `sandbox.env`, which keeps listing them.
  Rejected: fixed passwords everywhere (a sandbox on a shared network with known admin passwords); an option to set them (one more thing to know before the first login); a generated password per run (`D-163`).
  Revisit: if such a sandbox becomes reachable from elsewhere (`D-163`).
- **R-SBX-18** THE sandbox's theme SHALL show the serving cluster's Keycloak version next to its colour.
  The Compose example's theme shows only the colour: it would need a build step to put the version into the logo, and the example stays as plain as possible.
- **R-SBX-22** THE sandbox SHALL give the proxy a rules file at `dev/.generated/rules/switchyard-rules.yaml`, its directory mounted into the proxy's container, and SHALL write it from a commented example with no active rules when it is missing, so a contributor edits it in place and the edits survive a restart of the sandbox.
- **R-SBX-26** THE sandbox SHALL start the proxy with a small `switchyard.queue.memory-size`, such as `256K`, which a few dozen logins fill, so a demo shows the spill and its catch-up on the dashboard within minutes while the unserved cluster is stopped, and SHALL print the limit with the other components' settings (user input).
- `R-SBX-13`, `R-SBX-14`: the debug ports and the progress lines live in [CI and release](ci-and-release.md#around-the-release-contributing-and-the-sandbox).
- `R-SBX-24`, `R-SBX-25`: Prometheus, Grafana and their smoke test live in [Observability](observability.md#around-the-metrics-sandbox-tests-and-documentation).

### Helper scripts

- **R-SBX-5** THE SYSTEM SHALL provide scripts under `dev/` that start the sandbox and, using `curl` and the generated file, show the proxy status and request a cutover mode.
- **R-SBX-10** (restated, 009) THE SYSTEM SHALL provide scripts under `dev/` that, like those of `R-SBX-5`, put Switchyard to sleep, wake it, purge the queue of a named cluster and run the preflight check (`R-PRE-1`) through the proxy, and print the proxy's answer.
- **R-SBX-19** THE helper scripts SHALL print the `curl` request they send before sending it, with the secret shown as `$SWITCHYARD_SECRET`, so an operator learns the request and can copy it into a runbook; they SHALL take a certificate authority file for a private one, as curl's `--cacert` does; and `dev/status.sh` SHALL print the status JSON indented when `jq` is installed, which no script requires (`D-164`).
  Why: the quick start should need nothing beyond Docker Compose, `curl` and Bash, so `jq` is optional and only formats the status (`D-164`).
  Rejected: requiring `jq`; raw JSON only.
  Revisit: if a script needs to read the status.
- **R-SBX-20** (withdrawn): no helper script waits for the drain, since the proxy refuses a switch to a cluster with pending batches, and [009](../specs/009-hardening/spec.md) ends the drain on its own after a drain time (`D-164`).
- **R-SBX-23** THE SYSTEM SHALL provide `dev/reload-rules.sh`, which calls the proxy's reload of the rules file (`R-CFG-13`) like the scripts of `R-SBX-10` and prints the rule and the error when the proxy refuses the file; THE sandbox guide SHALL name the file and the script.
- **R-SBX-27** `dev/cutover.sh` SHALL send the body, and print it with the request as it does today.
- **R-SBX-28** THE SYSTEM SHALL provide `dev/route.sh <direct|proxy>`, which chooses the route through the proxy (`R-PRX-110`), and `dev/outbox.sh <cluster> list|requeue|remove [id]`, which calls the administrator's calls of `R-APL-33` on `BLUE` or `GREEN` with the sandbox's admin login, both printing their requests as `R-SBX-19` says; THE sandbox guide SHALL name both scripts and walk through when to use them: a dead letter that the administrator requeues or removes before a cutover that `OUTBOX_NOT_EMPTY` refuses, and a choice of the direct route and its handover in a drain (user input).

### The sandbox guide

- **R-SBX-8** THE SYSTEM SHALL provide `docs/sandbox.md` with prerequisites (a JDK and a Docker or Podman socket; the Maven wrapper provides Maven), how to start and stop the sandbox, and a walkthrough that follows the end-to-end scenario by hand.
- **R-SBX-21** THE sandbox guide SHALL list all the images the sandbox pulls or builds, with a rough first-run time; the tools the LDAP walkthrough needs, `ldapsearch` and an authenticator app; `SANDBOX_ENV_FILE`, which points the helper scripts at another environment; `dev/capture.sh`; that a killed sandbox leaves `dev/.generated/sandbox.env` behind; and that a browser keeps a login to only one admin console at a time, so the second console opens in a private window.
  Why the private window: both consoles log in through the master realm's frontend URL, which is `--hostname`, the proxy's URL, and cookies ignore the port, so a login to one console ends the other's; a test with Keycloak 26.8.2 confirmed that a console on its own host name still logs in on the proxy's.
  Rejected: a host name per console with the master realm's frontend URL set per cluster, which separates the logins, but gives the clusters different issuers for the master realm, which no Switchyard deployment may do.

### The sandbox's own test

- **R-SBX-9** THE SYSTEM SHALL let the build run the sandbox without interaction (start, wait until ready, check the generated file and the status endpoint, stop), so a test covers it (`C-15`).

### Tests

The constitution's rules apply to every test (`C-15`): each requirement has an automated test, the extension is verified against real Keycloak containers, the end-to-end suite runs on a private network with secrets generated at runtime, tests wait for observable conditions with bounded timeouts and never on fixed sleeps, and tests that need an environment of their own or many repeated runs belong to the Maven profile `extended` (`CA-10`).

- **R-TST-1** THE end-to-end tests SHALL await replication explicitly outside draining, since the proxy's answer no longer implies it (`R-DLV-8`).
- **R-TST-2** THE end-to-end tests SHALL show that, while Switchyard records, a frozen admin write, a dynamic client registration, a UMA resource write, a SCIM group's rename and an unknown write are refused and reach neither cluster, that an open user write, a SCIM `PATCH` of a group's members and `POST …/authz/protection/permission` pass and the user write and the membership replicate, that a refusal's body holds only the message and the reference of the rule that the log names, and that an operator's rule refuses a custom path with its status and opens another; and that, while Switchyard sleeps, all of them pass and the unknown write is counted and warned about.
- **R-TST-3** A test SHALL classify the write endpoints of each supported Keycloak version, from a list the plan builds from Keycloak's sources, so an endpoint that a new version adds shows up as unknown in the review of `R-DEV-2`'s recipe for a new Keycloak minor release.
  Why: the lists of write endpoints per Keycloak version come from a generator over Keycloak's sources, reviewed by hand, and are checked in as test resources that a test classifies (`D-201`).
  Rejected: listing the routes of a running Keycloak, since Quarkus REST does not list the paths of sub-resource locators.
  Revisit: if Keycloak publishes a complete OpenAPI description of its admin and realm endpoints.
- **R-TST-4** THE end-to-end tests SHALL show, for each type, that a cluster whose `--proxy-headers` matches `switchyard.proxy-headers` sees through the proxy the client's address in its events and the client's host and protocol in its URLs, as it would without the proxy; and, while draining with a backlog for the target, that a device poll and a CIBA poll are held until the record's batch is delivered and then succeed, and that a request to the admin API for a user and a request with a bearer token for a user are held until that user's batch is delivered.
  Why: the `xforwarded` type runs end to end in an environment of its own in the extended profile, with one node without the extension, while the shared environment keeps `forwarded`, and unit tests cover the headers of both types on every build; the test shows how Keycloak reads the proxy's headers, which needs no second cluster, and a second shared environment would double the run time (`D-211`).
  Rejected: switching the shared environment's nodes between the types; unit tests only.
- `R-TST-5`, `R-TST-6`: the checks of the metrics' names live in [Observability](observability.md#around-the-metrics-sandbox-tests-and-documentation).
- **R-TST-7** THE tests SHALL cover the segment files, their encryption and the rules of the queue, of `R-PRX-68` to `R-PRX-86`, without a running proxy, with a `switchyard.queue.memory-size` of a few batches.
- **R-TST-8** ONE end-to-end test in the extended profile SHALL cut the proxy off from the running unserved cluster until its queue spills, write on that cluster past the proxy, check that a cutover into draining is refused with `BACKLOG_SPILLED` while it spills, and check that both clusters converge once it is back.
  `R-TST-15` adds to it.
  Why: `SpillIT` cuts the proxy off from a running `GREEN` with a Toxiproxy relay (`ghcr.io/shopify/toxiproxy`) on `SWITCHYARD_CLUSTERS_GREEN_URL`, instead of pausing `GREEN`'s container, so `GREEN` stays behind its spill and still accepts writes past the proxy and sends its batches; a paused container cannot take the writes, and unpausing it lets the proxy read the spill back within seconds, racing the writes (`D-231`).
  Rejected: reconnecting `GREEN` to the network under another alias, as its database connections and the proxy's cached address would make the test depend on reconnects; a gap between unpausing and catching up, which is racy.
  Revisit: if the proxy gains a way to stop deliveries to one target.
- **R-TST-9** THE tests SHALL include an equivalence test that applies the same random sequence of ingests, logouts, claims, completions, failed attempts, expiries and holds to the store before this change, kept as a reference in the tests only, and to the new one, and requires the same claims in the same order, the same drops, the same ends and the same holds released, so the rules of `D-25`, `R-PRX-24` and `R-PRX-25` stay as they are.
  It has no timing and runs in the regular build, with a fixed seed and a larger number of random sequences in the extended profile.
  `R-TST-16` adds to it.
  Why: the store before the change stays in the test sources as the reference (`D-261`); its rules are those proven by the earlier milestones, and comparing against it checks the indexes against the scans without a second description of the rules.
  Revisit: once the new store has run for a release.
- **R-TST-10** THE tests SHALL include a scaling test, an ordinary unit test and no benchmark harness: it fills a queue with 3,000 and then with 30,000 batches, runs a fixed number of ingests, claims, completions and checks of a hold on each, and fails when an operation's cost per call on the larger queue exceeds a generous multiple of its cost on the smaller one, such as 5, so a scan that grows with n fails and the noise of a machine does not.
  It asserts a ratio and no absolute time, and runs in the regular build if it takes no more than a few seconds, otherwise in the extended profile.
  Why: a scan that grows with n fails and a slow machine does not (`D-262`).
  Rejected: a benchmark harness such as JMH; an absolute time.
- **R-TST-11** The closing step's end-to-end test SHALL hold the late batch's apply and show that the switch waits for it, not only that the session arrives afterwards.
- **R-TST-12** The multi-node race test SHALL fail when a write it races fails, and check that the racing writes set distinct values and the target ends with the value the source committed last.
  Why: the test takes `BLUE`'s database as the oracle for the order of the racing writes: `BLUE` ends with the write that committed last, and `GREEN` must end with the same value (`D-277`); the test cannot see the `seqId`s, as the extension logs none and the extended profile runs without tracing, and a batch that reaches the proxy out of commit order makes `GREEN` differ from `BLUE`, which the check catches as well (user input).
  Rejected: logging the `seqId` of the proxy's answer in the extension's debug line and reading it in the test, as it changes the extension for a test and adds nothing the comparison misses.
- **R-TST-13** An end-to-end test SHALL switch and roll back with refresh token rotation on and no reuse, and check on each cluster that the latest token works and a used token is refused.
- **R-TST-14** The logout race test SHALL check that the competing refresh produced a batch, and accept only the expected refusal of the token.
- **R-TST-15** The spill test SHALL check that each batch applies once and in order per key through the read-back, not only that the clusters converge.
- **R-TST-16** The queue equivalence test SHALL compare holds and their release, with the keys as the proxy builds them, and the hold timeout test SHALL fail when a timed-out waiter is not cancelled.
- **R-TST-17** The stored-event apply test SHALL check the known event right after the mixed batch, before it applies the batch again, and check that the target captures nothing from the apply.
- **R-TST-18** The proxy's `@QuarkusTest` classes whose configuration overrides are the same SHALL share one test profile, so Quarkus starts one application for them; a class keeps a profile of its own only for a setting that no other class shares, or for a state of the application that it cannot reset after its tests.
  Why only profiles whose overrides are the same merge, with the ports of their fake clusters aligned and at most a reset (`D-298`): each profile costs a restart of Quarkus, and profiles with the same settings start the same application; a merge that needs more than ports and a reset changes what a test sets up, which risks its assertions.
  `PreflightTest` also waits until the readiness poll has read its fake clusters' version, which the class before it left otherwise; `MarkerTest` keeps its own profile, as no endpoint resets the desired capture state to unknown.
  Rejected: one profile with the union of the settings, which changes the application that each test runs against; turning profiles into `@QuarkusTestResource`s, which restart Quarkus as well.
  Revisit: when a class's setting becomes the default, or when a merge would need a new reset endpoint.
- **R-TST-19** A check that the proxy or the extension can verify on its own SHALL be tested in that module and not end to end: the refusal of a node of another Switchyard release (`R-STA-10`) is verified by the proxy's `PreflightTest` and by an extension test that the node report carries the version of the extension's build (`R-STA-9`), and `PreflightIT` no longer starts a node with another version.
  Why (`D-299`): the end-to-end case started a node and waited for its report to go, about 21 seconds, to check a chain whose links each module verifies faster; `OperatingIT` still checks that real nodes report the proxy's version (user input).
  Rejected: keeping the case in the extended profile, which leaves the check out of the regular build; keeping it with a shorter refresh interval, which still starts a node.
- **R-TST-20** A test SHALL cause the condition it verifies without work that the assertions do not need: the bounded list of failed spill writes (`R-STA-25`) is filled by small batches whose writes fail, and not by batches larger than the room of a write; a test profile that turns on OpenTelemetry turns off its metric export, which the tests do not read, while Quarkus waits 5 seconds for it on each stop (quarkusio/quarkus#56352).
  Why the store's write hook (`D-300`): it fails a write without building a batch of 16 MB, and the test of a batch too large to write keeps the size.
  Revisit: remove the metric export's override with Quarkus 3.40.2, which has the fix.
- **R-TST-6721** The tests SHALL cover each rule of `R-PRX-67109` with a relative path, including encoded slashes, dot segments and a sibling path such as `/my-keycloak-old`, and an end-to-end test SHALL run both clusters with a relative path through a login, a token refresh, a frozen write refused while recording, a `404` for the extension's endpoints and a cutover with a drain.
  Why the end-to-end test runs in the extended profile, with an environment of its own (`D-67305`): it needs clusters built and started with other options, whose start takes 60 to 90 seconds, depending on the machine, above the runtime budget's room in the default build, while the proxy's `ContextPathTest` covers each rule in the default build.
  `ContextPathIT` builds the images with `--http-relative-path=/my-keycloak`, a build option of Keycloak, and starts the nodes with the proxy's public URL and the path as `--hostname` and `--proxy-headers=xforwarded`, and the proxy with the path in the cluster URLs and `switchyard.proxy-headers=xforwarded`.
  Rejected: running the shared environment on a relative path, as every other end-to-end test would then stop covering Keycloak at `/`, the default.

### Docker Compose example

- **R-CMP-1** THE repository SHALL hold a Docker Compose example of a minimal deployment with TLS: one PostgreSQL server with a database for each cluster, `BLUE` and `GREEN` Keycloak with one node each and the extension, the proxy with TLS on its public port, a realm with one client and one test user, and the minimal theme that shows which cluster serves a page; a script SHALL create the certificates with `openssl` and the generated secrets and key in a git-ignored file.
  It leaves out LDAP, Jaeger and tracing, debug ports, more than one node per cluster, the end-to-end tests' realms and the sandbox's console.
  The images come as in `R-CI-8`; the example takes the proxy image by tag, the released version by default, the extension JAR from a local directory, so it also runs the current build and works while the repository is private, and the Keycloak versions of `BLUE` and `GREEN` and the realm to import from settings, so an operator rehearses with their own versions and realm export.
  `GREEN` gets its database from a one-shot service that dumps `BLUE`'s database and restores it into `GREEN`'s, which is enough for a demo; the guide says that production promotes a read replica instead.
  Why: a new administrator sees in a few files each piece they configure, which the sandbox hides, and can copy it into their own deployment.
  The example lives in `examples/compose/` with its guide next to it, because an administrator copies the directory as a whole (`D-160`); rejected: a guide in `docs/`; revisit if the docs move to Antora.
  It is the first thing to try, from the distribution ZIP of the latest release with the published proxy image, so an evaluator needs neither Git, a JDK nor a build, and runs the extension and the proxy of one release (`D-165`); rejected: the sandbox first, building from a checkout for everyone, a Maven stage in the Compose build; revisit if the ZIP grows too large to download for the example.
  The ZIP's `compose.yaml` names the published proxy image in place of the proxy's build, and the guide's commands name the profile of each service that `docker compose up` does not start, so `podman-compose` runs the example as Docker Compose does; rejected: a second file that the ZIP's `.env` adds through `COMPOSE_FILE` and that removes the build with `!reset`, as `podman-compose` reads neither, and `--profile '*'`, which `podman-compose` ignores; revisit if `podman-compose` supports them.
  A one-shot Compose service in a helper container built from UBI minimal with `openssl` creates the certificates and secrets, and a developer mode builds the JARs on the host with Java, so the quick start needs only Docker or Podman Compose and the helper's purpose is explicit (`D-166`); rejected: `openssl` on the host, the PostgreSQL image's `openssl`, a published tools image, a Maven build in a container; revisit if UBI minimal no longer offers `openssl`.
- **R-CMP-2** THE Compose example's guide SHALL walk through every option of the extension and the proxy that the example sets and say which ones have to match and why, as in `R-DOC-19`, then the shared secret, the encryption key that only the Keycloak nodes hold and that both clusters need, and each URL: the public URL, each cluster's URL for the proxy, and the proxy's URL for the extension.
  For each part, it SHALL say how to verify it before the upgrade, for example with `openssl s_client`, the status JSON, the capture report of each cluster, and a login whose session the other cluster receives.
  It SHALL show where a team adds its own provider JARs to the Keycloak image, next to the extension, and list the errors of a first run with their fix: a wrong shared secret, which answers `401`, an untrusted certificate, which fails the TLS handshake, and a different encryption key, which rejects a batch.
- **R-CMP-3** THE Compose example's guide SHALL walk through an upgrade and a rollback with `curl`, in the order of the checklist of `R-DOC-16`: install asleep, wake, clone, start `GREEN`, drain, switch, roll back, sleep; and show how to rebuild `GREEN` on a fresh clone with `docker compose`, as `R-SBX-15` does in the sandbox.
  Why: an administrator or an on-call SRE trains the commands and their order before the real window.
- **R-CMP-4** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes the Compose example, the smoke test, the helper scripts, the distribution ZIP's module or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL run a smoke test of the Compose example with the images of the current build: start it, log in through the proxy over TLS, switch to `GREEN` through `DRAINING_TO_GREEN`, refresh the token on `GREEN`, and switch back.
  It is the test of TLS on the proxy's public port; the rest of 008 is documentation and needs no test of its own.
  Why: an example that nobody runs breaks unnoticed, and a first-time administrator who copies a broken example loses trust in Switchyard.
  One smoke test in Bash with `curl` and `sed` serves Compose and Kubernetes, because a Job runs it in a minimal image without a JDK (`D-161`); when the CI runs it follows `D-169` in [CI and release](ci-and-release.md#decisions).
  Rejected: reusing the Java login code of the end-to-end tests.
  Revisit: if the script grows past a page.

### Kubernetes example

- **R-K8S-1** THE Kubernetes notes SHALL link to their manifests in `examples/kubernetes/` instead of copying them.
  The example holds the Keycloak Operator, one for both clusters, at the version of `GREEN` (`A-61`), PostgreSQL, `BLUE` and `GREEN` as `Keycloak` custom resources with the extension, the Job that clones `BLUE`'s database for `GREEN`, and the proxy, with its guide `examples/kubernetes/README.md` next to them; the notes themselves are `R-DOC-28` in [User docs](docs.md#operations-guide-kubernetes-notes).
  Why: the manifests are plain YAML with Kustomize, so `kubectl` applies them without another tool (`D-162`).
  Rejected: a Helm chart; revisit when operators ask for one.
- **R-K8S-2** (restated) WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes the manifests, the Compose example's setup, the smoke test or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL apply the manifests of `R-K8S-1` on a single-node minikube with the images of the current build, and run the smoke test of `R-CMP-4` against them as a Job inside the cluster, with the proxy Service's in-cluster DNS name as the public hostname, Keycloak's `--hostname` and the name in the proxy's certificate.
  Restated from 008, which named kind: since 009 the job runs on minikube with the Docker driver, from its release binary pinned by checksum, and loads the images with `minikube image load`, because minikube's hostpath provisioner accepts the `ReadWriteMany` claim of `R-K8S-3` on a single node and kind's does not (`D-170`); a developer runs `examples/kubernetes/ci.sh` on a minikube profile.
  When the CI runs it follows `D-169` in [CI and release](ci-and-release.md#decisions); a change to the pinned tools runs it too.
- **R-K8S-3** THE Kubernetes example SHALL replace the proxy with a rolling update instead of `Recreate`, with a `ReadWriteMany` state volume that both instances mount, and probe the proxy's health endpoints instead of its management port.
  The proxy is a `Deployment` with one replica, `maxSurge: 1` and `maxUnavailable: 0`, a `ReadWriteMany` claim for the state directory, and startup, readiness and liveness probes on `/q/health/started`, `/q/health/ready` and `/q/health/live` of the management port over HTTPS.
  A rolling update replaces the proxy only while Switchyard sleeps (`D-60`, in [State and status](state-and-status.md#decisions)).

### The examples' peers

- **R-SBX-29** THE Compose and Kubernetes examples SHALL configure each cluster's peer URL to reach the other cluster over TLS, while keeping the proxy route as the default until the operator chooses direct routing.
  THE examples' smoke tests SHALL wait for both clusters to report successful peer checks, then choose the direct route and return to the proxy route, verifying that both clusters report each chosen route.
  THE examples' guides SHALL explain the peer URLs and how to choose the direct route, including that the peer is unreachable until the other cluster starts.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.
The test environments and the sandbox wake Switchyard through the proxy right after `BLUE` starts (`D-80`, in [Capture](capture.md#decisions)); the images come through `mirror.gcr.io` (`D-137`, in the [decision log](../decisions.md)).

- `D-10` Tests and sandbox run the proxy as a container on the private network, built with `ImageFromDockerfile` from `switchyard-proxy/target/quarkus-app`; the proxy starts first, so the Keycloak `--hostname` can use its mapped port, while the sandbox binds port 8080 instead (`R-SBX-7`).
  Why: on the private network, Keycloak reaches the proxy and the proxy reaches Keycloak by container name, as in a real deployment; a proxy in the test JVM would need host ports exposed in both directions and would not test the packaged application.
  Revisit: if container image builds make the test cycle too slow.
- `D-11` Tests shift the Keycloak clock with the test framework's time offset provider instead of waiting, which keeps runs fast and makes time gaps explicit; the rest of the framework is not used, because it runs one server or one cluster on one database per test.
  The test containers, never the extension's JAR and never the sandbox, get `org.keycloak.testframework:keycloak-test-framework-remote-providers` of the container's version, as its resources have no authentication and one of them runs code sent by the test.
  Why: a wait makes every run slower and the gap only as large as the wait; expiry tests would wait for minutes; an offset on one cluster also simulates clock skew between the clusters, which `C-6` says must not matter.
  The offset shifts only Keycloak's `Time`, not the database or other processes, it is JVM-wide, and a test must reset it.
  Revisit: if the framework can run two independent servers with their own databases in one test, or if a test needs only one server.
- `D-12` Container tests share one environment per test JVM with one realm and per-test users; only the end-to-end scenario gets a fresh `GREEN`; Keycloak runs from prebuilt images.
  A test that stops or replaces `GREEN` or changes the mode leaves the proxy in mode `BLUE` with both clusters running; tests that shift the clock (`D-11`) reset it afterwards and don't run in parallel with others.
  Why: about 50 seconds of each container test class went to starting the environment and only 3–5 seconds to the tests, so every new class added almost a minute; the shared environment starts once in about 40 seconds.
  Rejected: Testcontainers reuse across runs (doesn't help CI, and custom networks can't be reused); a realm per class (needs the realm on both clusters and buys little over unique users).
  Revisit: if tests start interfering through shared state, or if a test needs a configuration the shared environment can't provide.
- `D-50` The e2e module's profile `extended` runs `MultiNodeIT` and `StatelessIT`, once after the guard's task and once at the end of the milestone (`CA-10`); the default build excludes them, and later tests that need an environment of their own join them.
  Why: each adds several minutes, and few tasks change what they check.
- `D-48` `StatelessIT` runs `GREEN` 26.8.2 with `stateless` and captures there after the switch, with `BLUE` 26.6.4 applying.
  Why: no third Keycloak version, and the fallback apply of `D-40` gets covered; applying into a stateless cluster stays untested.
- `D-49` `FlowsIT` changes a user without an event through a login with a recovery code on `BLUE`, and stalls `GREEN`'s apply with a row lock held from the test.
  Why: login-time credential changes are the security-relevant changes without events, and the tests need neither test-only providers nor an LDAP server; `A-27` is verified in the Keycloak source (withdrawn since, in [Capture](capture.md#assumptions)).
- `D-81` `OperatingIT` runs the 2c scenario in the shared environment and restarts the proxy by copying its state file into a new container on the same host ports.
  Why: the scenario needs a clone and a cutover, which the shared environment has, and the clusters' `--hostname` names the proxy's host port.
  Rejected: an environment of its own; a Docker restart, which may assign new host ports.
  Revisit: if the host-port binding flakes.
- `D-95` `CompletenessIT` runs the 005 scenario in the shared environment with its own users and clients, enables events only on `BLUE`'s test realm, and leaves the proxy in mode `BLUE`.
  Why: the scenario needs a cutover and two clusters, which the shared environment offers.
  Rejected: one class per item.
- `D-118` A module `switchyard-e2e-providers`, compiled against the baseline, adds a test federation provider without import (`switchyard-test-federation`, users from its component config) and a realm resource `switchyard-test` for writes without events and verifiable credentials.
  Why: federated storage does not depend on the provider, so these steps stay independent of LDAP's mappers and edit modes (`D-49`, `D-120`).
  Rejected: the LDAP directory for these steps too; OID4VCI issuance in the test.
  Revisit: if the scenario needs mappers the test provider lacks.
- `D-119` `FederatedUsersIT` runs scenario steps 1–6, 8–11 and the second half of 7 in the shared environment; `VerifiableCredentialsIT` (extended profile, its own environment, both clusters on 26.8.2 with `--features=oid4vc-vci`) runs the first half.
  Why: `BLUE` stays on the baseline for every other test, and an own environment costs about 40 seconds.
  Rejected: restarting `BLUE` on 26.8.2, which migrates its database one way; a test-built batch, which skips capture.
  Revisit: when the baseline reaches 26.7.
- `D-120` `LdapIT` (default build) runs against one OpenLDAP directory that both clusters share, built from a pinned Alpine image with runtime-generated passwords and LDIF, in a realm of its own, `switchyard-ldap` (`realm-ldap.json`, imported by `BLUE`, cloned to `GREEN`), with one component without import (writable) and one with import, verifying `A-48` and `A-51` on both versions; the sandbox runs the same directory (`R-SBX-12`).
  Why: only a real directory shows Keycloak's LDAP provider and import behave with the wrappers; in the realm `switchyard` every unknown-user lookup and admin search would hit the directory.
  Rejected: `osixia/openldap` (unmaintained), Bitnami (no longer free), 389 Directory Server (slower setup), embedded ApacheDS (not shared by containers); components in the realm `switchyard` created by the test.
  Revisit: if the directory's startup shows in the full verify, or a milestone needs Active Directory specifics.
- `D-236` The proxy's tests wait for a condition with Awaitility (`org.awaitility:awaitility`, test scope, the version Quarkus manages, set once in the parent POM) and its default timeout of 10 seconds, not with loops of their own; the end-to-end tests keep their `Await` helper, which the environment's main code uses too.
  Why: many test classes had their own helper with a deadline and a sleep, and more had inline loops, each slightly different, and most of them reported only a timeout; Awaitility names the condition and its last value on a timeout (user decision after the CI failure of `StatusTest`).
  Rejected: a shared helper of our own in each module's tests; keeping the loops.

## Assumptions

- **A-1** The test uses Keycloak 26.6.x as `BLUE` and 26.8.x as `GREEN`, so the versions differ in their minor version and cover the supported range (`C-2`).
  The exact patch versions are pinned in the plan.
- **A-10** Developers who prefer not to use a Java launcher only need Docker or Podman and a JDK, which the build needs anyway; the scripts hide the Maven wrapper invocation.
- **A-62** A review of each page against its persona (`R-DOC-13`) is enough to check the docs; apart from `R-CI-19`, `R-CMP-4` and `R-K8S-2`, the docs have no automated test (`C-15`).
- **A-61** One Keycloak Operator on the CI's single-node cluster can manage `BLUE` and `GREEN` on two Keycloak versions within CI's resources; the plan verifies it, and falls back to one Operator per namespace.
  It holds for the example on the default upgrade path without the fallback (008's task); the single-node cluster is minikube since 009 (`D-170`), not kind as 008 wrote, and needs about 8 GB of memory locally.
  The Keycloak Operator supports one Keycloak version per Operator, so the example's guide advises an Operator per version in production.

## Verification

| Requirements | Verified by |
|---|---|
| `R-SBX-1` … `R-SBX-7`, `R-SBX-9` | `SandboxIT` (start, the generated file, `dev/status.sh`, the issuer on the public URL, the admin console, no secret printed, stop, and the containers, the network and the file gone); `R-SBX-4` through `OperatingIT` (clone and late start) and the walkthrough |
| `R-SBX-8` | review of `docs/sandbox.md` |
| `R-SBX-10` | `SandboxIT` (`dev/wake.sh` answers with the clusters' reports, `dev/purge.sh GREEN` empties `GREEN`'s queue, `dev/preflight.sh` answers with the checks) |
| `R-SBX-11`, `R-SBX-12` | `SandboxIT` (the LDAP entries in `sandbox.env`, a login of the directory user on `BLUE`) |
| `R-SBX-15` … `R-SBX-17` | `SandboxIT`; `rebuild-green` by hand after a change to the extension |
| `R-SBX-18` | the sandbox by hand |
| `R-SBX-19` | ShellCheck; the scripts by hand against the sandbox, once with `SANDBOX_CACERT` against the Compose example |
| `R-SBX-21`, `A-62` | the review of each page against its persona |
| `R-SBX-22`, `R-SBX-23` | `SandboxIT` (the file written once and kept, the reload script answers) |
| `R-SBX-26` | `SandboxIT` |
| `R-SBX-27` | `dev/ci.sh compose`, whose smoke test switches through the scripts, and `dev/ci.sh slides-media`, which switches through `dev/cutover.sh` |
| `R-TST-1` | the full suite green with `SharedEnvironment.awaitDelivered()` before and after `R-DLV-8` changed the answer |
| `R-TST-2` | `FreezeIT` |
| `R-TST-3` | `BuiltInRulesTest` (each line of the lists per version classified as expected, none unknown), `ScimMembersPatchTest` |
| `R-TST-4` | the shared environment's check of a login's address, issuer and redirect URIs; `XForwardedIT` (extended profile); the holds in `FlowsIT` or `DrainingIT` |
| `R-TST-7` | `SegmentFilesTest`, `SpillTest` |
| `R-TST-8` | `SpillIT` (extended profile) |
| `R-TST-9` | `EventStoreEquivalenceTest` |
| `R-TST-10` | `EventStoreScalingTest` |
| `R-TST-11` … `R-TST-17` | the tests themselves: `DrainingIT`, `MultiNodeIT`, `FlowsIT`, `SpillIT` or `SpillTest`, `EventStoreEquivalenceTest` and `RequestHoldTest`, `ApplyIT`; each task showed the test failing against a change that the test is meant to catch, such as removing the fix or the waiter's `cancel` |
| `R-TST-18` | the proxy's 16 test profiles, and its 581 tests passing with the merged profiles in either order of their classes |
| `R-TST-19` | `PreflightTest`, `NodeReporterTest` and `SwitchyardTest`, each shown failing against a temporary version |
| `R-TST-20` | `SpillTest` and `HoldTest` with their assertions unchanged, and their runtime before and after |
| `R-TST-6721` | `KeycloakRootTest`, `ContextPathTest`; `ContextPathIT` (extended profile), run with `./mvnw -B verify -Pextended` on the default upgrade path |
| `R-CMP-1` … `R-CMP-4` | the `compose` job, nightly and on a pull request that changes the example, and the guide's steps by hand |
| `R-K8S-1` … `R-K8S-3`, `A-61` | the `kubernetes` job, nightly and on a pull request that changes the example; review of the notes' links |
| `R-SBX-28` | `dev/ci.sh lint`; the scripts ran against the sandbox once, by hand |
| `R-SBX-29` | `dev/ci.sh compose kubernetes` (including the Kubernetes import job before choosing the direct route) |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the sandbox on the tests' environment (`R-SBX-1` to `R-SBX-9`), with `D-3`, `D-10`, `D-11` and `D-12`.
- [003](../specs/003-multi-node/spec.md) added the extended profile (`D-50`, `CA-10`) and the test environments of `D-48` and `D-49`.
- [004](../specs/004-operating/spec.md) added the scripts to sleep, wake and purge (`R-SBX-10`), with `D-81`; [005](../specs/005-completeness/spec.md) added `D-95`.
- [006](../specs/006-federated-users/spec.md) added the generated encryption key and the LDAP directory (`R-SBX-11`, `R-SBX-12`), with `D-118` to `D-121`.
- [007](../specs/007-release/spec.md) added the debug ports and the progress lines (`R-SBX-13`, `R-SBX-14`), which [CI and release](ci-and-release.md) holds.
- [008](../specs/008-adoption/spec.md) added the Compose example (`R-CMP-1` to `R-CMP-4`), the Kubernetes example (`R-K8S-1`, `R-K8S-2`, `A-61`) and the sandbox's `rebuild-green`, console, passwords, theme, helper scripts and guide (`R-SBX-15` to `R-SBX-21`, withdrawing `R-SBX-20`), with `D-160` to `D-166`.
- [009](../specs/009-hardening/spec.md) added `R-TST-1` and the proxy's rolling update in the Kubernetes example (`R-K8S-3`), moved the example's CI job from kind to minikube (`D-170`), and restated `R-SBX-10` with the preflight check.
- [011](../specs/011-metrics/spec.md) added Prometheus and Grafana and the checks of the metrics' names (`R-SBX-24`, `R-SBX-25`, `R-TST-5`, `R-TST-6`), which [Observability](observability.md) holds.
- [013](../specs/013-completeness/spec.md) added `R-TST-4`, with `D-211`.
- [015](../specs/015-security-gaps/spec.md) added the sandbox's rules file and its reload script (`R-SBX-22`, `R-SBX-23`) and `R-TST-2` and `R-TST-3`, with `D-201`.
- [018](../specs/018-queue-spill/spec.md) added the sandbox's small queue (`R-SBX-26`) and the spill's tests (`R-TST-7`, `R-TST-8`), with `D-231`.
- [019](../specs/019-queue-complexity/spec.md) added the equivalence and the scaling test (`R-TST-9`, `R-TST-10`), with `D-261` and `D-262`.
- [022](../specs/022-cutover-body/spec.md) added the cutover's body in `dev/cutover.sh` (`R-SBX-27`).
- [023](../specs/023-review-findings/spec.md) closed the gaps of seven tests (`R-TST-11` to `R-TST-17`), with `D-277`.
- [025](../specs/025-proxy-packages/spec.md) shortened the tests' runtime (`R-TST-18` to `R-TST-20`), with `D-298` to `D-300`.
- [67026](../specs/67026-context-path/spec.md) added the tests of Keycloak on a relative path (`R-TST-6721`), with `D-67305`, folded in above.
- The proxy's tests moved to Awaitility (`D-236`) after a CI failure of `StatusTest`, on the user's decision.
- [026](../specs/026-durable-replication/spec.md) added `dev/route.sh` and `dev/outbox.sh` with their walkthroughs, and the examples' peers with the route in their smoke test (`R-SBX-28`, `R-SBX-29`).
- [029](../specs/029-node-departure/spec.md) verified the Kubernetes import job and direct-route smoke test with orderly departures (`R-SBX-29`).
