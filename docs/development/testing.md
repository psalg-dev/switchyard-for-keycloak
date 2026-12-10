# Testing

Read this page before you add, change or remove a test.
[CONTRIBUTING.md](../../CONTRIBUTING.md#tests) has the commands, and the constitution's testing rules apply to every test.

## Kinds of tests

- Unit tests sit next to the code in each module, and cover logic that needs no Keycloak, such as the proxy's routing, queue and cutover against fake clusters, and the extension's capture context and proxies.
- The extension's behaviour is verified against real Keycloak containers, not against mocks of Keycloak's internals.
- The end-to-end tests in `switchyard-e2e` run `BLUE`, `GREEN`, their databases and the proxy in containers, one test class per area.

## The shared environment

All end-to-end test classes share one container environment, which starts once per run and takes most of the runtime, about 40 seconds.
So each test:

- creates its own users and sessions, and does not rely on what another test created;
- leaves the proxy in mode `BLUE`, with both clusters running and Switchyard recording;
- waits for observable conditions, such as delivery or readiness, with bounded timeouts, never with fixed sleeps;
- releases what it holds, such as a database lock, in a `finally` block, so a failure does not slow the tests after it.

## Helpers

The test package of `switchyard-e2e` has helpers for what most tests need: the shared environment and its diagnostics, creating a user with credentials, a browser that logs in through the proxy, waiting until the proxy delivered every batch, reading a user's sessions on a cluster, posting a batch to an apply endpoint, and holding a row lock in the database to provoke a race.
Use them before writing your own, and add a helper there when two tests need the same steps.
The proxy's tests wait for a condition with Awaitility, `await("what").until(...)` with its default timeout of 10 seconds, and `await("what").during(...).until(...)` to show that something does not happen, not with loops or sleeps of their own, so a timeout names what it waited for; the end-to-end tests wait with their `Await` helper, which the environment's code shares.
Each of the proxy's tests sits in the package of the class it tests, and the fake cluster and the helpers for refusals sit in the root test package, which the tests of every package share.
The proxy's `@QuarkusTest` classes share one application, so a test that starts a fake cluster as ready waits in its `@AfterAll` until the proxy no longer counts that cluster ready; otherwise the next test class delivers to it.
Quarkus starts one application per test profile, so `@QuarkusTest` classes with the same configuration overrides share one profile, with the ports of their fake clusters aligned.
A class that shares a profile starts in the state that the class before it left, such as the mode, the queue or the versions the readiness poll read; it resets what its tests assume, or waits for the poll, and keeps a profile of its own only for a setting that no other class shares or a state it cannot reset.
A check that the proxy or the extension can verify on its own is tested in that module and not end to end, as an end-to-end case that starts a node costs tens of seconds.

## Extended profile

Tests that need an environment of their own or many repeated runs, such as several nodes per cluster or the `stateless` feature, run only with `./mvnw -B verify -Pextended`.
A new one goes into the profile's includes and the default build's excludes in `switchyard-e2e/pom.xml`.
`-Dit.test` replaces these includes and excludes, so it runs a test of the extended profile without `-Pextended`.
They run where a feature's plan says, at the end of each feature's implementation, and weekly in CI.

## Dashboard queries and alert rules

`dev/promtool.sh` runs `promtool` from the Prometheus image of the end-to-end environment on `dev/promtool/*.test.yaml`: it checks the example rules file and the expressions of the dashboard's outbox and direct-send panels against series of two nodes that differ, absent data, counter rates and the timing of the outbox alerts.
`MetricsIT` checks that the names and label values these queries use appear in a real scrape; the fixtures check what the expressions compute.
Add a fixture there when a dashboard panel or an alert rule aggregates, and mirror the expression it uses.

## Screenshots and the recording

`dev/ci.sh slides-media` starts the sandbox, runs the demo's cycle with a steady load, and keeps the screenshots of the demo's steps and of the chosen Grafana panels, in both modes, and the demo's video in `dev/.generated/slides-media/`; it runs only on request, as it takes about 15 minutes and the sandbox's ports.
For a trial run, `PHASE_SECONDS=5 DRAIN_SECONDS=5 LOAD_WORKERS=0 dev/ci.sh slides-media` shortens each phase and each switch's drain, and runs without the steady load, at the cost of panels that show no plateaus; it takes about 3 minutes.
`PANELS=` skips the Grafana panels, and `PANELS=replication-lag` takes only that one.
The `slides-media` workflow runs the same script on demand and keeps its output as an artifact for 7 days.
The decks use the screenshots as described in the [slides' README](../../docs/slides/README.md).

## The queue's reference store and scaling test

`InMemoryEventStoreReference` in the proxy's tests is the queue as it was before its indexes: a plain list that each operation scans.
`EventStoreEquivalenceTest` runs the same seeded random sequence of ingests, claims, completions, sign-outs and expiries on it and on the real store with a fake clock, and compares each answer and the state; the three differences it accepts are named in its comments.
`-Dswitchyard.equivalence.sequences=N` runs more sequences, such as 3,000 for a long run.
`EventStoreScalingTest` runs a fixed number of calls on a queue of 3,000 and on one of 30,000 batches, and fails when a call costs more than 5 times as much on the larger one; `-Dswitchyard.scaling.store=reference` runs it on the reference store, where it fails.

## Runtime budget

Report the runtime after each full verify.
Raise it with the maintainer when the full verify exceeds 7:30 minutes, or when one test class runs longer than a minute beyond the environment's start.
A timeout that a test waits out on purpose, such as a drain or a lock, gets the shortest value that still shows the behaviour.
A test causes the condition it verifies without work that its assertions do not need: `SpillTest` fails a write through the store's `channelWrite` hook instead of storing a batch too large to write, unless the size is what it verifies.

## Removing a test

A test either verifies behaviour or explores, such as a spike or a first proof of an environment.
Remove a test, or fold it into another, when it no longer serves a purpose, for example when a later test covers the same behaviour, so the runs stay fast.
Keep the feature plan's mapping from requirement to test correct when you do.
