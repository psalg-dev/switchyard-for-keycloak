# Contributing to Switchyard

Thank you for helping with Switchyard.
Everyone who takes part follows the [Code of Conduct](CODE_OF_CONDUCT.md).
This guide says how to report a problem, how a change finds its way into the specifications and the code, and what a code contribution needs.
Coding agents follow [`AGENTS.md`](AGENTS.md), which holds the same rules in the form they need.
The [developer guide](docs/development/README.md) maps the code, explains the tests and the pitfalls, and has a recipe for each common kind of change.

## Issues

- **Bug**: something does not work as the [operations guide](docs/operations.md) describes.
  Reproduce it on the [latest release](https://github.com/ahus1/switchyard-for-keycloak/releases/latest) or the [nightly snapshot](https://github.com/ahus1/switchyard-for-keycloak/releases/tag/nightly) first, and give the versions, the database, the platform and the mode the form asks for.
- **Feature**: something Switchyard should do, with the value it brings and what it should not do.
- **Task**: any other change, such as documentation, tests, the build or a dependency.

For questions, reports of upgrades that worked, and vulnerabilities, which you report privately and never in an issue, see [`SUPPORT.md`](SUPPORT.md).
The [feedback page](docs/feedback.md) lists the questions where your answer decides what comes next.

## How a change flows

Switchyard is developed spec-driven, and the specifications in [`.spec/`](.spec) are the source of truth; the code follows them.

1. The [constitution](.spec/constitution.md) holds the rules that every feature keeps (`C-*`).
2. A feature's `spec.md` in `.spec/specs/NNN-<feature>/` states its requirements (`R-*`), its scope and its assumptions (`A-*`).
3. Its `plan.md`, written once the spec is approved, holds the design decisions (`D-*`) and which test verifies each requirement.
4. Its `tasks.md`, written once the plan is approved, lists small tasks (`T-*`) in order, each with what shows that it is done.
5. The implementation follows the tasks, one at a time.

A change of behaviour therefore starts as a change of a spec, a plan or a decision, discussed in an issue.
Decisions across features, and deviations from a plan, are recorded in [`.spec/decisions.md`](.spec/decisions.md) with the reason, the alternatives rejected, and when to revisit them.
A fix that restores the specified behaviour, or a change to documentation or tests, needs only an issue.
The [recipe for a new requirement or decision](docs/development/recipes/new-requirement.md) says where each kind of ID goes.

## Build from source

You need JDK 21 or later and, for the tests, a running Docker or Podman socket.
The Maven wrapper brings its own Maven.
CI builds with JDK 21; all modules compile for Java 21 with any later JDK.
The docs checks and the slides need Node.js, in the version that [`.nvmrc`](.nvmrc) pins; version managers such as nvm and fnm read it.
The compiler runs Error Prone, which fails the build on its default errors and on a few more checks, such as unused imports, variables and methods, a checked exception that a method declares but cannot throw, a case change without a `Locale` and the platform's default charset; `.mvn/jvm.config` opens the compiler's internals that Error Prone needs.
`./mvnw verify` fails when imports are out of order (static imports first, then `java` and `javax`, then all others), on trailing whitespace, a missing final newline or two blank lines in a row; `./mvnw spotless:apply` fixes them, and `.editorconfig` sets up editors the same way, with IntelliJ's Optimize Imports in the same order.

```shell
./mvnw -B package -DskipTests
```

- The Switchyard extension is `switchyard-spi/target/switchyard-spi-<version>.jar`.
- The proxy is the single file `switchyard-proxy/target/switchyard-proxy-<version>-runner.jar`.
- The distribution ZIP, the JARs, and their SBOMs are in `switchyard-dist/target/release/`, as a release publishes them.

The version on `main` is always `999.0.0-SNAPSHOT`; a release sets its version on a branch of its own.

The dependencies that the JARs bundle must be under a licence of the [CNCF's allowlist](https://github.com/cncf/foundation/blob/main/policies-guidance/allowed-third-party-license-policy.md), such as Apache-2.0, MIT or BSD, in case Switchyard joins the CNCF.
`.github/scripts/check-licenses.sh` checks it after a build, and `dev/ci.sh verify` runs it; a dependency under another licence needs a line with the reason in [`.github/license-exceptions.txt`](.github/license-exceptions.txt).

## Tests

The full verify runs the unit tests and the end-to-end tests, which start Keycloak, PostgreSQL and the proxy in containers through Testcontainers:

```shell
./mvnw -B verify
```

Run one unit test, or one end-to-end test:

```shell
./mvnw -B verify -pl switchyard-proxy -am -Dtest=DeliveryTest -Dsurefire.failIfNoSpecifiedTests=false -DskipITs
./mvnw -B verify -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ApplyIT -Dfailsafe.failIfNoSpecifiedTests=false
```

The end-to-end tests upgrade from the Keycloak version in `keycloak.blue.version` to the one in `keycloak.green.version`; CI also runs the other paths of [`.github/supported-versions.json`](.github/supported-versions.json) every night, on a change to that file or to the CI workflow, and on a pull request with the label `full-ci`, and you can run one of them with, for example, `-Dkeycloak.blue.version=26.7.5 -Dkeycloak.green.version=26.8.2`.
The smoke tests of the Compose and the Kubernetes examples run under the same conditions, and also on a change to their example.
The extended tests, such as several nodes per cluster, run weekly in CI, and on your machine with `./mvnw -B verify -Pextended`.
The profile `keycloak-nightly` upgrades to Keycloak's nightly build.

A failed end-to-end test leaves the logs of its containers in `switchyard-e2e/target/failsafe-reports/*-output.txt`.
[Testing](docs/development/testing.md) says which kind of test a change needs and how to keep the run fast.

## Debug the extension and the proxy

To explore by hand, start the [developer sandbox](docs/sandbox.md#debug) with `dev/sandbox.sh --debug`.
It opens a debug port in each Keycloak cluster and in the proxy, on fixed ports that it prints with its URLs: `BLUE` on 8086, `GREEN` on 8087 and the proxy on 8088.
Attach your IDE's remote JVM debugger, and set breakpoints in `switchyard-spi` or `switchyard-proxy`.

To debug an end-to-end test, start it with `-Dswitchyard.debug=true`, on the Maven command line or in your IDE's run configuration.
The same components then open a debug port without waiting for a debugger, and the test log names each port on your machine, for example `Debugger of keycloak-BLUE at localhost:33923`.

## Documentation checks

Markdown files have one sentence per line.
The user docs use plain language, as in ISO 24495, and each page, or each section a link leads to, stands on its own, as in Mark Baker's Every Page is Page One: it says whom it serves and what for, sets its context, and links to what a reader may need instead of repeating it.
The user docs describe the current release: what it does, what users and operators notice, and what to do.
The operations guide states each known limitation in full: what happens, when, whom it affects and what to do, because operators find them nowhere else; the guide for application owners states those that applications and their users notice.
They leave out the status of a limitation, such as accepted or not planned, and future plans; those belong to the [known limitations](.spec/known-limitations.md), the [Keycloak follow-ups](.spec/keycloak-follow-ups.md) and the [roadmap](.spec/roadmap.md).
CI checks the Markdown, the links and anchors, and that each ID is defined only once:

```shell
dev/ci.sh docs
```

`dev/ci.sh` runs every job of CI on your machine through the same scripts under `.github/scripts/`, or only the jobs you name, such as `verify`, `upgrade-paths`, `compose`, `kubernetes`, `docs`, `slides`, `lint` and `dco`.
`dev/ci.sh slides-media` runs only when you name it; it starts the sandbox for the decks' screenshots, see [Testing](docs/development/testing.md#screenshots-and-the-recording).
It fails a job whose tool is missing rather than skipping it, and writes each job's log to `dev/.generated/ci/`.

CI downloads lychee, actionlint and minikube at the versions and checksums in `.github/tools.env`, and installs zizmor and podman-compose at their versions there.
A weekly workflow opens an issue when one of them has a release that is a week old; update the version and its checksum together.

## Website deployment

The [website](https://www.switchyard-for-keycloak.org/) builds the logos and slide decks from this repository.
A push to `main` that changes `docs/logo/`, `docs/slides/` or the website workflow requests a new Netlify build.
To set it up, create a build hook for the website in Netlify and store its full URL as the `NETLIFY_BUILD_HOOK` GitHub Actions repository secret.
The [Website workflow](https://github.com/ahus1/switchyard-for-keycloak/actions/workflows/website.yml) shows whether the request succeeded; Netlify shows whether the build and deployment succeeded.
The website's `SWITCHYARD_REF` setting determines which ref it fetches: it defaults to `main`, but a pinned tag stays pinned.

## Pull requests

- Link the issue the pull request closes, and the spec it implements or changes.
- Update the documents as [Keeping the documents current](docs/development/keeping-docs-current.md) lists, such as the coming release notes in `docs/release-notes/` when users or operators notice the change.
- Keep each commit to one logical change, with a message that says why.
- Sign off each commit with `git commit -s`, which certifies the [Developer Certificate of Origin](https://developercertificate.org/); CI checks it.
- If an AI assistant wrote part of the change, you are responsible for it as if you had written it.
  Check that the assistant's terms allow the Apache License 2.0 and that its output holds no third-party code without permission, as the [Linux Foundation's guidance](https://www.linuxfoundation.org/legal/generative-ai) asks.
  You should add a `Co-authored-by:` trailer for the assistant to the commit, so that reviewers know.
