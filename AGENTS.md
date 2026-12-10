# Agent instructions

Switchyard enables zero-downtime blue-green minor and major upgrades of Keycloak with bidirectional rollback.
Two independent clusters, `BLUE` and `GREEN`, stay synchronized for users and sessions through a Keycloak extension (`switchyard-spi`) and a Quarkus proxy.
The proxy also switches public traffic between them.

This repository is developed spec-driven, following the GitHub Spec Kit flow: constitution → specification → technical plan → tasks → implementation.
The specifications are the source of truth, and the code follows them.

## Read first

- `docs/prfaq.md`: the goal and what success looks like; keep it current when a decision changes the goal, the scope or what users experience.
- `docs/architecture.md`: how Switchyard works inside Keycloak and the proxy, with Keycloak's internals; `docs/operations.md`: what operators set and observe.
- `.spec/constitution.md`: the non-negotiable rules (`C-*`).
- `.spec/specs/NNN-<feature>/`: a feature's `spec.md` (requirements `R-*`, assumptions `A-*`), `plan.md` (decisions `D-*`, the requirement → test mapping) and `tasks.md` (tasks `T-*`).
- `.spec/capabilities/<area>.md`: the living requirements of an area whose features are marked `frozen`; read and change them there, never in a frozen feature (`D-278`).
- `.spec/decisions.md`: the decision log (`D-*`), deviations (`DV-*`) and constitution amendments (`CA-*`), each with why, the alternatives rejected and when to revisit it.
- `.spec/known-limitations.md` (`L-*`), `.spec/keycloak-follow-ups.md` (`KF-*`) and `.spec/personas.md`, which a spec names and a review checks a change against.
- `.spec/roadmap.md`: the milestones and later ideas.
  Don't implement anything from a later milestone while working on an earlier one.
