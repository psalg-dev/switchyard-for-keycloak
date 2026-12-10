# CI and release

Status: living; capability file of the living specs (`D-278`).

This is the current contract of how Switchyard is built, tested and released: the CI on `main` and on pull requests, the scheduled runs, the release, the snapshot and the respin, their artifacts, and what contributors find to report and propose a change.
It collects the requirements of [007](../specs/007-release/spec.md) (CI, releases, contributing, the sandbox's debug ports) and the reference page's check of [008](../specs/008-adoption/spec.md) (`R-CI-19`), as they hold now.
The 007 spec is frozen history; 008 keeps requirements of other capabilities and stays as it is, with a note that names what moved.
The code lives in `.github/` (the workflows, the scripts, `supported-versions.json`, the issue and pull request templates, Dependabot), `dev/ci.sh`, which runs CI's jobs locally, the module `switchyard-dist` and the proxy's Dockerfile, `docs/release-notes/` and `CONTRIBUTING.md`.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-CI-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Every commit on `main` is built and tested in CI, and a maintainer releases any commit whose CI passed, without testing it again (`D-134`).
Operators download a released Switchyard extension and proxy, as files or as a container image, and can verify with checksums that the files they run are the ones this repository published.
The first releases go to preview users while the repository is still private; everything here works for a private repository (`D-153`).
Contributors, who mostly contribute to the specifications, know how to report a bug, request a feature or propose a change.

Personas: the [security reviewer](../personas.md#security-reviewer), who checks the supply chain; the [new contributor](../personas.md#new-contributor); the [Keycloak maintainer](../personas.md#keycloak-maintainer), who watches the test against Keycloak's nightly build; the [community evangelist](../personas.md#community-evangelist), for ownership, feedback channels and the changelog; and the [migration consultant](../personas.md#migration-consultant), for compatibility and support.

## Scope

In scope:

- GitHub Actions workflows: CI on `main` and on pull requests, nightly snapshots, weekly runs of the extended tests, a test against Keycloak's nightly build that a maintainer starts, a release workflow and a respin workflow.
- Checks for pull requests that change only the docs and specifications, the sign-off check, the check of the reference page, and the hardening of the workflows.
- The test matrix of supported Keycloak versions.
- The artifacts of a release and of a snapshot, their checksums and their SBOMs.
- A contributing guide, a code of conduct, issue templates and a pull request template, modelled on Keycloak's.
- Debug ports and startup progress in the developer sandbox, so a contributor can explore the extension and the proxy with a debugger.
- The user-facing docs that a release changes: download and verification, supported versions, release notes.

Out of scope:

- Publishing to Maven Central.
- Keycloak 26.4 as a source version, unless the community asks for it.
- Databases other than PostgreSQL in the test matrix, until someone asks for them.
- JDK 25 in CI; it is untested.
- Container images for `ppc64le` and `s390x`, which the hardened base image does not offer (`D-138`).
- A support policy for older Switchyard releases; it is too early for one.
- Build provenance attestations, which GitHub creates in a private repository only with Enterprise Cloud; they wait until the repository is public (`D-152`, [010](../specs/010-public/spec.md)).
- The daily, automatic respin, because a private repository pays for each CI minute (`D-139`, [010](../specs/010-public/spec.md)).
- The smoke tests of the Compose and Kubernetes examples, which CI runs as jobs of its own (`R-CMP-4`, `R-K8S-2` in [Sandbox and tests](sandbox-and-tests.md)).
- The local runner `dev/ci.sh` and the weekly check of the pinned tools, which belong to the developer guide ([014](../specs/014-developer-guide/spec.md)); this file names the jobs they run.

## Terms

- **CI**: the workflow that builds and tests a commit on `main` or a pull request.
- **Green commit**: a commit on `main` whose CI run passed.
- **Snapshot**: a build of the latest green commit, published under the name `nightly`, which the next snapshot replaces.
- **Maintainer**: anyone with write access to the repository, who can start the workflows by hand; no further approval applies.
- **Respin**: a new build of a released version's container image on a newer base image, with the same proxy JAR.

## Requirements

### CI

- **R-CI-1** WHEN a commit is pushed to `main` and changes files other than Markdown files outside the modules, `.spec/` and `docs/`, or a maintainer starts the CI by hand, THE CI SHALL run the full verify (`./mvnw -B verify`) with JDK 21, including the end-to-end tests from Keycloak 26.6 to 26.8 with the rollback.
  Why: a push compares with the head of the newest successful CI run on the branch that is still in the branch's history, so the changes of a failed or cancelled run are tested again until a run passes, a documentation commit after a failed one cannot turn `main` green, and a force-push leaves no base that cannot be compared; a newer push to `main` cancels the older run, as on a pull request, and a run by hand always builds and tests (`D-154`).
  Small documentation commits are frequent and each run takes about ten minutes.
  Rejected: the full pipeline for every push, for its cost; the previous commit as the base, which misses failed and cancelled runs; a tag on the last green commit, as moving it needs a token that can write.
  Revisit: if a documentation change can break the build.
- **R-CI-2** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes `.github/supported-versions.json` or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL also run the end-to-end tests, with the rollback, for each other supported upgrade path as a test matrix: from Keycloak 26.6 to 26.7, from 26.7 to 26.8, and from the oldest supported 26.8 patch release to the latest (`C-2`).
  Why: a test that needs a Keycloak feature newer than a matrix path offers is skipped on that path with an assumption that names the version, and the default run from 26.6.4 to 26.8.2 skips none, because the default run covers the feature, and a failure on an older path says nothing about Switchyard (`D-141`).
  Rejected: a separate test set per path, hard to keep in step.
  Revisit: if the skips grow beyond a few tests.
- **R-CI-3** WHEN a pull request is opened or updated and changes files other than Markdown files outside the modules, `.spec/` and `docs/`, THE CI SHALL run as for a commit on `main`; otherwise it SHALL not run.
  Why: the path filter is a script on `git diff`, because each third-party action is a supply-chain risk (`R-CI-16`, `D-146`).
  Rejected: `dorny/paths-filter`.
  Revisit: if the filter grows complex.
- **R-CI-4** THE CI SHALL run the end-to-end tests against PostgreSQL only.
- **R-CI-5** THE build SHALL take each Keycloak version of the matrix from version properties, so a matrix job sets them on the command line, and the full verify on a developer's machine keeps testing from 26.6 to 26.8 only.
  Why: the Keycloak versions of the end-to-end clusters are the properties `keycloak.blue.version` and `keycloak.green.version`, defaulting to the baseline and the latest version, apart from the SPI's compile baseline, because a matrix job must not compile the SPI against a newer Keycloak than the oldest it supports (`D-140`).
  Rejected: one property for both.
  Revisit: when the baseline moves to 26.7.
- **R-CI-6** THE end-to-end tests SHALL install on each cluster the test framework's remote providers, which shift a node's clock (`D-11`), in that cluster's Keycloak version.
- **R-CI-7** THE CI SHALL keep the test reports and the containers' logs of a failed run as workflow artifacts.
- **R-CI-8** THE build and the workflows SHALL take PostgreSQL, Jaeger and other community images from Docker Hub through `mirror.gcr.io`, never from Docker Hub directly, and keep the community images rather than hardened ones, so a later Compose setup shows the images operators know; images with a registry of their own, such as Keycloak's and the Red Hat Hardened Images, come from that registry (`D-137`).
- **R-CI-14** WHEN a pull request is opened or updated, THE CI SHALL check that every commit carries a `Signed-off-by` line (DCO), whatever files it changes.
- **R-CI-15** WHEN a commit is pushed to `main`, or a pull request is opened or updated, and it changes Markdown files, THE CI SHALL check them without building the code: their structure with `markdownlint-cli2`, one sentence per line with the rule `markdownlint-rule-max-one-sentence-per-line`, relative links and their anchors with `lychee` in offline mode, and with a small script that each ID such as `R-*`, `D-*` or `L-*` is defined only once; it SHALL not check external links, which fail for reasons outside the change.
  Why: the ID check counts a definition once per group, the decision log, the registers, the specs and plans, and the user docs, and a requirement once per file, because the log repeats the plans' decisions, the registers repeat what the specs introduce, the operations guide repeats the limitations, and a later spec restates the requirements it changes; a list item that starts with an ID and a colon only summarises (`D-155`).
  Rejected: marking each restatement, which the older specs do not.
  Revisit: if two specs define the same new requirement by mistake.
- **R-CI-16** THE workflows SHALL pin each action by its commit SHA, give each job only the permissions it needs, with read-only as the default, and run code from pull requests without secrets and without a token that can write; WHEN a commit or a pull request changes a workflow or a shell script, THE CI SHALL check the workflows with `actionlint` and `zizmor` and the shell scripts, including the workflows' `run` steps, with ShellCheck, and fail on a finding.
- **R-CI-17** THE CI SHALL end each run with one summary check that always runs, passes only if every job that ran passed, and passes when the path filter of `R-CI-3` skipped the tests, so `main`'s branch protection requires this one check.
- **R-CI-18** THE repository SHALL let Dependabot propose updates of the pinned actions once a week, so the SHA pins of `R-CI-16` do not age without notice; Maven dependencies stay manual, because a Keycloak or Quarkus update is a decision of its own (`C-2`, `D-151`).
  Why: SHA pins otherwise keep old versions with known issues; a cooldown of seven days lets a compromised release be found before it is proposed.
  Rejected: updating the pins by hand, which gets forgotten.
  Revisit: when Dependabot or Renovate covers Maven safely.
- **R-CI-19** WHEN an option of the extension or the proxy is missing from the reference page, or the page names an option that no longer exists, THE build SHALL fail, naming the option.
  Why: the page is only useful while it is complete, and options change with code that does not touch the docs; a unit test in each module checks the page against the option names the code defines, so the build fails where the option changes (`D-159`).
  Rejected: a script that parses the Java sources, which is fragile.
  Revisit: if the options move to a generated list.
- **R-CI-20** WHEN the full verify, the release or the nightly workflow builds the artifacts, THE build SHALL fail when a dependency that a JAR bundles has none of its licences on the CNCF's allowlist and no exception with a reason in `.github/license-exceptions.txt`, when an exception no longer matches a bundled dependency, or when the ZIP or a JAR lacks its license or `NOTICE` file.
  Why: Switchyard may join the CNCF, whose policy allows non-Apache dependencies only under allowlisted licenses or with an exception; a stale exception fails the check so the list stays honest.
  Rejected: Keycloak's Trivy policy, which is run by hand, not in CI; this check reads the build's SBOMs and needs no second tool.

### Scheduled runs

- **R-CI-9** WHEN scheduled once a day, or started by a maintainer, THE nightly workflow SHALL run every job of the CI on the latest commit on `main`, with every upgrade path of `R-CI-2` and both examples, and publish a snapshot of that commit when they pass, unless the previous snapshot was built from the same commit, or, when scheduled, the previous nightly run tested the same commit, whatever its result.
  Why: the snapshot is the pre-release and tag `nightly`, recreated, built from the head of `main` once the nightly run of every CI job passed on it, because the nightly run is the only one that runs every upgrade path and both examples on one commit (`D-148`, as amended by `D-169`).
  Rejected: the head of the newest successful CI run on a push to `main`, which no longer runs every job; a branch tracking green commits, which is state to maintain.
  Revisit: if pushes to `main` run every job again.
- **R-CI-10** WHEN scheduled once a week, or started by a maintainer, THE weekly workflow SHALL run the extended tests (`-Pextended`, `C-15`) on the latest commit on `main`.
- **R-CI-11** WHEN started by a maintainer, THE Keycloak nightly workflow SHALL run the end-to-end tests from the latest supported Keycloak version to Keycloak's nightly build and back, so a change in the Keycloak internals that Switchyard uses, and the next major version, show up before Keycloak releases them; it SHALL take the nightly image from `quay.io/keycloak/keycloak:nightly`, and the test framework's remote providers of version `999.0.0-SNAPSHOT` from the Maven Central snapshot repository (`https://central.sonatype.com/repository/maven-snapshots/`), which only this run adds to the build.
- **R-CI-12** WHEN a job of the nightly or the weekly workflow fails on a schedule, and no open issue for that job exists, THE workflow SHALL open an issue that names the job and links the run; WHEN such an issue is open, it SHALL add a comment with the link instead.
  Why: one issue per job with the label `ci-failure`, which later failures comment on, so repeated failures do not flood the tracker (`D-150`).
  Rejected: one issue per run.
  Revisit: never.
- **R-CI-13** A failure of the test against Keycloak's nightly build SHALL not block a snapshot or a release.

### Release

- **R-REL-1** WHEN a maintainer starts the release workflow with a commit ID and a version `<major>.<minor>.<patch>`, THE release workflow SHALL refuse the release, unless the commit is on `main`, its CI passed, and no tag for that version exists.
- **R-REL-2** WHEN the release workflow accepts a release, it SHALL create a temporary branch from the commit, set the version in all POMs in one commit there, create the tag `v<version>` on that commit, build the artifacts without running the tests, publish them, and delete the temporary branch; `main` stays unchanged.
  Why: the release creates the branch `release/<version>` for the commit of `versions:set`, signed off by the GitHub Actions bot, tags it and deletes the branch, so `main` stays unchanged and the sign-off keeps the DCO (`D-149`).
  Rejected: a release without a version commit, whose JARs would carry `999.0.0-SNAPSHOT`.
  Revisit: never.
- **R-REL-3** THE release SHALL publish a GitHub Release with the extension JAR, the proxy as a standalone JAR, and a distribution ZIP that holds both JARs, a short README with the steps to install them, the licence, the examples ready to run, the helper scripts and the user docs of that release (as amended by [008](../specs/008-adoption/spec.md)).
  Why the standalone JAR: the proxy is built as an uber-JAR only, and the tests, the sandbox, the image and the release run that file, so operators get one file and CI tests what ships (`D-142`).
  Rejected: keeping `fast-jar` for the tests, which would test another layout.
  Revisit: if the uber-JAR's startup time matters.
  Why the module: a module `switchyard-dist` builds the ZIP, so Maven builds every file that a release publishes, and the workflow only uploads them (`D-144`).
  Rejected: zipping in the workflow, untested locally.
  Revisit: if the ZIP goes away.
- **R-REL-4** THE release SHALL publish the proxy as a container image on `quay.io/ahus1/switchyard`, which is public also while the repository is private, tagged with the version, and move the tag `latest` to it; a snapshot publishes the image with the tag `nightly`.
- **R-REL-5** THE container image SHALL run the standalone proxy JAR on the Red Hat Hardened Image with the Java 21 runtime, the smallest of them (`registry.access.redhat.com/hi/openjdk:21-runtime`), and the end-to-end tests and the sandbox SHALL build the proxy image from the same image definition, on the same base image, so CI tests what a release ships; as the base image has no shell, the definition SHALL create the proxy's state directory without running a command in it.
  Why: one Dockerfile, `switchyard-proxy/src/main/docker/Dockerfile`, serves the tests, the sandbox, the release and the respin; the JAR sits at `/opt/switchyard/`, the licence list at `/licenses/`, and the state directory `/home/build/data` comes from `COPY --chown=65532:0` of an empty directory, with `SWITCHYARD_STATE_DIRECTORY` set to it, because the base image has no shell, and one definition keeps the tests and the release in step (`D-143`).
  Rejected: the inline Testcontainers definition, which drifts from the release; Jib or Quarkus's container extensions, since a respin rebuilds from a released JAR without Maven.
  Revisit: if the base image gains a shell or the proxy moves to a native image.
- **R-REL-6** THE release and the snapshot SHALL attach a SHA-256 checksum and an SBOM for each file (`D-152`).
- **R-REL-7** THE release workflow SHALL need no secrets other than the repository's own token and the credentials of a robot account that can push only to `quay.io/ahus1/switchyard`, kept as the secrets `QUAY_USERNAME` and `QUAY_PASSWORD` of the GitHub environment `quay`, which only workflows running from `main` may use.
- **R-REL-8** THE repository SHALL hold the notes of each coming release in `docs/release-notes/<version>.md`, edited on `main` until the release and started from `docs/development/release-notes-template.md`, which keeps the template out of the directory that the snapshot reads (user input), with the sections in this order: Highlights, each in the order why, what, how: the value for users or operators, the behaviour they observe, and how they start (user input); Upgrading, for what operators must do or know, such as changed settings, which every release has and which says so when no action is needed; Security, only in a release that fixes a vulnerability of Switchyard or a known vulnerability of a bundled dependency that affects Switchyard, each with its advisory ID, severity, affected versions, impact and a link to the advisory, so that operators see the upgrade is urgent, while changes of the security posture, such as a new trust path, stay under Details (user input); Details; Fixes; and Known issues (user input), where Details groups its lines by the personas they concern and links each to the guide that holds the rest, following Progressive Disclosure (user input); WHEN a maintainer starts a release, THE release workflow SHALL refuse it unless that file exists, and use it as the body of the GitHub Release, followed by the supported Keycloak versions and the list of issues closed since the previous release.
  Amended in the capability: 007 named three sections; Fixes joined them in 0.2.0, and the rule for contributors in `docs/development/keeping-docs-current.md` already lists it.
- **R-REL-9** THE snapshot SHALL publish the same files and image as a release, as a GitHub pre-release named `nightly` with the version of `main`, which the next snapshot replaces, and whose body is the newest file in `docs/release-notes/` without a release.
- **R-REL-15** THE container image SHALL be built for `amd64` and `arm64`, the architectures of the base image, and published as one multi-architecture image under each tag (`D-138`).
- **R-REL-19** BEFORE the release or the nightly workflow publishes, THE workflow SHALL scan the ZIP, the JARs and the container image with Trivy, pinned by version and checksum in `.github/tools.env`, and fail when it finds a secret.
  Why: a published release cannot be taken back, and a key that slipped into a file or a layer stays public.
- **R-REL-16** THE container image SHALL carry the OCI labels for its source repository, commit, version, creation time, licence, title, and base image name and digest.
- **R-REL-20** THE container image SHALL name Switchyard for Keycloak, not Red Hat, in its `name`, `vendor` and `maintainer` labels, which its base image sets to Red Hat, and BEFORE the release or the nightly workflow publishes, THE workflow SHALL run Red Hat's `preflight` checks on the image and fail when one fails.
  Why: Red Hat's trademark rules forbid a derived image to claim Red Hat as vendor, and its certification tool `preflight` fails the check `HasNoProhibitedLabels` on the inherited labels.
- **R-REL-17** THE distribution ZIP and the container image SHALL hold the list of third-party dependencies that the JARs bundle, with their licences, generated by the build.
- **R-REL-18** THE distribution ZIP, the container image and each JAR SHALL hold the Apache License and a `NOTICE` file that carries the attributions of the bundled dependencies, as Apache-2.0 section 4(d) asks a redistribution to do, generated by the build.

### Supported versions

- **R-REL-10** WHEN a maintainer starts the respin workflow with a released version, THE respin workflow SHALL build the container image again from that release's proxy JAR on the current base image, without building the JAR again, push it with the tag `<version>-<n>`, where `<n>` counts the respins of that version from 1, and move the tags `<version>` and, for the latest release, `latest` to it; a respin SHALL not change the GitHub Release, and the new tag and the image's labels (`R-REL-16`) are its only record.
- **R-REL-12** THE version on `main` SHALL be `999.0.0-SNAPSHOT`, as on Keycloak's `main`, so no release changes `main`.
- **R-REL-13** THE page `docs/supported-versions.md` SHALL list the supported upgrade paths that the matrix of `R-CI-2` tests, from and to Keycloak 26.6, 26.7 and 26.8, and the Keycloak versions that each Switchyard release supports, and THE operations guide SHALL link to it and name no versions (`D-255`).
  Reworded in the capability: 007 had the operations guide list them; `D-255` renders the page from `.github/supported-versions.json`, and the ID check fails while the page differs.
- **R-REL-14** THE operations guide SHALL say how to upgrade Switchyard itself while it sleeps, between two Keycloak upgrades, since both clusters run the same Switchyard version (`C-2`).

### Around the release: contributing and the sandbox

- **R-DOC-7** THE repository SHALL hold a contributing guide that says how to report a bug, request a feature and propose any other change as a task, how a change to the specifications flows from the constitution to the tasks, and what a code contribution needs: JDK 21, the full verify, running one test and the extended tests, debugging the extension inside the test containers, and the sign-off (DCO); `AGENTS.md` stays the guide for coding agents.
- **R-DOC-8** THE repository SHALL hold issue templates for a bug, a feature and a task, modelled on Keycloak's, where the bug template asks for the Switchyard version, the Keycloak versions of `BLUE` and `GREEN`, the database, the platform and the mode at the time, and asks to reproduce the bug on the latest release or snapshot.
- **R-DOC-9** THE issue chooser SHALL disable blank issues and link the security policy and GitHub Discussions, the place for questions and reports of upgrades that worked.
- **R-DOC-10** THE repository SHALL hold a pull request template that asks for the issue it closes and the specification it changes or implements, and whether the change needs a line in the coming release notes.
- **R-DOC-11** THE README SHALL link `MAINTAINERS.md`, say how Switchyard relates to the Keycloak project, and keep the notice that Keycloak is a trademark of The Linux Foundation.
- **R-DOC-42** THE repository SHALL hold a code of conduct that, as Keycloak's does, adopts the CNCF Code of Conduct and says how to report a violation and appeal a ban; reports go privately to the maintainers of `MAINTAINERS.md`, since Switchyard is a separate project from Keycloak (user decision); the contributing guide and the README SHALL link it.
- **R-DOC-12** THE operations guide SHALL say how to download and verify the artifacts, and the contributing guide SHALL take over how to build from source.
- **R-SBX-13** WHEN a contributor starts the sandbox with `--debug`, THE sandbox SHALL open a debug port without suspending in each Keycloak cluster and in the proxy, on fixed host ports after its other ports, `BLUE`, `GREEN`, then the proxy, bound like them, and print them with its URLs, so an IDE keeps one remote debug configuration per component across restarts and for each new `GREEN` (`D-156`).
  Why: the ports are 8086 to 8088 by default, while the end-to-end tests keep random ports and log them, as they run next to other things and must not collide; no component waits for a debugger, so the sandbox starts as usual.
  Rejected: random ports with a log line, as in the tests, which need a new configuration each start; the proxy in Quarkus dev mode on the host, as the containers would have to reach the host and the sandbox's ports would change; suspending until a debugger attaches, which blocks the startup.
  Revisit: if a contributor needs to debug a component's startup.
- **R-SBX-14** WHILE the sandbox starts, THE sandbox SHALL print a line for each component that is ready, with the seconds since the start, and say that the first start downloads the images, so a contributor sees progress during the minutes before it prints its URLs.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-145` `.github/supported-versions.json` is the one list of supported upgrade paths, read by the CI matrix (`R-CI-2`) and the release notes (`R-REL-8`) and checked against the POM's defaults (`R-CI-5`) by the ID check.
  Why: the matrix, the release notes and the full verify must not drift apart.
  Rejected: a matrix inline in the workflow, which the release notes would repeat.
  Revisit: when Maven reads the versions from it.
- `D-147` Workflow scripts are Bash in `.github/scripts/`, checked with ShellCheck, and the ID check is a single-file Java program.
  Why: CI then needs no runtime beyond the JDK and Node for the Markdown rules.
  Rejected: Python, one more runtime.
  Revisit: if a script grows past a page.
- `D-169` Pushes to `main` and pull requests run `verify` on code changes, the upgrade-path matrix only on a change to `supported-versions.json` or the CI workflow, and the `compose` and `kubernetes` jobs only on a change to their example, the shared setup and smoke test, the helper scripts, the ZIP's module or the CI workflow; a pull request with the label `full-ci`, read from the API so a re-run after adding it counts, and a run by hand run every job, and the nightly workflow calls the CI as a reusable workflow with every job before it publishes the snapshot (`R-CI-2`, `R-CI-9`, `R-CMP-4`, `R-K8S-2`).
  Why: a full run costs about 49 billed minutes, the private repository has 3,000 a month, and the matrix and the examples rarely fail on a change outside them; the nightly run still tests each commit of `main` with everything before it becomes a snapshot.
  Rejected: every job on every code change; the heavy jobs on `main` only; a narrower path filter for each job without the nightly run; dropping upgrade paths.
  Revisit: when the repository is public, where standard runners cost nothing, or when a break that only the matrix or an example catches reaches `main` more than once.

The review's decisions behind the goal and the scope, `D-134` to `D-139`, `D-152` and `D-153`, stay in the [decision log](../decisions.md), as does `D-255`, which renders the supported versions into `docs/supported-versions.md`.

## Assumptions

- **A-53** Releases and snapshots are rare and cheap to rebuild, so building them without the tests is safe, as long as the commit's CI passed with the same JDK and Maven wrapper.
- **A-54** A release built from a temporary branch differs from its green commit only in the POM versions, which no test depends on.
- **A-55** A run from the oldest to the latest 26.8 patch release covers the patch releases in between, and a switch between two clusters on the same Keycloak version, as for a database upgrade or a move to new infrastructure, is covered by the patch release run.
- **A-56** The standalone proxy JAR runs on the hardened image without a shell or a package manager; the plan verifies this, and falls back to `ubi9/openjdk-21-runtime` if it does not.
- **A-57** Workflows and templates are verified by running them, on a fork for the release workflow, not by automated tests (`C-15`).
- **A-58** The `arm64` image runs the same proxy JAR on the same base image as the `amd64` image that CI tests, so it needs no test run of its own.
- **A-59** Preview users get read access to the repository, so they can download the files of a release; the image needs no access (`D-153`).

## Verification

| Requirements | Verified by |
|---|---|
| `R-CI-5`, `R-CI-6`, `D-141` | The full verify locally, and one matrix path locally with the overrides |
| `R-REL-5`, `R-REL-16`, `R-REL-17`, `A-56` | The full verify with the image from the shared Dockerfile; `SandboxIT`; `podman inspect` of the labels and `/licenses` |
| `R-REL-18` | `check-licenses.sh` in the full verify lists the ZIP and the JARs; `podman inspect` of the image's `/licenses` |
| `R-REL-3`, `R-REL-6` | `./mvnw -B package` and a review of the ZIP and the SBOMs |
| `R-CI-1` … `R-CI-4`, `R-CI-7`, `R-CI-8`, `R-CI-14` … `R-CI-17` | A pull request on the repository: one changing code, one changing only Markdown, one with an unsigned commit, one with a failing test (`A-57`) |
| `R-CI-9` … `R-CI-13` | `workflow_dispatch` of `nightly.yml`, `weekly.yml` and `keycloak-nightly.yml`, once with a forced failure |
| `R-REL-1`, `R-REL-2`, `R-REL-4`, `R-REL-7` … `R-REL-9`, `R-REL-15` | The release workflow on a fork with its own registry repository, then the release of `0.1.0`; `sha256sum -c` of each file |
| `R-REL-10` | `workflow_dispatch` of `respin.yml` on the fork |
| `R-REL-19` | `scan-secrets.sh` locally on the build, and once with a planted token, which must fail |
| `R-REL-20` | `preflight.sh` locally on the build, and once on an image without the labels, which must fail |
| `R-REL-12` … `R-REL-14`, `R-DOC-7` … `R-DOC-12`, `R-DOC-42`, `R-CI-18` | Review |
| `R-CI-19` | `ReferencePageTest` in both modules, and once with an option removed from the page |
| `R-CI-20` | `check-licenses.sh` in the full verify; once with an unlisted license and once with a stale exception |
| `R-SBX-13`, `R-SBX-14` | `SandboxIT` for the progress lines; `dev/sandbox.sh --debug` by hand, with `jdb` attached to each of the three ports |

## History

- [007](../specs/007-release/spec.md), [plan](../specs/007-release/plan.md) and [tasks](../specs/007-release/tasks.md) added the CI (`R-CI-1` to `R-CI-18`), the releases, snapshots and respins (`R-REL-1` to `R-REL-17`, without `R-REL-11`), the contributing guide and templates (`R-DOC-7` to `R-DOC-12`, `R-DOC-42`) and the sandbox's debug ports and progress (`R-SBX-13`, `R-SBX-14`), with `D-134` to `D-156`; its task T-122 narrowed the matrix and the examples to their changes and moved every job to the nightly run (`D-169`); the 007 spec is frozen.
- [008](../specs/008-adoption/spec.md) amended `R-REL-3`, so the ZIP holds the examples, the helper scripts and the user docs of its release, and added the reference page's check (`R-CI-19`, `D-159`).
- `D-255` rendered the supported versions and upgrade paths of `.github/supported-versions.json` into `docs/supported-versions.md`, which the release notes include and the operations guide links.
- [010](../specs/010-public/spec.md) added the license check (`R-CI-20`) and, for what a redistribution must carry, the notices and the secret scan (`R-REL-18` to `R-REL-20`); the 010 spec stays a draft for what is left.
