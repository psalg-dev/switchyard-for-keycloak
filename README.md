# Switchyard for Keycloak

<p align="center">
  <img src="docs/logo/switchyard.svg" alt="Switchyard: zero-downtime upgrades, blue-green deployments for Keycloak" width="600">
</p>

Upgrade Keycloak without downtime, and roll back the same way.

Today, a Keycloak upgrade across minor or major versions means a maintenance window.
While the cluster is down, nobody can log in or refresh a token.
If the new version misbehaves, rolling back means restoring a backup and losing everything that happened since.

Switchyard turns an upgrade into a traffic switch with an undo button:

- **Two clusters, side by side.** Keep BLUE on your current version and start GREEN on the next one, on a clone of the database.
- **Kept in sync, both ways.** A small Keycloak extension reports logins, token refreshes, logouts and user changes.
  The Switchyard proxy replays them on the other cluster.
- **One call to switch.** The proxy moves public traffic from BLUE to GREEN.
  Users can log in and log out, sessions and refresh tokens keep working, and applications need no changes.
- **One call to roll back.** Sessions created on the new version still work on the old one, so going back is as safe as going forward.
- **Asleep between upgrades.** Install Switchyard once; it costs nothing until you wake it for the next upgrade.

The same switch works for other planned moves to a new cluster with its own database, on the same Keycloak version or a newer one:

- **Database upgrades.** Clone the database to the new database version, start GREEN on it, and switch.
- **New infrastructure**, such as another database host or another platform.
- **A switchover between regions**, with the proxy outside both; the latency between the regions adds to every login and refresh while Switchyard records.

## Try it on your machine

With Docker Compose or Podman Compose, the [Compose example](examples/compose/README.md) runs a minimal deployment with TLS and walks you through an upgrade and a rollback with `curl`.

To try or show Switchyard from a checkout, or to change it, the sandbox needs JDK 21 or later and Docker or Podman.

```shell
dev/sandbox.sh
```

The sandbox starts the proxy and BLUE on Keycloak 26.6, and GREEN on Keycloak 26.8 on a clone of BLUE's database when you ask for it.
Log in to the account console through the proxy, switch to GREEN, and reload: you are still logged in.
Switch back, and you still are.
The [sandbox guide](docs/sandbox.md) walks you through it step by step, including the status page and the traces of each change.

## Download