- `docs/development/`: the developer guide, see [the table below](#before-you-change-something).

The `Status:` line at the top of each `spec.md`, `plan.md` and `tasks.md` is the feature's state, and the Handover section at the top of `tasks.md` says what comes next.
`java .github/scripts/CheckIds.java` lists every feature with its states and prints the next free number of each ID prefix.

Look up an ID such as `D-98`, `L-21`, `R-SPI-16`, `TM-5` or `KF-3` by searching for it; read `.spec/decisions.md`, `docs/reference.md` and accepted specs only in the parts a search finds, not whole.

## Before you change something

| Change | Read first |
|---|---|
| Code you have not worked on | [Code map](docs/development/code-map.md) |
| A test, or a change that needs one | [Testing](docs/development/testing.md) |
| Capture, apply or the tests' environment | [Pitfalls](docs/development/pitfalls.md) |
| Anything that depends on Keycloak's internals | [Researching Keycloak's internals](docs/development/keycloak-research.md) |
| A new kind of replicated data | [New item type](docs/development/recipes/new-item-type.md) |
| An endpoint, status code or refusal of the proxy | [New proxy endpoint](docs/development/recipes/new-proxy-endpoint.md) |
| An option | [New option](docs/development/recipes/new-option.md) |
| A Keycloak version added or dropped | [New Keycloak minor](docs/development/recipes/new-keycloak-minor.md) |
| A requirement, decision or other ID | [New requirement](docs/development/recipes/new-requirement.md) |
| A change users or operators notice, or finishing a task or feature | [Keeping the documents current](docs/development/keeping-docs-current.md) |
| A slide deck | [Slides' README](docs/slides/README.md) |

## Ignore

- `attic/` is history only: do not read, search, update or rely on anything in it, and exclude it from greps and reviews, unless the user explicitly asks for a file in it.
  Everything relevant from it has been carried into `.spec/`.

## Rules of engagement

- Follow the phase gates: don't write the plan before the spec is approved, the tasks before the plan is approved, or code before the tasks are approved.
  Stop for review at each gate.
- Work on one task at a time, in task order.
  Don't start a task whose prerequisites are open.
- If code and spec disagree, stop and report it.
  Do not silently change behaviour, and do not edit `.spec/` or tick task boxes unless the task says so.
- Commit regularly and automatically, without waiting to be asked, at each meaningful step: a spec, plan or task list draft or revision, each completed task once its required checks are green, and each fix.
  Keep each commit focused on one logical change with a message that explains why.
  When sub-agents do the work, they prepare the change and report; the coordinator commits.
- Commit locally, but push only after the maintainer agrees to that push; this includes force-pushes, which also rewrite `main` for everyone else.
  A task that needs CI runs on `main`, as the release automation of 007 did, asks for that agreement once for the task.
- Spec work (constitution, spec, plan, tasks, PRFAQ, and reviews of them) may run in the main loop; a sub-agent for spec work uses Opus, currently `claude-opus-5.5`.
  Coding and testing sub-agents always use Sonnet, currently `claude-sonnet-5.5`.
- Tasks that depend on Keycloak internals (SPI, sessions, credentials, transactions) run in the main loop, because most of their time goes to builds and source research, and mistakes show up late.
  Well-specified tasks with fast tests, such as the Quarkus and Vert.x proxy tasks, go to Sonnet sub-agents, in parallel when they do not depend on each other; the coordinator reviews and commits.
- Fold decisions into requirements where possible: a feature's last task moves each decision that shaped one requirement into that requirement in its capability file, as its why and the alternatives rejected, and removes it from the decision log, which keeps only the decisions that span requirements or features ([New requirement](docs/development/recipes/new-requirement.md)).
- Keep the documents current: [Keeping the documents current](docs/development/keeping-docs-current.md) lists what a change and a feature's last task update, such as the release notes, the capability files, the threat model and `docs/feedback.md`.
- Commits are signed off (`git commit -s`).
- The first line of a commit is `NNN T-xxx: what now holds`, for a task of feature NNN; `NNN: ...` for the feature's spec, plan, tasks and fixes outside a task; and a plain sentence without a prefix for work that belongs to no feature.
  It names the result in the present tense, not the activity, and has no Conventional Commits type such as `feat(proxy):`.
- This file is the source of truth for the rules; a stored repository memory that restates a rule goes stale when the rule changes, so the change that changes a rule votes down the memory that states the old one.
- Commits from the last 60 minutes that are not pushed to `main` may be amended, squashed or reworded without asking.
  Squash a commit into an earlier one when it only fixes, rewords or completes that change, so each commit stays one logical change with one reason; keep it separate when it records its own decision or reason.
- Never commit `attic/` additions or IDE files (`.idea/`).
- No secrets, keys or certificates in the repository; the dev environment and tests generate them at runtime (git-ignored `dev/.generated/` or in memory).
- Pull images as [Pitfalls](docs/development/pitfalls.md#docker-hub-limits-pulls) says: Docker Hub images through Google's mirror, never from Docker Hub directly (`D-137`).
- Never use bash `/dev/tcp` sockets (for example `exec 3<>/dev/tcp/host/port`), not in scripts and not in ad hoc probes: endpoint security flags them as a reverse shell and quarantines the machine.
  Use `curl`, or small Java programs run inside containers that have no `curl`.

## Build and verify

- JDK 25 runs the build locally and JDK 21 in CI; all modules compile with `--release 21`: `export JAVA_HOME=$HOME/.jdks/corretto-25.0.4.1`.
- `dev/ci.sh [JOB...]` runs CI's jobs locally through the same scripts, such as `verify`, `upgrade-paths`, `compose`, `kubernetes`, `docs`, `lint` and `dco`; `CONTRIBUTING.md` has the Maven options, the debug ports and the extended tests.
- Report the runtime after each full verify, and raise it with the user when it exceeds the budget in [Testing](docs/development/testing.md#runtime-budget).
- Don't keep working files in `/tmp`; use the git-ignored `dev/.generated/`.

## Style

- Markdown: one sentence per line.
- Write Switchyard with a capital S in prose; identifiers, paths, options and span names keep their case.
- Name it Switchyard for Keycloak where readers first meet it: titles, a document's first mention, the slides' footer and the project's description; plain Switchyard after that (`D-252`).
- The user-facing docs call the provider JAR from `switchyard-spi` the Switchyard extension, or the extension; the specs keep "SPI" for it.
- The operations guide describes what operators set and observe, not internal wiring; Keycloak internals belong in the architecture guide.
- User docs state each limitation in full (what happens, when, what to do), as operators find them only there, but leave out its status (accepted, not planned) and future plans; these stay in `.spec/`.
- User docs follow Plain Language (ISO 24495) and Every Page is Page One (Mark Baker), the PRFAQ Working Backwards and the README the Inverted Pyramid Style (`D-239`).
- Comment only code that needs it.
