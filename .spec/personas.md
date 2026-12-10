# Personas

The people who meet Switchyard, what they need from it, and where their needs are specified.
Specs, reviews and walkthroughs use these personas to check that a change serves the people it is for.
Many operators use Switchyard for one upgrade only, so every persona counts as a first-time user, except the migration consultant (`D-128`).

## Administrator, new to Switchyard

Runs the organization's Keycloak and plans an upgrade with Switchyard, maybe the only one they run with it.

- Needs: to judge whether Switchyard fits the deployment, install it without downtime, and run one upgrade and, if needed, a rollback, without reading code, tests or specs.
- Reads: `README.md`, `docs/operations.md`, `docs/sandbox.md`.
- Specified in: [008](specs/008-adoption/spec.md), [009](specs/009-hardening/spec.md) (preflight check, actionable status page), [011](specs/011-metrics/spec.md) (queue sizing), [018](specs/018-queue-spill/spec.md) (heap and disk sizing), [015](specs/015-security-gaps/spec.md) (a refused edit in the admin console), [013](specs/013-completeness/spec.md) (adding the proxy in front of running clusters), [022](specs/022-cutover-body/spec.md) (the upgrade's script), [67026](specs/67026-context-path/spec.md) (Keycloak on a context path of a shared ingress).

## On-call SRE

Is on call during the migration window, did not set Switchyard up, and has to decide fast whether to wait, roll back, bypass the proxy or purge a queue.

- Needs: a runbook from symptom to action, status fields with their healthy ranges, log lines that say what to do, and the difference between lost and delayed changes.
- Reads: the status page and the status JSON, the logs, `docs/operations.md`.
- Specified in: [008](specs/008-adoption/spec.md) (runbook, the Compose example to train the commands, rebuilding `GREEN` to train again), [009](specs/009-hardening/spec.md) (logging, actionable status page, forced rollback), [011](specs/011-metrics/spec.md) (metrics and alerts), [015](specs/015-security-gaps/spec.md) (refusals, unknown writes, the rules file, urgent edits), [013](specs/013-completeness/spec.md) (taking the proxy out again), [018](specs/018-queue-spill/spec.md) (the queue while a cluster takes no batches), [022](specs/022-cutover-body/spec.md) (switching by hand), [67026](specs/67026-context-path/spec.md) (health checks and metrics below a context path).

## Security reviewer

Approves Switchyard before it may touch production, since it carries password hashes, credentials and sessions.

- Needs: a threat model that matches the code, secure defaults, guidance for the secret and the key, audit attribution, and a supply chain they can verify.
- Reads: `SECURITY.md`, `docs/threat-model.md`, `docs/operations.md`.
- Specified in: [007](specs/007-release/spec.md) (signing, SBOM, provenance), [008](specs/008-adoption/spec.md) (secret guidance), [009](specs/009-hardening/spec.md) (secret checks, authentication and audit logging), [016](specs/016-login-failures/spec.md) (brute-force detection across a switch), [015](specs/015-security-gaps/spec.md) (the enforced freeze, what a refusal reveals, the rules an operator opened), [67026](specs/67026-context-path/spec.md) (the freeze and the blocked endpoints below a context path).

## Application owner

Owns an application that signs in with this Keycloak and hears that the upgrade happens next week.

- Needs: what the application and its users may notice, what to test, which flows (refresh, offline tokens, logout, SAML) keep working, and what the freeze forbids.
- Reads: [`docs/applications.md`](../docs/applications.md), the page written for them.
- Specified in: [008](specs/008-adoption/spec.md), [012](specs/012-canary/spec.md) (a draft: trying the new version before the switch), [015](specs/015-security-gaps/spec.md) (refused UMA writes), [013](specs/013-completeness/spec.md) (forwarded headers and holds).

## Team with custom extensions

Runs Keycloak with its own providers: user storage, authenticators, required actions, credential types, event listeners, JPA entities.

- Needs: a compatibility statement, which writes Switchyard misses, provider ordering rules, and a way to test their extensions with Switchyard, through the Compose example.
- Reads: `docs/operations.md`, `docs/architecture.md`.
- Specified in: [008](specs/008-adoption/spec.md), [015](specs/015-security-gaps/spec.md) (rules for custom endpoints).

## New contributor

An experienced Java developer, often from the Keycloak community, who wants to fix a bug or add a Keycloak version.

- Needs: a contributing guide for humans, how to build, run one test and debug the extension, when a change needs a spec, and CI on their pull request.
- Reads: `README.md`, a contributing guide, `docs/architecture.md`, `.spec/`.
- Specified in: [007](specs/007-release/spec.md), [014](specs/014-developer-guide/spec.md) (developer guide).

## Contributor without the history

A human who joins the project, or an AI agent in a new session, who continues work that others started and has none of the conversations or decisions behind it in mind.

- Needs: where the code for a concept lives, the steps of a recurring change, how to research Keycloak's internals, the test conventions, the pitfalls already found, the next free IDs, and where the current feature stands.
- Reads: `AGENTS.md`, `CONTRIBUTING.md`, the developer guide, `docs/architecture.md`, `.spec/`.
- Specified in: [014](specs/014-developer-guide/spec.md).

## Keycloak maintainer

Reviews the requests to Keycloak, judges which internals Switchyard depends on, and decides how Keycloak relates to it.

- Needs: one list of the Keycloak internals that Switchyard uses with how each is guarded, follow-ups that read well upstream, and a nightly run against Keycloak's next version.
- Reads: `docs/architecture.md`, `.spec/keycloak-follow-ups.md`.
- Specified in: [007](specs/007-release/spec.md) (nightly run), [008](specs/008-adoption/spec.md) (list of internals), [010](specs/010-public/spec.md) (a draft: follow-ups for upstream readers).
  The maintainers file the follow-ups upstream themselves.

## Community evangelist

Writes posts, gives talks with a live demo and answers "how do I upgrade Keycloak without downtime?" in forums.

- Needs: a stated owner and status, a comparison with the alternatives, a roadmap, a short list of limitations, diagrams for slides, and a demo that works on a stage.
- Reads: `README.md`, `docs/prfaq.md`, `docs/sandbox.md`.
- Specified in: [007](specs/007-release/spec.md) (ownership, feedback channel, changelog), [008](specs/008-adoption/spec.md) (short list of limitations, sandbox passwords and version, logo note), [010](specs/010-public/spec.md) (a draft: demo kit, comparison, roadmap), [020](specs/020-slides/spec.md) (the three decks and the live demo).

## Decision maker

Architects together with a CIO, CTO or VP who approve how the organization upgrades Keycloak; they meet Switchyard in a talk and decide from it.

- Needs: the problem Switchyard solves, how it solves it, whether it applies to their deployment, and the risk and the effort it brings, compared with today's upgrade: a scheduled downtime with its paperwork and announcements, and no fallback other than a restore that loses the data written since the backup.
- Reads: the slides; afterwards maybe `README.md` or `docs/prfaq.md`, but a talk cannot assume they read anything before.
- Specified in: [020](specs/020-slides/spec.md) (the decision makers' deck).

## Conference audience

Keycloak users and developers at a meetup or a conference, a mixed technical audience who has not heard of Switchyard.

- Needs: the idea in a few minutes, a live demo that shows a user staying logged in across the switch and the rollback, and where to start.
- Reads: the slides; afterwards maybe `README.md` and `docs/sandbox.md`, but a talk cannot assume they read anything before.
- Specified in: [020](specs/020-slides/spec.md) (the elevator pitch, the conference talk).

## Migration consultant

Upgrades Keycloak for many customers, one after the other, each with a different deployment: virtual machines or the Keycloak Operator, PostgreSQL, MySQL, Oracle or SQL Server, LDAP or Active Directory, custom extensions; a repeat, expert user.

- Needs: a fast fit check of a customer's setup before installing anything, an estimate of the effort and the window, automation that keeps working across Switchyard releases, evidence for the customer's sign-off, a handover to the customer's team, and which Switchyard version works with which Keycloak versions.
- Reads: `docs/operations.md`, the status JSON, the helper scripts.
- Specified in: [007](specs/007-release/spec.md) (compatibility and support policy, databases), [008](specs/008-adoption/spec.md) (scripts, handover), [010](specs/010-public/spec.md) (a draft: estimates, other moves, platform checklists), [009](specs/009-hardening/spec.md) (machine-readable codes, override, upgrade report, fit check).