Each [release](https://github.com/ahus1/switchyard-for-keycloak/releases) holds the Switchyard extension for Keycloak's `providers` directory, the proxy as a single JAR, a ZIP with both, and their checksums and SBOMs.
The proxy is also the public container image `quay.io/ahus1/switchyard`.
The [operations guide](docs/operations.md#download) says how to verify the files and run the image, and which Keycloak versions each release supports.

## Status

Switchyard is a young project under active development.
Every release passes the tests in CI, but expect bugs in early releases: test an upgrade and the rollback thoroughly in a rehearsal before you rely on them in production, and tell us how it went in the [experience reports](https://github.com/ahus1/switchyard-for-keycloak/discussions/new?category=experience-reports).
It supports upgrades between Keycloak 26.6, 26.7 and 26.8, and between 26.8 patch releases; see [Supported Keycloak versions](docs/supported-versions.md).

What is kept in sync between the two clusters:

- **Users**, including users of a user federation, with their credentials, role, group and organization memberships, consents, identity provider links and verifiable credentials.
- **Sessions**, online and offline, including those of service accounts, and logouts.
- **Single-use records and revoked tokens**, such as device codes and used action tokens.
- **Stored user and admin events.**

The [operations guide](docs/operations.md#preconditions) lists all preconditions.

We are looking for Keycloak operators who try it in their test environments with their own realms and upgrade paths, and tell us what breaks.
Open an issue with what you tried and what you saw.

## Limitations

These five matter most when you judge whether Switchyard fits your deployment; the operations guide lists [all known limitations](docs/operations.md#what-users-and-operators-may-notice).

- **A freeze on structural changes.** <!-- D-213 -->
  During an upgrade, realm settings, clients, client scopes, roles, groups, organizations, identity providers, authentication flows and keys must not change, because Switchyard does not synchronize them.
  Memberships in groups and organizations are user data and can change.
  The proxy refuses such edits through it while Switchyard records; keep the freeze yourself for traffic that bypasses it.
- **One proxy instance while Switchyard records.** <!-- L-4 -->
  A single proxy orders the changes and switches the traffic, and users get no answer while it restarts.
  Until the other cluster runs, the proxy queues that cluster's changes, so a restart then loses them, and you start the other cluster again from a fresh clone, as in the [procedure](docs/operations.md#cutover).
  Once both clusters run, the [direct route](docs/operations.md#the-route-of-replication) has them send their changes to each other, so a restart loses none.
  During a switch, the changes pass through the proxy again, which may queue some of them; a restart in that moment loses those, and you [resync](docs/operations.md#after-a-proxy-restart) the users who changed since then.
- **No user-managed access.** <!-- L-26 -->
  The resources of user-managed access (UMA) that users own and the permissions they share are not synchronized, so the proxy refuses changes to them while Switchyard records.
- **No workflows.** <!-- L-28 -->
  Switchyard does not replicate the state of Keycloak's workflows, and their scheduled steps run on both clusters.
- **Only changes through Keycloak's user API.** <!-- D-214 -->
  Changes to users made directly in the database reach the other cluster only with a resync, and the tables of custom extensions not at all.

## What Switchyard is not

- **Not multi-region.** Each change reaches the other cluster before the request completes, so the latency between regions would slow down every login; it suits a planned switchover between regions, not running in both regions concurrently.
- **Not permanent.** It runs for an upgrade; the freeze on structural edits is too restrictive for longer.
- **Not active-active.** The proxy sends the requests for a user or a session to one cluster at a time; background jobs on both clusters can still conflict.
- **Not a merge of operations.** It copies the whole state of a user or session, and the last write wins; concurrent requests are serialized to avoid conflicts and lost writes.

## Learn more

Start with the page for your role:

- **Administrators** who install Switchyard and run an upgrade: the [operations guide](docs/operations.md), with its checklist, and the [Compose example](examples/compose/README.md) to try it first.
- **On-call SREs** who watch the migration window: the [runbook](docs/operations.md#runbook).
- **Migration consultants** who run upgrades for many customers: the [operations guide](docs/operations.md), its section on [handing over the proxy](docs/operations.md#hand-over-the-proxy), and the [reference](docs/reference.md).
- **Security reviewers**: the [threat model](docs/threat-model.md) and the [security policy](SECURITY.md).
- **Application owners** whose applications log in through Keycloak: [what applications notice during an upgrade](docs/applications.md).
- **Teams with their own Keycloak extensions**: [custom extensions](docs/operations.md#custom-extensions).
- **Contributors**: [`CONTRIBUTING.md`](CONTRIBUTING.md), the [architecture guide](docs/architecture.md) and the [developer guide](docs/development/README.md).
- **Keycloak maintainers**: the [Keycloak internals](docs/architecture.md#keycloak-internals) that Switchyard uses, and the [Keycloak follow-ups](.spec/keycloak-follow-ups.md) that would remove them.
- **Anyone who runs or plans an upgrade**: the [questions where we want your feedback](docs/feedback.md).
- **Anyone who presents Switchyard**: the [PRFAQ](docs/prfaq.md), why Switchyard exists and what it promises, and the [sandbox guide](docs/sandbox.md) for a demo.

## Switchyard and Keycloak

Switchyard is a separate project from [Keycloak](https://www.keycloak.org/): it extends Keycloak through its provider interfaces and some of its [internals](docs/architecture.md#keycloak-internals), and runs next to it, and the Keycloak project does not ship it.
It is maintained by the people in [`MAINTAINERS.md`](MAINTAINERS.md).
Its Maven group and Java packages are `org.keycloak.switchyard`, because Switchyard is meant to become a sub-project of Keycloak; they stay the same before and after, so no reference to them breaks. <!-- D-157 -->
Report problems with Switchyard here, not in Keycloak's repository; [`SUPPORT.md`](SUPPORT.md) says where to ask and report, [`CONTRIBUTING.md`](CONTRIBUTING.md) how to contribute, and the [Code of Conduct](CODE_OF_CONDUCT.md) applies to everyone who takes part.

## Trademarks

Keycloak™ is a trademark of The Linux Foundation®.
Keycloak is a Cloud Native Computing Foundation incubating project.
For the trademarks of The Linux Foundation, see its [Trademark Usage](https://www.linuxfoundation.org/legal/trademark-usage) page.

Switchyard's logo, in its variants in [`docs/logo`](docs/logo/README.md), is not a Keycloak logo, and its tagline names Keycloak only to say what Switchyard upgrades.
You may use the logo and its variants unchanged to refer to Switchyard, for example in posts, talks and slides.
Don't change it, don't use it for another project or product, and don't use it to suggest that the Keycloak project, the Cloud Native Computing Foundation or The Linux Foundation endorses your product or service.
The files are under the Apache License 2.0 like the rest of the repository; that license grants no rights to use the name or the logo as a mark, so these terms cover that use.

## License

The repository is under the [Apache License 2.0](LICENSE.txt), except the slides in [`docs/slides/`](docs/slides/LICENSE.md), which are under [Creative Commons Attribution 4.0 International (CC BY 4.0)](https://creativecommons.org/licenses/by/4.0/).
