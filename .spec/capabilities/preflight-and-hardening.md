# Preflight and hardening

Status: living; moved from the specs 009, 015, 018 and 023 (`D-278`).

This is the current contract of what Switchyard checks before it is trusted with traffic, and of the log lines that protect it: the preflight check with its verdicts, its codes and the facts that a cluster's database holds, the checks that block a wake or a cutover, the audit lines and the failed authentication, the rate-limited and escaped log lines of refused and unknown writes and of a cluster behind its spill, and the SAML coverage of the hardening.
Its code home is the proxy's `Preflight` (the checks and their codes), `NodeReports` (the per-node facts), `ManagementRoutes` (the refusals that the blocking checks cause and the audit lines), `RateLimitedLog`, `BearerCaller`, `WriteGate` and `WriteStats` (the lines about refused and unknown writes) and `InMemoryEventStore` (the lines of a cluster behind its spill) in `switchyard-proxy`; the extension's preflight endpoint in `ApplyResource`, with `DatabaseFactsReader`, its line about a failed authentication and `RateLimit` in `switchyard-spi`; and `DatabaseFacts`, `NodeReport` and `LogValues` in `switchyard-common` ([code map](../../docs/development/code-map.md)).
The [threat model](../../docs/threat-model.md) holds the threats these requirements mitigate, chiefly `TM-7` (abuse of the management interface), `TM-13` (credential material in logs and status), `TM-17` (the status page without credentials) and `TM-22` (what a refused write tells its caller).
It collects the preflight requirements (`R-PRE-*`) and the logging requirements (`R-LOG-*`) of [009](../specs/009-hardening/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [023](../specs/023-review-findings/spec.md), [024](../specs/024-security-review/spec.md) and [026](../specs/026-durable-replication/spec.md), as they hold now, and `R-SML-1` and `R-SML-2` of 009.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRE-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Every operator is a first-time operator, and the upgrade has to work the first time (`C-16`, `D-128`): Switchyard checks the setup before it acts and says what to do next.
It blocks a wake or a cutover only where a switch would lose changes for certain, and warns about everything else with the next step, so the same check serves as a fit check before an operator plans an upgrade.
A security reviewer can approve Switchyard for production: every change of state and every failed authentication is logged with its caller, no caller can flood the log or forge a line, and no line holds a secret or a token.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who runs the preflight check before the first wake; the [on-call SRE](../personas.md#on-call-sre), who reads the refusals and warnings; the [security reviewer](../personas.md#security-reviewer), who checks the audit lines and what a log line can hold; the [team with custom extensions](../personas.md#team-with-custom-extensions), whose providers and endpoints the check names; and the [Keycloak maintainer](../personas.md#keycloak-maintainer), whose internals the check reads per version.

## Scope

In scope: the preflight check, its statuses, codes and next steps, the facts it takes from the per-node reports and from the extension's preflight endpoint, the checks that block a wake or a cutover, the audit lines of the management interface, the lines about a failed authentication and about `http` URLs, the counting, rate limiting and escaping of the lines about refused and unknown writes and their reference, the lines of a cluster behind its spill, and the SAML coverage of the end-to-end tests with the SAML single logout across a switch.

Out of scope:

- The per-node reports themselves and the refusal of a cutover while a node does not record (`R-CAP-11` … `R-CAP-17`), which [Capture](capture.md) holds, as it holds the capture of a session's state without an event (`R-SML-3`).
- The options and their validation, such as the minimum length of the shared secret, the unknown options and the rules file (`R-CFG-9` … `R-CFG-14`), which [Configuration](configuration.md) holds.
- The classification of writes and the freeze that refuses them, with the refusal's body (`R-PRX-53` … `R-PRX-60`), which belong to the [write freeze capability](write-freeze.md) ([015](../specs/015-security-gaps/spec.md#classifying-writes-proxy)).
- The refusal of a mismatched Switchyard version (`R-STA-10`), the status page that requires the secret (`R-STA-12`), the refusals' reasons and codes (`R-STA-14`, `R-STA-15`), the advice that shows the preflight result (`R-STA-11`), the timeline (`R-STA-16`, `R-STA-17`, `R-STA-21`, `R-STA-22`) and the status's counts of refused writes and workflows (`R-STA-18` … `R-STA-20`), which belong to the state and the status ([009](../specs/009-hardening/spec.md#status-proxy), [015](../specs/015-security-gaps/spec.md#logging-and-status-proxy)).
- The lines of a failed or rejected delivery (`R-DLV-15`, `R-DLV-16`) and of the proxy's start and stop (`R-PRX-52`), which belong to the queue and the delivery and to the proxy's lifecycle ([009](../specs/009-hardening/spec.md)).
- The authentication of each endpoint with the shared secret, which each endpoint's requirement states, such as `R-CAP-6`, `R-CAP-15` and `R-PRE-8`, and the metrics, which [Observability](observability.md) holds, including their ban on secrets, tokens and IDs (`R-MET-20`).
- Blocking on a check other than those below, with an override that needs its own authentication and audit, and an option to refuse an untested Keycloak minor release; future ideas.
- Separate secrets between the extension and the proxy and for operators (`D-181`, which [Configuration](configuration.md) holds), and protecting the clear user and session IDs in the proxy's log (`D-179`); future ideas.

## Requirements

### Preflight check (proxy, extension)

- **R-PRE-1** WHEN an operator requests a preflight check through the authenticated management interface, and before every wake and every cutover, THE proxy SHALL run the preflight check against both clusters and report each check with its status, `OK`, `WARN` or `ERROR`, and for each check that is not `OK` the next step; the authenticated status JSON SHALL show the last result with its time.
- **R-PRE-2** (restated, 023) THE preflight check SHALL block only three things, each as `ERROR`: a node whose extension runs a Switchyard version other than the proxy's, which refuses a wake and a cutover (`R-STA-10`), a node that does not record or has not reported while Switchyard records, which refuses a cutover (`R-CAP-11`), and a node whose clock differs from the proxy's by more than the tolerance of `R-PRE-17`, which refuses a wake and a cutover (`D-276`); every other check SHALL block nothing, and the status and the advice show it.
  Why: these make a switch lose changes for certain, while the others can misjudge a deployment, and blocking on them would need an override with its own authentication and audit.
  Disagreement resolved in the capability: 009 named two blocking checks; `D-276` added the clock in 023 and amended `DV-2`.
  It deviates from `C-16`, which asks Switchyard to refuse a wake, drain or switch while any check fails (`DV-2`).
  Since 023, `R-PRE-17` adds a third block, a node whose clock differs from the proxy's, which `DV-2` records (`D-276`).
- **R-PRE-3** (restated, 023) THE preflight check SHALL warn WHEN the encryption key IDs of the nodes differ, WHEN a cluster is not ready, and WHEN `BLUE` and `GREEN` share a member of a reported view, judged by the members and not by the cache clusters' names, which the two often share on purpose; the clock is checked, and blocks, under `R-PRE-17`.
  Why no check of the shared secret or of the trusted forwarded headers: the proxy cannot observe either without a probe of its own; a wrong secret shows as the failed authentication that both sides log (`R-LOG-2`).
  The clock's tolerance and its block are those of `R-PRE-17` since 023.
- **R-PRE-4** WHEN a cluster runs a Keycloak minor release that no Switchyard test covers, THE preflight check SHALL warn, naming the version and the tested minor releases; a patch release of a tested minor release SHALL pass without a warning, and the extension SHALL capture on any version as on a tested one.
  Why: Switchyard supports a minor release with all its patches and brings out no release for each patch, and operators want to try a new minor release before Switchyard tests it.
- **R-PRE-6** WHEN the preflight check runs, THE preflight check SHALL report how the deployment fits Switchyard, each as `WARN` with the limitation or the guide's section: custom providers of the SPIs the extension wraps (the user provider, the federated storage, the event store, the single-use store and the revoked token store), and a wrapper that an option bypasses; user-managed access in use in a realm while `L-26` is open; the workflows of `R-PRE-5`; and a database other than PostgreSQL, on which Switchyard's tests do not run.
  Why: the extension can be installed asleep without any effect on Keycloak, so the same check serves as a fit check before an operator plans an upgrade, and the status page shows it.
- **R-PRE-7** THE preflight check SHALL take each fact that the extension holds itself and that can differ between nodes, such as the Switchyard version, the encryption key ID, the Keycloak version, the dispatch timeout, the loaded providers and the node's clock, from the per-node reports (`R-CAP-12`), and each fact that the cluster's database holds, such as the workflows, user-managed access and the database vendor, from the preflight endpoint.
  Why two sources: the proxy reaches one node per request behind a cluster's load balancer, so an endpoint alone would check a random node, while the reports reach the proxy from every node; facts in the database are the same on every node, and reading them at every report would load the database for nothing.
  Why on request: the preflight check reads the database's facts through one extension endpoint per cluster when it runs, because they are the same on every node and change rarely (`D-172`).
  Rejected: carrying them in every per-node report, which reads every realm's workflows on every node at each interval.
  Revisit: if a fact turns out to differ per node.
- **R-PRE-8** WHEN the extension receives an authenticated `GET` on its preflight endpoint, THE extension SHALL answer with the facts of `R-PRE-7` that its database holds, read-only; IF the request has a missing or wrong secret, THEN it SHALL answer `401` (`C-11`).
- **R-PRE-9** THE preflight check SHALL warn about a cluster whose dispatch timeout does not exceed the proxy's forward timeout, which the closing and entry steps need, naming the setting to raise.
  Why not against the round trips: the proxy cannot measure the way from a node to itself without the clocks' offset in it; the operations guide covers the round trip (`R-DOC-35`).
- **R-PRE-17** WHEN two reports in a row of a node, received at least 5 seconds apart, show that its clock differs from the proxy's by more than 2 seconds, plus half the time the proxy took to receive each, THE proxy SHALL refuse to wake capture and to start a cutover with `409` and the code `CLOCK_DIFFERS`, naming the nodes and their offsets, and the status and its advice SHALL show the nodes; a single such report SHALL only warn; the preflight check SHALL use the same rule (`R-PRE-3`).
  (As restated by 026; the 023 text refused on a single report.)
  Why two reports in a row (`D-307`): a report that waited for a stalled proxy, which the proxy reads only once it runs again, looks like a clock difference until the node's next report, up to a minute; the next report tells a delay from a clock that differs; reports that queued up during a longer stall arrive together, within less than the node's report timeout of 5 seconds, and count as one.
  Rejected: an answer that asks the node to report again, which a node that gave up on the stalled report never reads; a quicker retry of a failed report, which changes the node for a case that is rare outside tests.
  Revisit: if a real clock difference must refuse sooner than one report interval.
  Why: the apply's deadline (`R-DLV-18`) needs the clocks to agree within its margin of 5 seconds; a gate at 2 seconds leaves room for drift between two reports (user input).
  Why it blocks, as a version mismatch does, while the other checks still block nothing (`D-276`, amending `DV-2`): the fence of `D-265` holds only while the clocks agree within its 5 seconds, and a refusal before the migration is cheaper than failed batches during it; 2 seconds leave 3 for drift between two reports, which NTP keeps far below.
  Rejected: marking the node or its cluster not ready, as it would stop the deliveries to a cluster that is otherwise healthy, and the target's `503` already refuses each late batch.
  Revisit: if operators report refusals on clocks that NTP keeps in sync, such as on virtual machines that pause.
- **R-PRE-18** THE preflight check SHALL report whether each cluster writes outbox entries or only logs, by its Keycloak version, and, when the direct route is chosen, the clock difference between the nodes of the two clusters, failing when it exceeds half of the apply window.

### Preflight check: workflows (extension, proxy)

- **R-PRE-5** WHEN the preflight check runs, THE extension SHALL report through its preflight endpoint, per realm, the enabled workflows that could run twice or not at all across a switch (`L-28`), and THE preflight check SHALL warn, naming the realm, the workflow and why: a step whose `after` is a positive duration, a `schedule.after`, which activates the workflow periodically on each cluster, or scheduled steps in `WORKFLOW_STATE`, including the rows of failed steps, which the scheduled task runs again on either cluster.
  A workflow whose steps all run at once after an event runs on the serving cluster only and passes.
  Why only a warning: the operator decides whether to disable a workflow for the window, or to accept a step that runs twice or not at all.
- **R-PRE-10** THE preflight warning about a workflow (`R-PRE-5`) SHALL name, for a delayed step, its position in the workflow, its type, such as `notify-user` or `disable-user`, and its `after`, and for a schedule, the setting `schedule.after` and its value, so the operator can judge what running the step twice or not at all would do; THE extension SHALL report these fields through its preflight endpoint.
- **R-PRE-11** THE next step of the warning SHALL ask the operator to decide whether a step of that type may run twice, or not at all after a switch, and SHALL not suggest disabling the workflow as a remedy, because a disabled workflow still lacks its state on the other cluster after a switch (`L-28`).

### Preflight check: endpoints, user-managed access and SSF (proxy, extension)

- **R-PRE-12** WHEN the preflight check runs and the proxy counted unknown writes since it started, THE preflight check SHALL warn, naming their keys, that Switchyard will refuse them while it records, and that a rule opens or freezes them.
- **R-PRE-13** WHEN the preflight check runs and a node reports a realm resource provider or an admin realm resource provider that Keycloak does not ship, whose provider segment no rule classifies, THE preflight check SHALL warn, naming the provider's ID and the cluster, that Switchyard will refuse its writes while it records, and that a rule opens or freezes them; THE extension SHALL report the IDs of these providers, so the operator learns of a custom endpoint before any request reaches it.
  Why: the operator learns of a custom endpoint before Switchyard wakes, not only from requests while it sleeps (`R-PRE-12`) (user decision).
- **R-PRE-14** WHEN the preflight check runs and a realm has an SSF stream that delivers by poll, THE preflight check SHALL warn, naming the realm and the receiver's client, that the security event tokens pending on the drained-from cluster at a switch never reach the receiver (`L-36`), and the next step SHALL ask the operator to tell the receiver's owner, who decides whether the receiver needs to sync again after the switch.
  Rejected: a warning about pending organization invitations, because a leftover invitation fails on the other cluster without harm and an administrator cannot act on it, and about registered adapter nodes, whose loss is rare and acceptable (user decision).
- **R-PRE-15** THE next step of the warning about user-managed access (`R-PRE-6`) SHALL say that the proxy refuses the writes of `D-185` while Switchyard records and that permission requests made at the token endpoint during the window are lost (`L-26`), instead of asking to keep the window short.

### Preflight check: the spill (proxy)

- **R-PRE-16** WHILE the spill is on, WHEN the proxy runs the preflight check, IF the free space of the spill directory plus the bytes of the spill files in it is below `switchyard.queue.max-size`, or the proxy cannot read the free space, THEN THE preflight check SHALL report `SPILL_SPACE_LOW` as a `WARN` with the free space, the files' bytes and the option's value, and an `OK` entry otherwise, also with the spill off.
  Why: free space changes after the start, when the `WARN` line of `R-PRX-74` has scrolled away; the check runs before a wake and a cutover, the steps after which a cluster spills, and the status page shows it; the files count as space, as the spill reuses what they take (`D-234`).
  Why read at each run (`D-234`): operators see a shrinking disk at the steps where it matters, a wake or a cutover, on the status page, not only in the log at the start.
  Rejected: a gauge of the free space, which an alert would need to know the option for; refusing a wake or a cutover, as other files may share the volume and its space can still free up.

### Audit and authentication (proxy, extension)

- **R-LOG-1** WHEN a cutover, sleep, wake, capture change, purge, clearing of the timeline or clearing of the failed batches succeeds or is refused, THE proxy SHALL log the caller's address with the old and the new state.
  (As restated by 024, which added the clearing of the failed batches, `R-PRX-107`.)
- **R-LOG-2** WHEN a request to the proxy's management interface or to the extension's endpoints fails authentication, THE receiver SHALL log a `WARN` line with the caller's address, at most once per address in an interval that the plan sets.
  The interval is one minute (`D-178`).
- **R-LOG-3** WHEN the extension's proxy URL or the proxy's cluster URLs use `http` rather than `https`, THE component SHALL log a `WARN` line at startup.
- **R-LOG-7** THE extension's line about a request that failed authentication (`R-LOG-2`) SHALL name the endpoint, `apply`, `capture` or `preflight`, not the request's path, which a caller can fill with any decoded character, and SHALL log the caller's address escaped as in `R-LOG-6`, since Keycloak can take it from a `Forwarded` header; THE proxy SHALL log the extension's version in the line about a refused batch, its `Switchyard-Version` header (`R-STA-9`), escaped the same way.
  Why: the extension's line logged its request's decoded path, which a caller on the internal network can fill with a line break, and the proxy's line about a refused batch logs a header; the rest of the log lines hold socket addresses, values parsed into enums, or values from authenticated components (user decision, `CA-24`).

### Refused and unknown writes (proxy)

- **R-LOG-4** THE proxy SHALL count and log unknown writes under the key of their method and provider segment, such as `POST /admin/realms/{realm}/my-extension/…`, not under the full path, so path parameters do not multiply the warnings; it SHALL log a key at most once per interval (`D-178`), with the number of writes since the last line, SHALL warn about a forwarded write only when the cluster did not answer `404` or `405`, so a path that matches no endpoint does not warn, and SHALL keep at most a bounded number of keys, logging one line when it drops one.
  Why 1,000 keys, with a new key beyond them counted under `other` and logged once (`D-196`): the count is bounded in memory while the preflight check keeps every key the operator has not covered yet.
  Rejected: evicting old keys, since the preflight check would forget a key the operator has not covered.
  Revisit: if operators hit the cap with real traffic.
  An unknown write logs at `WARN` and a refused one at `INFO`, as only an unknown write asks the operator for a rule (`D-197`).
- **R-LOG-5** THE proxy SHALL log each refused write at most once per rule or key and interval, with the number of refusals since the last line.
- **R-LOG-8** THE proxy SHALL derive a reference of 8 lowercase hexadecimal digits from the rule's name or the unknown write's key, keyed with a secret that it draws at each start, append it to the refusal's message in parentheses, such as `(reference 3f9a2c1d)`, and name it in each line of `R-LOG-5`, so a caller can quote it to an administrator, who finds the rule in the log, without the caller learning which rule refused the write; THE proxy SHALL also log each refusal at `DEBUG` with its reference, method, path and the caller of `R-LOG-6`, so an operator who needs the exact request turns that level on while investigating.
  Why a reference per rule rather than per refusal: it needs no store of refusals, since the throttled line of the rule names it in each interval, and a line per refusal at `INFO` would let a caller flood the log (`D-205`, with the refusal's body of `R-PRX-59`).
  Why a key drawn at each start: a caller's reference leads to the rule in the log line of that run, and the metrics carry the rule's name or the key, never the reference, so nothing needs a stable reference or a second secret; the optional secret of `D-207` was withdrawn before it was built.
- **R-LOG-6** WHEN a refused write (`R-LOG-5`) or a forwarded unknown write (`R-LOG-4`) that the proxy logs carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL add the `azp` and `sid` claims of its payload to the line, marked as unverified, without verifying the signature, as the hold reads tokens (`R-PRX-20`), each value cut to a bounded length, as one JSON object whose strings escape quotes, backslashes, control characters and every character outside ASCII, so a crafted value can neither forge a log line nor reorder the text a terminal shows, and SHALL log neither the token nor any other claim; the line names the caller of the write that it logs, and the writes it counts since the last line may come from other callers.
  Why: an administrator can hunt down who called the API, the client and the administrator's session, reason about the edit and tell the caller why it was refused or which rule it needs; the proxy holds no realm keys, so the values are marked as unverified, and an encrypted or opaque token adds nothing; anyone can send such a token, so the values are bounded and logged as a JSON object (user decision, `CA-24`).
  Why escaped and not filtered (`D-203`): escaping keeps the value an administrator searches for, such as a client ID that is a URL, while no byte of it can break the line, and tools can parse it.
  Rejected: an allow-list of characters that replaces or drops the others, since the logged value would then match no client.

### A cluster behind its spill (proxy)

- **R-LOG-9** THE proxy SHALL log a `WARN` line, with the source cluster, the batch ID, the realm, the item's user and session ID and the trace ID if the batch carries one, only where a change of a cluster behind its spill is lost or cannot be undone: for each `USER_DELETE` it forwards, always, and for each `SINGLE_USE_PUT` it drops, at most a few lines per minute per source cluster and then one line with the number not logged; a resync that fails logs its resync body (`R-RSY-9`).
  Why: the counter by item type and action (`R-MET-24`), with its alert, shows that the cluster writes, and the stored user and admin events, which reach the serving cluster, show who did what, so the items forwarded, echoed or parked need no line; a delete from a cluster hours behind cannot be undone and may rest on stale state, such as a workflow that deletes users it finds inactive, so the operator sees each one (user input).

### SAML

- **R-SML-1** THE end-to-end tests SHALL cover a SAML client like the OIDC ones: a login on one cluster, the session used across the switch on the other, single logout, and a rollback.
- **R-SML-2** WHEN a SAML single logout spans several applications and the switch happens between its steps, THE chain SHALL complete on either cluster, or the operations guide SHALL name the limitation.
  The plan starts with an investigation of the front-channel chain, whose progress Keycloak keeps in the user session that it removes at the end, and of a back-channel SOAP logout from an application.
  Why the pin (`D-182`): while draining, the proxy pins a SAML `LogoutResponse` to the cluster that started the logout by the `AUTH_SESSION_ID` marker, because Keycloak keeps a front-channel logout's progress only on that cluster; a chain then fails only when it is still open as draining ends, which the operations guide names (`L-34`), and the capture of a session's state without an event narrows that to user sessions kept only in memory (`R-SML-3`, `D-184`).
  Rejected: replicating the user session's logout state, since the progress also lives in an authentication session, which Switchyard does not replicate (`D-133`).
  Revisit: with the replication of authentication sessions.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-178` Rate-limited `WARN` lines log at most one line per key per minute, and the preflight's clock check allowed 5 seconds.
  Why: logs stay readable under a flood, and a clock off by more than a few seconds already shows in tokens' times.
  Rejected: an option per setting, which is more to explain.
  Revisit: if operators ask for other values.
  It shapes `R-LOG-2`, `R-LOG-4`, `R-LOG-5` and the delivery's lines (`R-DLV-15`); the clock's tolerance is 2 seconds since `D-276` (`R-PRE-17`).

## Assumptions

- **A-64** Keycloak's workflows are read through `WorkflowProvider.getWorkflows()`, `Workflow.getSteps()`, `WorkflowStep.getAfter()`, the workflow's configuration and `WorkflowStateProvider.hasScheduledSteps()`, the same in 26.6.4 to 26.8.2; these are Keycloak's private SPI, so the extension's tests cover them on each supported version.

## Verification

| Requirements | Verified by |
|---|---|
| `R-PRE-1` … `R-PRE-4`, `R-PRE-6`, `R-PRE-7`, `R-PRE-9` | `PreflightTest` (each check from reports and facts, statuses, codes, the tested minor releases), `PreflightIT` step 3 |
| `R-PRE-5`, `R-PRE-8`, `A-64` | `PreflightIT` (a workflow with a delayed step, one with `schedule.after`, one that passes; `401` without the secret), on each supported version in the upgrade-path matrix |
| `R-PRE-10` … `R-PRE-15` | `PreflightTest` (each warning and next step), `PreflightIT` (the workflow fields, the providers and an SSF poll receiver from real nodes) |
| `R-PRE-16` | `PreflightTest` (`SPILL_SPACE_LOW`: below, enough, the files counted as space, an unreadable free space, the spill off), `SpillStartTest` |
| `R-PRE-17` | `PreflightTest` (a node 3 seconds off fails the check, one 1 second off passes), `PreflightTest` and `CutoverTest` (the wake and the start of a cutover refused with `CLOCK_DIFFERS`), `AdviceTest` |
| `R-LOG-1` … `R-LOG-3` | `ManagementLogTest`, `FailedClearTest` (the caller's address in the clearing's line), `ApplyIT` (the extension's line for a wrong secret) |
| `R-LOG-4` … `R-LOG-7` | `RateLimitedLogTest`, `WriteGateTest` (no warning after `404` or `405`, the key cap, the caller in the line), `BearerCallerTest`, `LogValuesTest`, `ApplyIT` (the endpoint named, not a path with an encoded line break), `ManagementLogTest` (the version header quoted) |
| `R-LOG-8` | `WriteGateTest` (the same reference for the same rule and another for another rule, the reference in the log line, the line at `DEBUG` per refusal) |
| `R-LOG-9` | `BehindSpillTest` (the log lines), `InMemoryEventStoreTest` (`USER_DELETE` rules) |
| `R-SML-1`, `R-SML-2` | `SamlIT` |
| `R-PRE-17` (026) | `PreflightTest`, `OutboxIT`, `SamlIT` |
| `R-PRE-18` | `PreflightTest` |

## History

- [009](../specs/009-hardening/spec.md) added the preflight check (`R-PRE-1` to `R-PRE-9`), the audit and authentication lines (`R-LOG-1` to `R-LOG-3`) and the SAML coverage (`R-SML-1`, `R-SML-2`), with `D-172`, `D-178`, `D-182` and `DV-2`.
- [015](../specs/015-security-gaps/spec.md) added the workflow fields and the warnings about unknown writes, custom endpoints, SSF streams and user-managed access (`R-PRE-10` to `R-PRE-15`), and the lines about refused and unknown writes (`R-LOG-4` to `R-LOG-8`), with `D-196`, `D-197`, `D-203`, `D-205` and `CA-24`.
- [018](../specs/018-queue-spill/spec.md) added the spill's space check (`R-PRE-16`, `D-234`) and the lines of a cluster behind its spill (`R-LOG-9`).
- [023](../specs/023-review-findings/spec.md) added the clock gate (`R-PRE-17`, `D-276`), amending `DV-2`.
- [024](../specs/024-security-review/spec.md) restated `R-LOG-1` for the clearing of the failed batches.
- [026](../specs/026-durable-replication/spec.md) added the outbox and the clock difference of the direct route to the preflight check (`R-PRE-18`), and restated `R-PRE-17` to count two reports in a row, with `D-307`.
