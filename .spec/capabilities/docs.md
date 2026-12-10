# User docs

Status: living; moved from the specs 002 to 006, 008, 009, 013, 015, 018, 024 and 67026 (`D-278`).

This is the current contract of the user-facing documentation: `README.md`, `SECURITY.md` and the pages in `docs/` that operators, application owners, security reviewers and evaluators read, apart from the spike reports.
It collects the documentation requirements of [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [013](../specs/013-completeness/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [024](../specs/024-security-review/spec.md), [026](../specs/026-durable-replication/spec.md) and [67026](../specs/67026-context-path/spec.md), restated as the docs hold them now.
Those specs stay as they are, with a note that names what moved.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-DOC-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in a comment of the docs still resolves.

## Goal

Each reader finds on one page what their task needs, with its point first and the few concepts that make the steps safe, and looks up every other fact in one reference page.
An operator runs an upgrade from the checklist, an on-call SRE acts from the runbook, an application owner forwards one page to their team, and a security reviewer judges the trust paths from the threat model.
The docs state each limitation in full where operators look for it, and carry no specification IDs in the rendered text.

Personas: all of [personas](../personas.md) apart from the contributors, above all the [administrator](../personas.md#administrator-new-to-switchyard), the [on-call SRE](../personas.md#on-call-sre), the [migration consultant](../personas.md#migration-consultant), the [application owner](../personas.md#application-owner), the [team with custom extensions](../personas.md#team-with-custom-extensions), the [security reviewer](../personas.md#security-reviewer), the [Keycloak maintainer](../personas.md#keycloak-maintainer) and the [decision maker](../personas.md#decision-maker).

## Scope

In scope: the README, `SECURITY.md`, the operations guide, the reference, the architecture guide, the page for application owners, the threat model, the PRFAQ, the feedback page, and what a release's notes say about a change of these requirements.

Out of scope:

- The release notes' process, the pull request and issue templates, `CONTRIBUTING.md`, download and verification, and the supported versions ([CI and release](ci-and-release.md)).
- The docs of the metrics and the tracing ([Observability](observability.md)).
- The Compose and Kubernetes examples and their guides, the sandbox's page ([Sandbox and tests](sandbox-and-tests.md)).
- The developer guide ([Developer guide](developer-guide.md)) and the slides ([Slides](slides.md)).
- The reference page's check against the options in the code (`R-CI-19`).

## Requirements

### All user docs

- **R-DOC-13** THE user docs SHALL be organized around the tasks of each persona in [personas](../personas.md): each page or section SHALL name whom it serves and the task, state its point first, and keep to what that reader needs for the task.
  Each SHALL explain the few concepts that build the right mental model for the task, such as the two clusters with their own databases, recording and sleeping, draining and why it cannot be skipped, the queue and what a failed batch means, and the reasons behind each step, so a reader can handle a case the guide does not list; option tables, internals and edge cases move to the reference page or the architecture guide.
  They SHALL follow Plain Language (ISO 24495) for their wording and Every Page is Page One (Mark Baker) for their pages, in full: each page, or each section that a link or a search leads to, is self-contained, has a specific and limited purpose, conforms to a type specific to its subject, establishes its context, assumes the reader is qualified, stays on one level and links richly; readers navigate bottom-up through hub pages, such as the README, and through links, and reuse is a link, not a copy.
  The PRFAQ follows Amazon's Working Backwards, and the README the Inverted Pyramid Style.
  Why: many readers use Switchyard once and under time pressure, so a guide that gives every detail the same weight hides the steps and the few ideas that make them safe.
  Why the named anchors (`D-239`): they give an author, a reviewer and an AI agent the same picture; the task pages and the one reference page already were Every Page is Page One without its name, operators arrive from a search or a runbook entry, and the docs had no rule for their wording; naming the parts in use keeps the anchor from shrinking to its slogan.
  Long-form texts, such as the PRFAQ and the slides, stay outside Every Page is Page One, as Baker's afterword allows.
  Rejected: Diátaxis, which keeps explanation out of a how-to guide, while this requirement keeps the concepts and reasons a task needs on its page; no named anchors, which leaves each review to rediscover the rules.
  Revisit: with the review of the docs against these anchors ([021](../specs/021-docs-review/spec.md)), and when the docs move to Antora ([010](../specs/010-public/spec.md)).
- **R-DOC-14** (restated) THE docs SHALL hold one reference page, `docs/reference.md`, with every option of the extension and the proxy and its default, the endpoints with their status codes and the reasons for each `409` with its fix, the fields of the status JSON with their healthy range, the codes, the metrics and the log messages that ask for action with the action; the task guides SHALL link to its entries instead of repeating them, and the architecture guide keeps the internals.
  Why: the task guides keep only what a step needs, so a reader who looks up one fact needs a single place that has all of them.
- **R-DOC-15** THE user docs SHALL carry no specification IDs such as `C-*`, `D-*`, `L-*` or `R-*` in the rendered text, and name the rule, decision or limitation in words instead; an ID MAY stay as a hidden HTML comment, such as `<!-- C-14 -->`, next to the statement it traces; the threat model keeps its `TM-*` IDs, which it defines itself.
  Why: a reader of the user docs does not read `.spec/`, so an ID tells them nothing, while a hidden ID keeps the trace from a statement to its spec, and the ID check, which reads the raw Markdown, still reports an ID that no longer exists.

### README

- **R-DOC-32** THE README SHALL say that the Maven group and packages are `org.keycloak.switchyard` because Switchyard is meant to become a Keycloak sub-project, how Switchyard's logo may be used, and how it relates to Keycloak's mark.
  Why (`D-157`): the Maven group and the Java packages stay `org.keycloak.switchyard` also while Switchyard is not part of Keycloak, as a rename after the first release would break the operators' and contributors' references to the artifacts and packages.
  Rejected: a group of its own, such as `io.github.ahus1.switchyard`, until Keycloak adopts it, which needs a second rename then.
  Revisit: if Keycloak decides not to adopt Switchyard.
- **R-DOC-33** THE README SHALL list the five limitations that matter most when judging Switchyard, with a link to the full list in the operations guide.
- **R-DOC-57** (restated, 018) THE README's limitation of one proxy (`L-4`) SHALL stay short and need not mention the spill, because the queue spills to disk only to save memory, a restart still loses it, and so the README's description of what a restart loses holds; THE PRFAQ SHALL answer what happens while the new cluster is built for hours; and the feedback page's question on a lost queue SHALL also ask whether the defaults, `64M` in memory and `2G` in all, fit the time a build of the new cluster takes, and say that the spill is there.
  Why: the spill bridges a build that takes hours, but it is no store; the README's reader needs to know only that a proxy restart loses the queue (user input, 023 review; was: the README says that the queue spills).

### SECURITY.md

- **R-DOC-34** `SECURITY.md` SHALL say which Switchyard releases get security fixes, at first only the latest release, next to the link that reports a vulnerability privately through GitHub's security advisories, the only channel for reports about Switchyard, and says that a vulnerability in Keycloak itself goes to Keycloak's security policy.
  The repository's settings SHALL have private vulnerability reporting on, so the link works.
  Why: GitHub offers it only for public repositories, so it was switched on when the repository went public, on 2026-12-04; until then the link did not work, and `SECURITY.md` named no other channel.

### Operations guide: concepts and preconditions

- **R-DOC-1** (restated, 015) THE SYSTEM SHALL provide `docs/operations.md`, which describes the operational preconditions (`C-14`), the recommendation to keep online sessions in Keycloak's database (the default), so that removals and their resync requests name the session's user (`R-SPI-21`), what happens with refresh token rotation on (`CA-13`), the cutover procedure, the sizing of the queue (`R-DLV-10`), the replicated credential material and the TLS configuration between the components (`CA-7`), the trusted proxy options, how to find failed dispatches in the logs and resync them, and each open [known limitation](../known-limitations.md) that users or operators may notice, in full: what happens, when, whom it affects and what to do, without its status, the plans to remove it or the Keycloak improvements that would, which stay in `.spec/`.
- **R-DOC-16** THE operations guide SHALL hold one checklist through an upgrade, in the order an operator acts, from installing the extension asleep to removing Switchyard, each step with how to check that it worked and a link to its details.
  It SHALL say that every node of a cluster needs the extension before Switchyard wakes, because a node without it does not capture its writes.
- **R-DOC-20** THE operations guide SHALL name as a prerequisite that each cluster's URL, which the proxy calls, is a load balancer that routes only to nodes whose `/health/ready` answers `200`, as Keycloak's own guides set it up; it and its diagrams SHALL show one URL per cluster for the proxy, and name Keycloak's management port only for Keycloak's own probes (`R-DLV-11`).
- **R-DOC-35** THE operations guide SHALL say how to set the extension's dispatch timeout and the proxy's forward timeout when a cluster is far from the proxy, as in a switchover between regions: in modes `BLUE` and `GREEN` the dispatch timeout has to exceed the round trip between a node and the proxy and the wait for the race guard's lock; while draining and in the closing and entry steps, it also has to exceed the forward timeout, for each cluster.
- **R-DOC-51** (restated) THE operations guide SHALL say how to size the queue and the disk for the spill, and where the files go: the sizes per MB of logins, refreshes, logouts and user changes, about 250,000 logins or 500,000 refreshes per GB, so the default `2G` bridges about 2 hours at 10 logins and 100 refreshes per second; that only the unserved cluster spills and `switchyard.queue.max-size` bounds memory and files together, so a volume of that size suffices; and the kind of volume to use; the Kubernetes example SHALL give the spill a volume of its own.
  It no longer adds 128 MiB for two segments and about 2% for the records' headers, as `switchyard.queue.max-size` counts what the files take on disk (`D-233`).
- **R-DOC-52** THE operations guide SHALL say how to size the proxy's heap from about 1.6 times `switchyard.queue.memory-size` per target, for the batches in memory with the objects and indexes that hold them, plus about 40 MB per target for the batches that wait for the writer (`R-PRX-86`), and how to check it with the JVM's metrics.
  (As restated by 024; the 018 text sized the heap from `switchyard.queue.memory-size` alone.)
  Why 1.6 (`D-289`): measured with 20,000 refresh batches each, 1.31 times for batches of 2.5 KB and 1.57 times for 0.8 KB, smaller batches costing more per byte; with the defaults, about 290 MB for both queues.
  The limit keeps counting the batches' JSON, as its size is known at ingestion and spilling, while the heap of the objects is an estimate that changes with the JVM and the batch's shape.
  Rejected: counting an estimate of the heap against the limit, as it changes what operators sized as the queue's limit.
- **R-DOC-6760** THE operations guide SHALL describe Keycloak on a context path: the ingress that passes the path on, with the cluster URLs that carry it and the same path on both clusters, and the ingress that strips it, with `switchyard.proxy-headers=xforwarded`; its section on blocking the extension's endpoints SHALL name the paths under the context path, its section on the rules file SHALL say that rules leave the context path out; it SHALL name the paths that move under the context path on Keycloak's management port, the health checks and the metrics' scrape path; and it SHALL say that an ingress that strips the path in front of a Keycloak with a relative path is not supported, as the proxy does not add the path back.
  The guide has the ingress that strips the path give Keycloak the public URL with the path as `--hostname`, as a Keycloak 26.6.4 at `/` with such a `--hostname` built its URLs from it and ignored `X-Forwarded-Prefix`, while without `--hostname` it builds them from the prefix (`XForwardedIT`); `switchyard.proxy-headers=xforwarded` is needed only when the ingress sends `X-Forwarded-*` headers.
  It says that `--http-relative-path` is a build option, given to `kc.sh build`.

### Operations guide: install and configuration

- **R-DOC-18** (restated) THE operations guide SHALL show a complete set of start options for a Keycloak node with the extension, with `--proxy-headers` as an instruction, and the start options of the proxy, with the shared secret as an environment variable rather than a command-line option, which process listings show, and a command that generates it, as for the encryption key.
- **R-DOC-19** THE operations guide SHALL say which TLS settings have to agree, and why: the certificate of the proxy's public port with the option that sets it, and the `--hostname` of both clusters, so the issuer is the same; the clusters' certificates and the trust store the proxy checks them with, which is JVM-wide with its password in `JAVA_TOOL_OPTIONS`; and the proxy's ingest endpoint that the extension calls.
- **R-DOC-21** (restated) THE install section of the operations guide SHALL hold the rule that blocks the extension's endpoints on the load balancer in front of Keycloak's public port, and say where it introduces the status page that it needs no credentials unless `switchyard.status.require-secret` is set, and that it shows the clusters' internal URLs.
- **R-DOC-4** THE operations guide SHALL state that the proxy blocks the extension's paths on its public port, tell operators who run the extension without the proxy in the traffic path to block the same paths in their own load balancer or reverse proxy, and describe sending a resync to the URL of the cluster that sent the batch on the internal network.
- **R-DOC-24** THE operations guide and the Kubernetes notes SHALL add the extension to a Keycloak image with `ADD --checksum=sha256:<sum> <release URL> /opt/keycloak/providers/`, one pinned line that the build caches.
  Rejected: an extension image built `FROM scratch` for `COPY --from=`, one more image to publish for the same one line, which helps only while the repository is private and with Kubernetes image volumes, which few deployments use yet; the JAR inside the proxy's image, as `COPY --from=` pulls the Java runtime for a small JAR, an image volume mounts the proxy's whole file system into the Keycloak pod, and a reviewer has to explain an unused JAR in the proxy.
  Revisit: when operators ask for image volumes, or the Keycloak Operator supports them.
- **R-DOC-43** THE operations guide SHALL show both types of forwarding headers and say that the type the proxy sends must match Keycloak's `--proxy-headers`; its installation order SHALL restart the nodes for `--proxy-headers` only when the proxy's type differs from the nodes' setting, when the proxy joins the traffic path and when it leaves it again; THE reference SHALL list `switchyard.proxy-headers` in place of `switchyard.trusted-proxy-headers`, and THE release notes of 0.3.0 list the rename under Upgrading.

### Operations guide: the lifecycle of an upgrade

- **R-DOC-3** (restated, 009) THE operations guide SHALL describe installing Switchyard asleep, waking it before an upgrade while only the running cluster exists, waiting until the status shows that every node of the running cluster records (`R-CAP-12`) before cloning that cluster's database, so the new cluster records from its first request and the batches queued since waking bring it up to date, putting Switchyard to sleep after an upgrade, purging the batches queued for a cluster that will not return, keeping the state file on a persistent volume, replacing the proxy while Switchyard sleeps, and enabling tracing in Keycloak and the proxy.
- **R-DOC-37** THE operations guide SHALL tell the operator to clear the timeline before each new migration, after handing the last one's report to the sign-off, and to update the proxy only while Switchyard sleeps and without changing the mode or capture state during the update (`D-60`, `D-130`).
- **R-DOC-53** THE operations guide SHALL say what happens to the writes of the unserved cluster while it is behind its spill: sign-outs, revokes and deletes of users reach the serving cluster at once, other changes once the cluster has caught up, through a resync that the proxy asks for, and changes of single-use records not at all; how to find their cause from the counter and the log; that a change of the same user or session from the serving cluster in the spill wins over it; and that operators pause Keycloak's workflows on that cluster during the window, as a workflow that deletes users it finds inactive on a cluster hours behind deletes them on the serving cluster too (`L-28`).
- **R-DOC-23** THE operations guide SHALL say that the proxy stays in the traffic path after the upgrade until Switchyard is removed, and that the team that operates Keycloak owns it from the handover: its monitoring, its restarts and its removal.
  Why: a migration consultant hands the upgrade over, and an unowned proxy in the traffic path is a risk nobody watches.
- **R-DOC-17** THE operations guide SHALL say how to remove Switchyard for good: let both clusters sleep, then take the extension and its options out of each Keycloak node; a sleeping cluster keeps no capture record in its database (`R-CAP-1`).
  The guide said that a small record of the capture state stays, which the code never did; it now says that a sleeping cluster keeps none.

### Operations guide: replication and the freeze

- **R-DOC-2** (restated, 009) THE operations guide SHALL describe the race guard, the replicated single-use records and their credential material, the batches that are sent unguarded and how to heal them (`R-SPI-29`, `R-SPI-31`, `L-18`), the hold and its options, and the capture through the wrapped user provider and its limits (`L-21`), and link to the architecture guide's routing of protocol steps while draining, which holds the table.
- **R-DOC-5** (restated) THE operations guide SHALL describe that every credential change through Keycloak's user API reaches the other cluster when Keycloak writes it, and that only changes that bypass it need a resync; that a service-account session reaches the other cluster only when its client enables refresh tokens for the client credentials grant, a setting that Keycloak deprecates; that each cluster's stored event history covers the migration window, including the events of the cluster that was not active; how to resync a stored event of a batch that was not delivered; and that events Keycloak does not store, for example event types that the realm does not save, reach only the event listeners of the cluster where they happen.
- **R-DOC-6** THE operations guide SHALL describe that users without import keep their local data across a switch and a rollback, that both clusters must reach the same user federation backend (`A-48`), that user changes reach the other cluster when Keycloak writes them and a lost one heals only through a resync, not with the user's next login (`D-100`), how to generate, configure and rotate the encryption key while Switchyard sleeps with empty queues, and how a key mismatch shows as rejected batches; that verifiable credentials reach only a cluster whose Keycloak version stores them (`L-25`); THE architecture guide SHALL describe the wrappers and the user model proxy; THE threat model SHALL cover the encryption in `TM-1` and `TM-2` and the replicated data of users without import.
- **R-DOC-30** THE operations guide SHALL hold a compatibility section for teams with their own Keycloak extensions: which kinds of extension work, which need testing and which do not; that custom JPA entities and tables are not replicated and belong to the freeze or to the team's own migration; that a cast to a concrete class, such as `(UserAdapter) user` or `(JpaUserProvider) session.users()`, fails, because Switchyard wraps the user provider and its user models in proxies that implement only interfaces; that a custom provider of a type that Switchyard wraps needs an order below 100 and different from the others' order; whether replaced session or single-use object providers work; that event listeners do not see changes Switchyard applies from the other cluster, so audit and provisioning listeners run on the active cluster; and that writes from scheduled tasks and background jobs are captured.
  The section says, in operators' terms, that a replaced single-use object provider works when its order is below 100, and is bypassed with a `WARN` line when selected by option; and that a replaced session provider works when it keeps Keycloak's persistent sessions in the database.
- **R-DOC-39** THE operations guide SHALL describe the freeze as the proxy enforces it: what it refuses and forwards, what an administrator and a resource server see, the unknown writes and how to find them while Switchyard sleeps, the rules file and its reload, and how to make an urgent edit while Switchyard records: the same edit on both clusters directly from the internal network, with explicit values where Keycloak would generate one, such as a client secret.
- **R-DOC-44** THE architecture guide SHALL list the holds with what each request names, including the device and CIBA polls; THE operations guide and the page for application owners SHALL state how device and CIBA polls are held, which removed `L-19`; THE threat model SHALL describe that the headers the proxy sends are trusted by Keycloak from whoever reaches it, and that the IDs the holds read are unverified and only delay a request.
- **R-DOC-60** THE operations guide SHALL describe the outbox, its calls and its dead letters, the routes and their choice, the handover in the drain, the clone step, the dependency on Keycloak's table, and that on Keycloak 26.6 a failed direct send is only logged where the proxy's queue would have kept it; THE architecture guide SHALL describe the outbox relay, the gate of `R-SPI-76` and the fence of the direct route; THE threat model SHALL cover the calls between the clusters.

### Operations guide: Kubernetes notes

- **R-DOC-28** (restated) THE operations guide SHALL hold Kubernetes notes on what is specific to Switchyard, each with a small snippet, and link to the complete manifests of the Kubernetes example (`R-K8S-1` in [Sandbox and tests](sandbox-and-tests.md#kubernetes-example)) instead of copying them: adding the extension to the Keycloak image and its options to the Keycloak custom resource, `GREEN` as a second custom resource on the cloned database and outside `BLUE`'s cache cluster, the Service pointing at the proxy, and the proxy as a single replica while Switchyard records (`D-60`) with its state file on a persistent volume and its spill on a volume of its own.
  The notes SHALL say that a Service balances per connection, and that the proxy's connection lifetime spreads the load again after a node restarts; an operator who wants balancing per request points each cluster's URL at the Ingress or Gateway in front of Keycloak, at the cost of another hop.
  Why: each Kubernetes deployment differs in its Operator or Helm chart, ingress and certificates, so operators adapt the example anyway; the notes cover only what operators cannot know from Keycloak's own docs, and the example that CI applies keeps them from drifting.
  The notes carry no "untested" label, which would make them worthless to a reader.

### Operations guide: runbook

- **R-DOC-25** THE operations guide SHALL hold a runbook: a table from each symptom an on-call SRE sees, in the status JSON, on the status page or in the logs, to its action, such as wait, roll back, purge or resync, with a link to the steps.
- **R-DOC-26** THE runbook SHALL sort the counters of the status JSON into lost unless resynced (`rejected`, `failed`, a batch discarded on shutdown, a guard timeout), delayed (`pending`) and superseded on purpose (`droppedItems`), and say that the proxy's counters and its list of failed batches reset when it restarts, with its queue.
- **R-DOC-27** THE runbook SHALL say that with a full state volume routing keeps working, while cutover and capture changes are refused, and that a Keycloak node that dies between its commit and its dispatch loses that batch without a log line (`L-31`), so the users it changed need a resync.
- **R-DOC-36** THE operations guide SHALL describe the bypass at the load balancer when the proxy fails while Switchyard records and cannot be restarted: send all traffic to the active cluster, which loses the queue toward the other one and the routing of logins in progress, and restart the migration by cloning the active cluster's database again, as for `L-4`.
- **R-DOC-58** THE operations guide SHALL say what to do when the proxy's mode names a cluster that is not the one the users have been working on: do not switch with a cutover, which `R-CAP-11` refuses while a cluster does not record, with or without `force`, because the users would land on a cluster that lacks their changes; restart the proxy without its state file and with `switchyard.initial-mode` set to the cluster that holds the current state, and continue as after a crash of the proxy.
  Why (user decision, 2026-11): a cutover that skipped the recording check would send users to a cluster without their changes, which is what Switchyard exists to prevent (`C-9`); restarting is a deliberate choice that costs the queue, which `L-4` already states.
  Rejected: letting `force` skip the recording refusals, and letting a cutover while Switchyard sleeps change only the mode, because both diverge the clusters.
- **R-DOC-22** THE operations guide SHALL name the log categories to raise when something goes wrong, such as `org.keycloak.switchyard`, for the extension and the proxy.

### Reference

- **R-DOC-40** THE reference SHALL list the codes `STRUCTURAL_FREEZE`, `UMA_FREEZE` and `UNKNOWN_WRITE`, the options of the rules file and the refusal's message, the file's YAML format, the reload's endpoint, the built-in rules by a link to the file `builtin-rules.yaml`, and the timeline's entries for the rules file and for the proxy's starts and stops; the release ZIP SHALL ship `builtin-rules.yaml` at its root, unchanged from the proxy's resource, as the reference for the built-in rules and an example for the operator's own rules, instead of a listing in the reference (user decision).
- **R-DOC-55** THE reference SHALL list `switchyard.queue.memory-size` and `switchyard.queue.spill-directory`, the default `2G` of `switchyard.queue.max-size`, the code `BACKLOG_SPILLED`, the spill's metrics, the counter of items of a cluster behind its spill, the gauge of parked keys, the counter of resyncs, and the extension's endpoint for the proxy's resync.

### Architecture guide

- **R-DOC-31** (restated) THE architecture guide SHALL list the Keycloak internals that Switchyard uses, such as JPA entities and row locks, Infinispan cache classes, `ClearCacheEvent`, reflection on `ParEndpoint` and on JPA entities, `UserStoragePrivateUtil`, `UserSessionManager` and a subclass of `JpaEventStoreProvider`, each with the guard that protects it across Keycloak versions, and the behaviour on the wire that the proxy relies on.
- **R-DOC-41** THE architecture guide SHALL describe where the proxy classifies writes and why it does not wrap Keycloak's providers instead (`D-126`), and THE threat model SHALL describe the freeze's mitigation and the operator's rules as a way to open a frozen or unknown write, and what a refusal tells a caller (`R-PRX-59`).

### Page for application owners

- **R-DOC-29** (restated) THE repository SHALL hold a page for application owners, `docs/applications.md`, linked from the README and the operations guide, that says in the application's terms:
  what an application and its users may notice during an upgrade, including the added latency per request, up to about twice the dispatch timeout plus the hold;
  which flows keep working and what to test;
  whether an application receives its back-channel logout once, twice or never across a switch (`D-23`), and what happens to SAML and front-channel logout;
  how offline tokens and SAML sessions behave across a switch, with their timers;
  that event listeners and webhooks see each event once, on the cluster where it happens;
  what the freeze forbids: rotating client secrets or keys, new redirect URIs, clients or client scopes, dynamic client registration, and admin REST writes other than to users, their memberships and their sessions, and how long a window typically lasts;
  and that applications reach Keycloak only through the proxy during the window, also for back-channel calls.
  Why: an application owner hears of the upgrade from the operator and needs one page to forward, without the operators' details.

### Threat model

- **R-DOC-38** THE threat model SHALL cover, in the same change as each, the extension's preflight endpoint, the proxy's endpoint for the per-node reports, the forced cutover, the option that requires the shared secret for the status (`R-STA-12`), and the user and session IDs in the proxy's log.
- **R-DOC-56** THE threat model SHALL cover the spill files: the bodies stay encrypted end to end (`D-97`), and the clear fields, such as user and session IDs (`D-179`), are encrypted under the proxy's key in memory; the extension's endpoint for the proxy's resync: a caller with the shared secret can make a cluster send the current state of named users and sessions to the proxy, which it can already make it apply (`C-8`), and the bodies stay encrypted end to end; and that a flooded queue fills the spill's disk up to `switchyard.queue.max-size` instead of the heap, and the queue of the serving cluster up to `switchyard.queue.memory-size`.

- **R-DOC-59** THE distribution ZIP's READMEs of the examples SHALL NOT hold what only a checkout can do, such as the developer mode's build with the Maven wrapper: a README marks such a part between the lines `<!-- checkout-only:start -->` and `<!-- checkout-only:end -->`, `StageDist.java` leaves it out of the ZIP, and fails the build when the markers do not pair.
  Why: the ZIP has no wrapper and no sources, so the steps fail there, and a reader who does not know the developer mode takes them for part of the example; one README with marked parts stays one copy, where a second README would drift.
  Rejected: a second README for the ZIP (the copies drift), and moving the part into `docs/development/` with a pointer (the ZIP's pointer becomes a link to GitHub that still puzzles, and a checkout's reader loses the steps beside the example).
  Revisit if the ZIP gets the sources or the wrapper.

### Release notes

- **R-DOC-54** THE release notes of 0.3.0 SHALL say under Highlights that the queue of a cluster which takes no batches for hours, such as a new cluster being built, spills to disk instead of the heap, so it bridges the build without a resync; and under Upgrading that a proxy whose spill directory cannot be written refuses to start, so a deployment with a read-only root filesystem needs a volume for it or an empty `switchyard.queue.spill-directory`, and that `switchyard.queue.max-size` now bounds memory and disk together: an operator who raised it to hold more in memory sets `switchyard.queue.memory-size` instead, as with the spill off only that bounds the queue.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-252` The project is named Switchyard for Keycloak where readers first meet it: the README's and the distribution's titles, the PRFAQ's title and press release, the Maven project's name, the titles and tag messages of the releases, the slides' footer and the repository's description; plain Switchyard after that, and identifiers such as `switchyard-proxy` keep their names.
  Why: other projects use the name, among them JBoss SwitchYard, an integration project from 2011, and NVIDIA's Switchyard from 2026, an LLM traffic router that is also open source and a proxy, so a search for the bare name finds them first; the qualifier says what it is for and can be searched for.
  Rejected: a new name, which would rename modules, options, metrics and the logo for a risk that a qualifier lowers; the bare name everywhere, which leaves the clash.

## Assumptions

- `A-62` ([Sandbox and tests](sandbox-and-tests.md)): a review of each page against its persona is enough to check the docs; apart from `R-CI-19`, `R-CMP-4` and `R-K8S-2`, the docs have no automated test (`C-15`).
- `A-48` ([Apply and resync](apply-and-resync.md)): the ID of a user without import names the same user on both clusters.

## Verification

| Requirements | Verified by |
|---|---|
| `R-DOC-15` | `CheckIds.java`, which fails on an ID outside an HTML comment in `README.md`, `SECURITY.md` or `docs/`, apart from the spike reports and the release notes |
| `R-DOC-14` | `ReferencePageTest` in both modules for the options (`R-CI-19`), `MetricsIT` for the metrics (`R-TST-6`), review for the rest |
| `R-DOC-30` | the findings in the 008 plan's "Custom extensions" |
| `R-DOC-59` | the `compose` job, which fails when the unpacked ZIP's READMEs hold a marker or a "Developer mode" heading |
| every other `R-DOC-*` here | the review of each page against its persona, markdownlint, lychee and `CheckIds` |

## History

- [002](../specs/002-single-upgrade/spec.md) added the operations guide (`R-DOC-1`), which [009](../specs/009-hardening/spec.md) and [015](../specs/015-security-gaps/spec.md) restated: what happens with refresh token rotation on, and each limitation in full without its status.
- [003](../specs/003-multi-node/spec.md) added the race guard, single-use records and the hold to it (`R-DOC-2`), and [009](../specs/009-hardening/spec.md) restated it for the wrapped user provider.
- [004](../specs/004-operating/spec.md) added sleeping and recording and the block of the extension's paths (`R-DOC-3`, `R-DOC-4`), and [009](../specs/009-hardening/spec.md) restated `R-DOC-3` for the node reports.
- [005](../specs/005-completeness/spec.md) added credentials, service accounts and stored events (`R-DOC-5`), and [006](../specs/006-federated-users/spec.md) users without import and the encryption (`R-DOC-6`).
- [008](../specs/008-adoption/spec.md) organized the docs by persona with one reference page (`R-DOC-13` to `R-DOC-34`), with `D-157`.
- [009](../specs/009-hardening/spec.md) added far clusters, the bypass, the timeline and the threat model's new paths (`R-DOC-35` to `R-DOC-38`).
- [013](../specs/013-completeness/spec.md) added the forwarding headers and the holds of polls (`R-DOC-43`, `R-DOC-44`).
- [015](../specs/015-security-gaps/spec.md) added the freeze at the proxy (`R-DOC-39` to `R-DOC-41`).
- [018](../specs/018-queue-spill/spec.md) added the spill (`R-DOC-51` to `R-DOC-57`).
- [020](../specs/020-slides/spec.md) named the docs' semantic anchors (`D-239`) and the project's name (`D-252`).
- The move into this file restated `R-DOC-5`, `R-DOC-14`, `R-DOC-18`, `R-DOC-21`, `R-DOC-28`, `R-DOC-29`, `R-DOC-31` and `R-DOC-51` to what the docs say now, and `R-DOC-2` for the routing table that the architecture guide holds.
  Two disagreements were open and are closed: the README's `L-4` needs no mention of the spill (`R-DOC-57`), and the operations guide now says a sleeping cluster keeps no capture record (`R-DOC-17`).
- [024](../specs/024-security-review/spec.md) restated `R-DOC-52` for the heap of the batches in memory, with `D-289`.
- The ZIP's examples leave out their checkout-only parts, such as the developer mode (`R-DOC-59`).
- [026](../specs/026-durable-replication/spec.md) added the outbox, the routes and their switch to the operations guide, the architecture guide and the threat model (`R-DOC-60`).
- [67026](../specs/67026-context-path/spec.md) added Keycloak on a context path to the operations guide (`R-DOC-6760`).
