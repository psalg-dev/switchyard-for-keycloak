# Switchyard for Keycloak ${project.version}

Switchyard upgrades Keycloak without downtime, with a rollback that keeps users and sessions.
This ZIP holds everything you run with this release.

## Try it with Docker Compose

The [Compose example](examples/compose/README.md) runs two Keycloak clusters, the extension from this ZIP and the proxy from the published image `quay.io/ahus1/switchyard:${project.version}` on your machine.
Its guide has the quick start, a walkthrough of an upgrade and a rollback, the smoke test and the fixes for the first-run errors; you need Docker Compose v2 or Podman Compose, and nothing else.

## What is in this ZIP

| Path | Content |
|---|---|
| `switchyard-spi-${project.version}.jar` | The Switchyard extension: copy it to the `providers` directory of every Keycloak node in both clusters, and run `kc.sh build` if your nodes start with `--optimized`. |
| `switchyard-proxy-${project.version}-runner.jar` | The proxy: start it with Java 21 or later, with its options as environment variables, for example `SWITCHYARD_SECRET=… java -jar switchyard-proxy-${project.version}-runner.jar`. The proxy is also available as the container image `quay.io/ahus1/switchyard:${project.version}`. |
| `builtin-rules.yaml` | The proxy's built-in rules, which classify writes as open or frozen while Switchyard records, as a reference for your own rules file; the proxy holds them and does not read this file. |
| `examples/compose/` | The [Compose example](examples/compose/README.md), which takes the extension from this ZIP and the published proxy image, and its helper scripts in `bin/`, which call the proxy's management API. |
| `examples/kubernetes/` | The [Kubernetes example](examples/kubernetes/README.md). Both examples use `examples/smoke-test.sh` to log in and switch to `GREEN` and back. |
| `examples/metrics/` | The [Grafana dashboard](examples/metrics/grafana/switchyard.json), [Prometheus alerts](examples/metrics/prometheus/switchyard-rules.yaml) and scrape configuration; the [operations guide](docs/operations.md#metrics) explains how to use them. |
| `docs/` | The [Keycloak versions this release supports](docs/supported-versions.md), the guides: [operations](docs/operations.md), [architecture](docs/architecture.md), [threat model](docs/threat-model.md), [reference](docs/reference.md), the page for [application owners](docs/applications.md), to forward to them, and the release notes. |
| `LICENSE.txt`, `NOTICE`, `licenses/` | The Apache License 2.0, the attributions of the third-party dependencies that the proxy bundles, and the licences of the dependencies that the JARs bundle. |

Read the [operations guide](docs/operations.md) before you start an upgrade.
Links in the guides to files that this ZIP does not hold lead to the same file at the tag of this release on GitHub.

## Licence

Switchyard is licensed under the Apache License 2.0, see `LICENSE.txt`.
The security policy is in [SECURITY.md](SECURITY.md).
