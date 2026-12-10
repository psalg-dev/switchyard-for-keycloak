# Operations guide

This guide is for three readers: the administrator who installs Switchyard and runs an upgrade, the on-call SRE who watches the migration window, and the migration consultant who runs upgrades for many customers and hands each one over.
It covers one upgrade: `BLUE` runs the current version, `GREEN` the new one on a clone of `BLUE`'s database, and the proxy in front of both switches traffic between them and back.

Read [How Switchyard works](#how-switchyard-works) first, then follow the [checklist](#checklist), which links each step to its details.
On call, start at the [runbook](#runbook).
To try the procedure before production, run the [Compose example](../examples/compose/README.md), which uses TLS everywhere, or the [developer sandbox](sandbox.md); their helper scripts send the same requests as the commands below.
The [reference](reference.md) lists every option, endpoint, status field and log message, the [architecture guide](architecture.md) explains how Switchyard works inside Keycloak and the proxy, and the [threat model](threat-model.md) what it protects against.
Forward the page [for application owners](applications.md) to the teams whose applications log in through Keycloak; it tells them what they may notice and what they must not change during the migration window.

Switchyard aims at minor and major upgrades of Keycloak, with a rollback to the version you started from.
Between patch releases, Keycloak's own rolling update may already be enough: when `kc.sh update-compatibility check` allows a rolling update and you need no rollback with the sessions kept, you don't need Switchyard.

## How Switchyard works

Everyone who runs or watches an upgrade needs these few ideas; each step of the checklist follows from them, and they help with a case this guide does not list.

With the proxy route, the default and the route of every switch, the nodes send their changes to the proxy, which applies them on the other cluster:

```mermaid
flowchart TB
    clients["Browsers and applications"]
    operator["Operator"]

    subgraph proxy["Switchyard proxy, one instance"]
        direction LR
        public["public port 8443"]
        management["management port 9000"]
    end

    subgraph green["GREEN cluster"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database,<br/>a clone of BLUE's")]
        greenNodes --- greenDb
    end

    subgraph blue["BLUE cluster"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    clients -- "HTTPS" --> public
    operator -- "status, cutover,<br/>capture, route" --> management
    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    management <-- "changes, capture state,<br/>node reports" --> blueNodes
    management <-- "changes, capture state,<br/>node reports" --> greenNodes
```

With the direct route, which you can choose while no switch runs, the nodes send their changes to the other cluster themselves:

```mermaid
flowchart TB
    clients["Browsers and applications"]
    operator["Operator"]

    subgraph proxy["Switchyard proxy, one instance"]
        direction LR
        public["public port 8443"]
        management["management port 9000"]
    end

    subgraph green["GREEN cluster"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database,<br/>a clone of BLUE's")]
        greenNodes --- greenDb
    end

    subgraph blue["BLUE cluster"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    clients -- "HTTPS" --> public
    operator -- "status, cutover,<br/>capture, route" --> management
    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    management <-- "capture state,<br/>node reports" --> blueNodes
    management <-- "capture state,<br/>node reports" --> greenNodes
    blueNodes <-- "changes" --> greenNodes
```

In both, the proxy reaches each cluster on one URL, a load balancer in front of that cluster's nodes, and a load balancer or ingress may sit in front of the public port.

- **Two clusters, two databases.**
  `BLUE` and `GREEN` are separate Keycloak clusters, each with its own database and its own Infinispan, and they share no cluster traffic.
  With the direct route, each node sends its changes to the other cluster's URL over HTTPS, and nothing else passes between them.
  `GREEN` starts on a clone of `BLUE`'s database and migrates it to the new version; Keycloak migrates a database only forward, so `BLUE` keeps running on its own database, ready for a rollback.
- **One proxy in front.**
  Users, applications, administrators and the admin console reach Keycloak only through the proxy's public port.
  The proxy's mode decides which cluster serves them, and the proxy reaches each cluster on one URL, a load balancer in front of that cluster's nodes.
- **The same users and sessions on both.**
  After each Keycloak transaction that changes users, sessions or a few short-lived records, the Switchyard extension on that node sends the change as a batch to the other cluster, usually before the user's request completes.
  With the proxy route, the default, the node sends the batch to the proxy, which applies it on the other cluster; with the direct route, which you choose, the node sends it to the other cluster's URL itself, see [The route of replication](#the-route-of-replication).
  The clone gives both clusters the same keys and the same realm configuration, and both use the same public hostname, so a session, a token or a cookie from one cluster works on the other.
- **The freeze.**
  Switchyard replicates users and their sessions, not the realm configuration, so realm settings, clients, roles, groups, flows and keys stay frozen during the migration window, from the clone until you no longer need the rollback.
  While Switchyard records, the proxy refuses such edits through it, see [The freeze](#the-freeze).
- **Recording and sleeping.**
  The extension captures and sends changes only while Switchyard records; while it sleeps, it adds no overhead.
  You wake it before you clone `BLUE`'s database, so every change after the clone reaches `GREEN`.
  Between upgrades, it can stay installed asleep.
- **The queue.**
  Until `GREEN` runs and is ready, the proxy keeps the changes for it in a queue in memory, and delivers them in order once `GREEN` is ready.
  A pending batch is only delayed.
  A restart of the proxy loses its queue.
- **The outbox.**
  On Keycloak 26.7 and later, a node keeps a change that it cannot send, to the proxy or directly, in its cluster's database, and the cluster's nodes send it again until it arrives, see [The outbox](#the-outbox).
  On Keycloak 26.6, such a change is only logged, and it is lost until you resync its users from the active cluster, which sends their current state.
  A change that the other cluster refuses to apply, for example because a role it names does not exist there, is lost on every version until you fix the cause and resync.
- **Draining.**
  A login in progress and an authorization code exist only on the cluster that started them, because Keycloak keeps them in memory and Switchyard does not replicate them.
  So a request for the other cluster's mode starts a drain: new requests go to the new cluster, while the logins that started on the old one finish there, and when the drain time has passed the proxy switches by itself.
  The proxy refuses a switch to a cluster that is not ready, has pending batches or does not record.

The [architecture guide](architecture.md) explains each of these in depth.

## Supported versions

Each Switchyard release supports upgrades between the Keycloak versions on the page [Supported Keycloak versions](supported-versions.md), with the rollback to the version you started from; the page also lists the upgrade paths that CI tests, and the release notes on GitHub repeat it.
A patch release of a supported minor release works too; the [preflight check](#the-preflight-check) warns about a minor release that no test covers.

Both clusters run the same Switchyard version; to change it, see [Upgrade Switchyard](#upgrade-switchyard).

## Checklist

This is the one path through an upgrade, in the order you act, from installing the extension to removing Switchyard.
Each step says how to check that it worked, and links to its details.
The [Compose example](../examples/compose/README.md#walkthrough-an-upgrade-and-a-rollback) walks through the same steps with `curl`.

1. **Check the preconditions**: one URL per cluster behind a load balancer that routes only to ready nodes, the freeze, TLS, and a queue large enough for the time a clone takes.
   Check: each item of [Preconditions](#preconditions) holds for your deployment.
2. **Block the extension's endpoints** in every load balancer that reaches Keycloak without the proxy, before any node starts with the extension, see [Block the extension's endpoints](#block-the-extensions-endpoints).
   Check: `/realms/master/switchyard/capture` answers `404` or `403` from outside, below the context path if Keycloak has one.
3. **Install the extension asleep** on every node of the running cluster, here `BLUE`, with its [start options](#start-keycloak-with-the-extension), and restart the nodes one at a time; keep your current `--proxy-headers` setting for now.
   Every node needs the extension before Switchyard wakes, because a node without it does not capture its writes.
   With Keycloak's [metrics](#metrics) on, the nodes count what they would send, so you can size the queue from your traffic before you wake Switchyard.
   Check: no node logs a `WARN` or `ERROR` line from `org.keycloak.switchyard` at startup, and `/realms/master/switchyard/capture` answers `401` without the secret on the cluster's URL from the proxy's network.
4. **Start the proxy** in mode `BLUE`, with a [state file](#the-state-file) on a persistent volume, [put it in the traffic path](#put-the-proxy-in-the-traffic-path), and restart `BLUE`'s nodes one at a time with `--proxy-headers` set to the proxy's `switchyard.proxy-headers`, only if their setting differs.
   Check: the [status](#cutover) shows `mode` `BLUE`, `BLUE` `ready`, its `switchyardVersion` equal to `proxyVersion`, and its capture `state` `SLEEPING`; a login through the public URL works.
5. **Wake Switchyard** with the capture state `RECORDING`, and wait until the status shows that all nodes record, see [Wake before an upgrade](#wake-before-an-upgrade).
   Check: the status shows `capture` `RECORDING`, and `BLUE`'s capture `state` `RECORDING` with an `ageMillis` larger than its `refreshIntervalMillis`.
6. **Clone `BLUE`'s database and start `GREEN`** on it, with the extension and the cluster name `GREEN`, see step 2 of the [cutover procedure](#cutover).
   Check: the status shows `GREEN` `ready`, with its `keycloakVersion` the new version, `pending` `0` and `failed` `0`, and both clusters' `capture.outbox` with `pending` and `deadLetters` `0`.
   Optionally, choose the [direct route](#the-route-of-replication) now, so a restart of the proxy until the switch loses no change.
7. **Switch** by requesting the mode `GREEN`; the mode becomes `DRAINING_TO_GREEN` for the drain time, and the proxy then switches by itself.
   Check: the status shows the mode and `cutover`; new logins reach `GREEN`.
8. **Wait for the switch** to finish, or end the drain early when the logins started on `BLUE` have finished.
   Check: the status shows `mode` `GREEN`, and a refresh token issued by `BLUE` works.
9. **Watch `GREEN`**, and [roll back](#cutover) by requesting `BLUE` if needed.
   Check: `BLUE` stays `ready` with `pending` near `0` and `failed` `0`, and both outboxes without dead letters, so a rollback is possible at any time.
10. **Put Switchyard to sleep** when you [no longer need the rollback](#decide-when-to-give-up-the-rollback), see [Sleep after an upgrade](#sleep-after-an-upgrade).
    Check: the status shows `capture` and every running cluster's capture `state` as `SLEEPING`.
11. **Stop the old cluster and purge its queue**, see [Purge the queue](#purge-the-queue-of-a-cluster-that-will-not-return).
    Check: the status shows the old cluster not `ready`, with `pending` `0`.
12. **Hand over or remove**: [hand the proxy over](#hand-over-the-proxy) to the team that runs Keycloak for the next upgrade, or [remove Switchyard](#remove-switchyard).
    Check: the team that runs Keycloak monitors the proxy, or no request passes through it any more.

## Preconditions

Before you install anything, check that your deployment keeps these during the migration window, from cloning `BLUE`'s database until you stop the cluster you no longer need:

- Start `GREEN` from a database clone of `BLUE` taken after every `BLUE` node records, see [Wake before an upgrade](#wake-before-an-upgrade).
- Don't rotate, add or reprioritize realm keys; the clone shares them, so tokens from one cluster are valid on the other.
- Give both clusters the same public hostname (`--hostname`), so the token issuer and the cookies are the same.
- Keep the clocks of the proxy and of every Keycloak node in sync to within 2 seconds, for example with NTP: the proxy refuses a wake and the start of a cutover with `CLOCK_DIFFERS` while a node's clock differs from its own by more, and a cluster refuses a batch that it would apply after the time the proxy gives it, and a token issued on one cluster is checked on the other.
- Give both clusters the same user federation backends, for example the same LDAP directory, and keep them reachable from both; a user of a user federation is the same user on both clusters only if both see the same entry.
- Run periodic LDAP and user federation syncs only on the active cluster.
- Freeze structural changes: realm settings, clients, client scopes, protocol mappers, roles, groups, organizations (their settings, domains, identity provider links and groups), identity providers, authentication flows and keys.
  Switchyard replicates users, their memberships and their sessions, not the realm configuration.
  While Switchyard records, the proxy refuses these edits, see [The freeze](#the-freeze).
- Don't use **Remove imported users** or **Unlink users** of a user federation; they change users in bulk, without naming them, and the proxy refuses them while Switchyard records.
- Send all traffic through the proxy: browsers, applications on the back channel (token, introspection, userinfo, logout), the admin REST API and the admin console.
  The only exception is an [urgent edit](#an-urgent-edit-while-switchyard-records), which you make on both clusters.
- Make each write that a rule of your [rules file](#the-rules-file) opens on both clusters, as for an urgent edit.
- Don't call an endpoint of your extensions that changes data on a `GET` during the window: the proxy forwards every `GET`, and its rules apply only to `POST`, `PUT`, `PATCH` and `DELETE`, so it cannot refuse such a change.
- Change users only through Keycloak's user API, as the admin console, the admin REST API, logins and user federations do: not directly in the database, and not with an extension that writes Keycloak's user tables on its own.
  Switchyard captures only these changes; [resync](#failed-dispatches-and-resync) a user whom you changed in another way.
- Don't start a node with a realm import (`--import-realm` or `kc.sh import`) during the window; an import changes only the cluster that runs it, and a switch runs none.
- Give each cluster one URL for the proxy, a load balancer that routes only to ready nodes, see [A load balancer in front of each cluster](#a-load-balancer-in-front-of-each-cluster).
- Serve Keycloak on the same context path on both clusters, if it has one, see [Keycloak on a context path](#keycloak-on-a-context-path).
- Keep the proxy's management port and the Keycloak instances on the internal network.
- Use TLS between the components, see [TLS](#tls).
- Keep `BLUE` and `GREEN` in separate Keycloak clusters: block the cluster traffic between them with network policies, and clean the clone as step 2 of the cutover describes.
  For the [direct route](#the-route-of-replication), allow each cluster's nodes to reach the other cluster's URL over HTTPS.
- Size the proxy's queue for the time the clone and the start of `GREEN` take, see [Size the queue](#size-the-queue).

### A load balancer in front of each cluster

The proxy reaches each cluster on one URL, `switchyard.clusters.blue.url` and `switchyard.clusters.green.url`, for the traffic, for delivering batches and for reading the capture report.
Make that URL a load balancer that routes only to the nodes whose `/health/ready` answers `200`, as Keycloak's own guides set it up for any cluster, for example a Kubernetes Service with Keycloak's readiness probe.

The proxy considers a cluster ready while the extension's capture report at `/realms/master/switchyard/capture` on that URL answers `200`; Keycloak serves it only after its startup and database migration.
It delivers to a cluster and switches to it only while the cluster is ready.
A wrong secret (`401`) or a cluster without the extension (`404`) shows as not ready, and the proxy names the cause when it refuses a switch.
The proxy needs no access to Keycloak's management port, `9000` by default; only Keycloak's own probes and your monitoring use it.

### Keycloak on a context path

When Keycloak shares an ingress with other applications and has a context path of its own, such as `https://sso.example.org/my-keycloak`, use an ingress that passes the path on to the proxy.
Build the image of every node of both clusters with the same `--http-relative-path`, such as `/my-keycloak`: it is a build option, so give it to `kc.sh build`, or to the start command of a node that starts without `--optimized`.
Start every node with the public URL including the path as `--hostname`, such as `https://sso.example.org/my-keycloak`.
Add the path to both cluster URLs, such as `switchyard.clusters.blue.url=http://keycloak-blue:8080/my-keycloak`.
The proxy forwards each request's path unchanged, so it does not start when the two cluster URLs have different paths.
It routes, freezes, holds and blocks the extension's endpoints by the path below the context path, as for a Keycloak at `/`.
It applies the same rules to a request outside the context path, where Keycloak serves nothing but a redirect from `/` to the context path.

When your ingress sends `X-Forwarded-*` headers, set `switchyard.proxy-headers=xforwarded` on the proxy and `--proxy-headers=xforwarded` on Keycloak, and list the ingress in [Trusted proxies](#trusted-proxies).

Keycloak moves its management interface under the context path too, as `--http-management-relative-path` defaults to `--http-relative-path`.
Point the readiness probes and the load balancers' health checks at `/my-keycloak/health/ready` on port `9000`, and let Prometheus scrape `/my-keycloak/metrics`.
On the public port, [block the extension's endpoints](#block-the-extensions-endpoints) below the context path, and write the paths of your [rules file](#the-rules-file) without it.

An ingress that strips the context path in front of a Keycloak started with `--http-relative-path` is not supported.
The proxy does not add the path back, so Keycloak serves none of the requests.
An ingress that strips the path in front of a Keycloak at `/` works: leave the path out of the cluster URLs and out of `--http-relative-path`, and give Keycloak the public URL including the path as `--hostname`, from which it builds its URLs.
Keycloak ignores `X-Forwarded-Prefix` when its `--hostname` is a full URL, and builds its URLs from the prefix only when you start it without `--hostname`.
If the ingress sends `X-Forwarded-*` headers, set `switchyard.proxy-headers=xforwarded` and `--proxy-headers=xforwarded`, and list the ingress in [Trusted proxies](#trusted-proxies), as the proxy passes the client's address and the ingress's `X-Forwarded-Prefix` on only from a trusted proxy.

### Size the queue

The proxy queues the changes for `GREEN` from the moment you clone `BLUE`'s database until `GREEN` is ready and has caught up, so the queue must hold at least the changes made while you clone the database and start `GREEN`.
A full queue rejects further changes, which you then resync (see [Failed dispatches and resync](#failed-dispatches-and-resync)).

`switchyard.queue.max-size` counts the JSON size of the queued changes, and on disk the bytes their files take.
One MB of queue holds about:

| Change | Size | Per MB |
|---|---|---|
| Login (two batches: login and code exchange) | 4.0 KB | 250 logins |
| Token refresh | 2.0 KB | 500 refreshes |
| Logout | 0.7 KB | 1,400 logouts |
| Change to a user, such as a new password | 1.9 KB | 520 changes |

These sizes come from a session with one client and a user with a password and two realm roles.
Logins and refreshes carry only the session; a change to the user adds a batch with the user.
A login sends the session twice: once when the user has logged in, so that the other cluster knows the session before the browser follows the redirect, and once when the client exchanges the code for its tokens, which changes the session again.
Attributes, more credentials, groups, client roles and sessions with several clients make the batches larger, so plan with a margin, for example half these numbers.

One GB of queue so holds about 250,000 logins or 500,000 refreshes.
Single-use records and revoked tokens add small batches, for example for a device authorization, a used action token or a revoked token.

To estimate the time the queue can bridge, divide the limit by the rate of changes.
For example, 10 logins and 100 refreshes per second need 10 × 4.0 KB + 100 × 2.0 KB = 240 KB per second, so the default `2G` lasts about 2 hours, or 1 hour with the margin.
If your clone and the start of `GREEN` take longer, raise the limit.
To size it from your own traffic, turn on the metrics some days before and read what the nodes would send, see [Size the queue from the metrics](#size-the-queue-from-the-metrics).

#### Memory and disk

The proxy keeps the first `switchyard.queue.memory-size` of each cluster's queue in memory, `64M` by default, which lasts about 4 minutes in the example.
Beyond that, the queue of the cluster that serves no traffic spills to encrypted files in `switchyard.queue.spill-directory`, up to `switchyard.queue.max-size` for memory and files together, and the proxy reads them back as that cluster takes its batches.
The queue of the serving cluster never spills, so its limit is `switchyard.queue.memory-size`.
A cutover waits until the spill is read back, see [While a cluster is behind its spill](#while-a-cluster-is-behind-its-spill).

The files are scratch space, not persistence: the proxy deletes them when it starts, so a restart still loses the queue, see [After a proxy restart](#after-a-proxy-restart).
The container image writes them to `/home/build/spill`.
Give that directory a volume of its own, apart from the [state file's](#the-state-file), as the [Kubernetes notes](#kubernetes-notes) show; it needs no persistence, so a Kubernetes `emptyDir` with a size limit fits.
Put it on a local SSD or a fast block volume.
Avoid a network filesystem, whose writes can stall for seconds: the batches waiting to be written then reach their bound of 10,000, and the proxy rejects further batches, which you then resync.
Avoid a volume in memory, such as an `emptyDir` with the medium `Memory`, which puts the spill back into the container's memory.
Only one cluster spills at a time, and the proxy never lets the queue's memory and files together pass `switchyard.queue.max-size`, so a volume of that size suffices.
The proxy logs a `WARN` line when it starts if the directory has less free space, and the [preflight check](#the-preflight-check) warns about it at each run; the proxy refuses to start if it cannot create, empty or write the directory.
If a write fails, for example because the disk is full or the record would pass `switchyard.queue.max-size`, the proxy logs the batch's resync body and counts the batch as failed, as for a delivery that gives up.

To run without a disk, set `switchyard.queue.spill-directory` to an empty value: the proxy then keeps the whole queue in memory, bounds it by `switchyard.queue.memory-size` and ignores `switchyard.queue.max-size`, so raise `switchyard.queue.memory-size` and the heap for the time your clone takes.

#### The proxy's heap

The proxy keeps the batches in memory as Java objects with the encrypted bodies as bytes, which take about as much memory as their JSON plus the overhead of the objects.
Size its heap from about 1.6 times `switchyard.queue.memory-size` per cluster, as the limit counts the batches' JSON and the objects that hold a batch in memory take up to 1.6 times its JSON, plus about 40 MB per cluster for the batches that wait to be written to the spill, plus what the proxy needs without a queue: with the defaults, (1.6 × 64 MB + 40 MB) × 2 is about 290 MB for the queues.
The batches in the spill files take no heap: the proxy keeps only a few counters and the details of two records for each spill, however many batches the files hold.
The files don't count against the heap, but the operating system caches what the proxy writes, and in a container with a memory limit that cache counts against the limit.
Leave room in the limit beyond the heap for it, for example 1 GB; with too little, single writes stall for a few hundred milliseconds while the cache is written back, which the alert `SwitchyardSpillWriteSlow` shows.
Check the heap with the JVM's metrics while the queue is full in memory, for example `jvm_memory_used_bytes{area="heap"}` and `jvm_gc_pause_seconds`, see [Metrics](#metrics).

### Keep online sessions in the database

Keycloak 26 stores online user sessions in its database by default (the `persistent-user-sessions` feature).
Keep it that way during the migration window.
With online sessions only in memory, a clone of the database holds none of them: the other cluster has only the sessions that started or changed after you woke Switchyard, and every other user has to log in again after the switch.
Offline sessions are always in the database, so the clone holds them.
Also, with sessions only in memory, an administrator's removal of a single session and its resync request don't name the session's user, so the removal can reach the other cluster before that user's earlier changes, and the [race guard](#the-race-guard) does not protect the session.

### Clusters far from the proxy

When a cluster runs far from the proxy, as in a switchover between regions, set the extension's dispatch timeout, `--spi-events-listener--switchyard--dispatch-timeout`, on each cluster's nodes for that cluster's way to the proxy: <!-- R-DOC-35 -->

- In modes `BLUE` and `GREEN`, the proxy answers once it has queued a batch, so the dispatch timeout has to exceed the round trip between a node and the proxy and the wait for the [race guard](#the-race-guard)'s lock.
- While a switch drains, in its closing step and in its entry step, the proxy delivers each batch to the other cluster before it answers, for up to `switchyard.forward-timeout`, so the dispatch timeout also has to exceed the forward timeout, for each cluster.

Measure the round trip from a node of each cluster to the proxy's management port, for example with `curl -w '%{time_total}'`, and add a margin.
Each Keycloak request that changes users or sessions waits up to the dispatch timeout after its commit, and a dispatch that runs out of time logs `Dispatch failed for batch …` and needs a resync, so neither a short nor a long timeout comes for free.

### Refresh token rotation

Refresh token rotation (**Revoke Refresh Token** in the realm's token settings) can stay on.
Switchyard copies its state with the session to the other cluster, so it behaves as on a single cluster.
If an update is lost, the other cluster accepts the previous refresh token once more until the next refresh of that client session reaches it, or until you resync the session.

## Install asleep

The administrator installs Switchyard into the running deployment while it sleeps, without interrupting users: the extension on every node of the running cluster, here `BLUE`, then the proxy in front of it.
A sleeping extension captures nothing, sends nothing and takes no lock, so it adds no overhead; with Keycloak's [metrics](#metrics) on, it only counts what it would send; Switchyard does nothing until you [wake it](#wake-before-an-upgrade).

### Download

Each [release](https://github.com/ahus1/switchyard-for-keycloak/releases) holds:

- the Switchyard extension, `switchyard-spi-<version>.jar`, for Keycloak's `providers` directory;
- the proxy as a single file, `switchyard-proxy-<version>-runner.jar`, which you start with Java 21 or later;
- `switchyard-<version>.zip` with both JARs, the user docs, the examples, the helper scripts, the licence and the licences of the libraries the JARs bundle;
- a CycloneDX SBOM, `.cdx.json`, for each JAR and the ZIP, and a SHA-256 checksum, `.sha256`, for each file.

The pre-release [`nightly`](https://github.com/ahus1/switchyard-for-keycloak/releases/tag/nightly) holds the same files built from the latest commit on `main` that passed CI with every upgrade path and both examples; use it to check whether a bug is fixed, not in production.

Download the files with their checksums into one directory, and verify them before you install them:

```shell
sha256sum -c *.sha256
```

To build Switchyard from source, see the [contributing guide](../CONTRIBUTING.md#build-from-source).

### The container image

The proxy is also a container image, `quay.io/ahus1/switchyard`, for `amd64` and `arm64`:

- `<version>`, such as `0.1.0`, the latest build of that release; it moves when a respin rebuilds the release on a newer base image;
- `<version>-<n>`, the `n`-th respin of that release, which never moves;
- `latest`, the highest release;
- `nightly`, the snapshot of the pre-release `nightly`.

The image runs the proxy JAR of the release on the Red Hat Hardened Image `registry.access.redhat.com/hi/openjdk:21-runtime`, as the user `65532`.
Its labels name the commit, the version and the digest of the base image it was built on.

### Add the extension to the Keycloak image

Add the extension to your Keycloak image with one pinned line, which the build caches:

```dockerfile
FROM quay.io/keycloak/keycloak:26.6.4
ADD --checksum=sha256:<sum> https://github.com/ahus1/switchyard-for-keycloak/releases/download/v<version>/switchyard-spi-<version>.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true
```

`<sum>` is the first word of the release's `switchyard-spi-<version>.jar.sha256`.
The builder downloads the JAR, refuses it if the checksum differs, and reuses the layer until you change the line; `ADD --checksum` needs Docker with BuildKit or another builder that supports it.
Your own provider JARs go into the same directory, next to the extension.

Without a custom image, copy the JAR into Keycloak's `providers` directory and run `kc.sh build`, or start without `--optimized`.

### Start Keycloak with the extension

Start every node of a cluster with the same options; only the cluster name, the database and the node's certificate differ between `BLUE` and `GREEN`:

```shell
export KC_DB_PASSWORD=…
export KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET=…
export KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY=…
bin/kc.sh start --optimized \
  --hostname=https://keycloak.example.com \
  --proxy-headers=forwarded \
  --https-certificate-file=/certs/kc-blue.pem --https-certificate-key-file=/certs/kc-blue-key.pem \
  --truststore-paths=/certs/switchyard-ca.pem \
  --db-url=jdbc:postgresql://db-blue:5432/keycloak --db-username=keycloak \
  --spi-events-listener--switchyard--cluster=BLUE \
  --spi-events-listener--switchyard--proxy-url=https://switchyard-proxy:9000 \
  --spi-events-listener--switchyard--peer-url=https://keycloak-green.internal:8443
```

- Set `--hostname` to the proxy's public URL, the same on both clusters, so the token issuer and the cookies are the same.
- Set `--proxy-headers` to the type of headers that the proxy sends, its option `switchyard.proxy-headers`: `forwarded`, the default, for the standard `Forwarded` header, or `xforwarded` for the `X-Forwarded-*` headers.
  Keycloak then takes the client's address, protocol and host from them; with a type that does not match, it sees the proxy as the client and builds its URLs from the cluster's own address.
  If your nodes run with `--proxy-headers=xforwarded` behind a load balancer today, set `switchyard.proxy-headers=xforwarded` too, and they need no restart for the proxy.
  Keycloak trusts these headers from whoever reaches it, so when you install the extension, keep your current `--proxy-headers` setting, and change it only when you [put the proxy in the traffic path](#put-the-proxy-in-the-traffic-path), unless the load balancer in front of Keycloak already sets or overwrites the headers of the new type.
- `--https-certificate-file` and `--https-certificate-key-file` set the certificate that the proxy checks on the cluster's URL, see [TLS](#tls).
- `--truststore-paths` adds the authority of the proxy's management port and of the other cluster's URL, which the extension calls.
- `--spi-events-listener--switchyard--peer-url` is the other cluster's URL, here `GREEN`'s on a node of `BLUE`, and `BLUE`'s on a node of `GREEN`: a load balancer in front of the other cluster's ready nodes, as the proxy uses it, with Keycloak's relative path if it has one, never the proxy.
  The nodes check that they reach it, and send their changes to it once you choose the [direct route](#the-route-of-replication); without it, the proxy refuses the direct route, and everything else works as before.
- `--health-enabled=true`, a build option in the image above, serves `/health/ready` on Keycloak's management port for the cluster's load balancer and Keycloak's own probes; the proxy does not use it.
- Pass the shared secret, the encryption key and the database password as environment variables, not as options, which process listings show.

The reference lists [all options of the extension](reference.md#options-of-the-extension) with their defaults; as environment variables, they are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.
Without the cluster, the URL or the secret, the extension logs one `WARN` at startup, captures nothing and rejects every apply request.
Without a valid encryption key, it logs one `ERROR` that names the option, and does the same.

The event listener `switchyard` is global: it captures the changes of every realm, including `master`, as soon as the extension is configured, so you don't enable it per realm.
Don't add it to a realm's event listeners; Keycloak rejects a realm's events configuration that names a global listener.

The extension also wraps five Keycloak providers to see every change to users, single-use records and revoked tokens, also those without events, and the events that Keycloak stores.
Don't select a provider for these with an option such as `--spi-user--provider`; Keycloak then bypasses the wrapper, and the extension warns at startup, see [Custom extensions](#custom-extensions).

Restart the nodes one at a time, as for any rolling update; Keycloak loads providers only at startup.
The nodes sleep, as on every new installation.
[Block the extension's endpoints](#block-the-extensions-endpoints) before the first node starts with the extension.

### The shared secret

One shared secret guards the calls between the extension and the proxy in both directions, and your calls to the proxy's management endpoints.
It has at least 32 bytes in UTF-8, or the proxy and Keycloak refuse to start.
Generate it, for example with `openssl rand -hex 32`, and give the same value to the proxy as `SWITCHYARD_SECRET` and to every node of both clusters as `KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET`.
Keep it in your secret store, and pass it as an environment variable, never as a command-line option, which process listings show.
Changing it needs a restart of the proxy and of every Keycloak node. <!-- L-15 -->
A request with a missing or wrong secret logs a `WARN` line with the caller's address, in the proxy or on the Keycloak node it reached, at most once per address and minute.

The proxy logs every cutover, sleep, wake and purge, done or refused, with the caller's address and the old and the new state, so the log shows who changed what.

### The encryption key

The extension encrypts the body of each change with AES-256-GCM under a key that both clusters share and the proxy never sees.
The proxy stores and forwards the encrypted bodies as it receives them, and the other cluster decrypts them before it applies anything.
An altered body, or a change moved to another batch or realm, fails to decrypt there, and the other cluster applies none of the batch.

Generate a key, for example with `openssl rand -base64 32`, and give the same key to every node of both clusters as `KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY`, or as the option `--spi-events-listener--switchyard--encryption-key`.
Don't give it to the proxy.
Keep it like the shared secret, in your secret store; Switchyard writes it nowhere, not to the database, the logs or the status.
Each batch names its key by a key ID, the first 16 hex characters of an HMAC-SHA256 of the text `switchyard-key-id` with the key, which reveals nothing about the key:

```shell
printf %s switchyard-key-id | openssl dgst -sha256 -mac HMAC -macopt hexkey:$(printf %s "$KEY" | base64 -d | od -An -tx1 | tr -d ' \n') | sed 's/.* //' | cut -c1-16
```

If the clusters have different keys, every batch fails on the other cluster.
The proxy counts them as failed in the status and logs `Cluster … rejected batch …` with the reason and the body to resync them, and the other cluster logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.ApplyResource] (executor-thread-1) Rejected batch 6f1c… from BLUE for realm switchyard with keyId 999b9b677e9863fd at item 0: the batch is encrypted with key 999b9b677e9863fd, not with key 2a41c0e8d7b35f60
```

Give both clusters the same key, restart the nodes with the wrong one, and resync the users and sessions of the failed batches, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.
A rejection at an item other than the key check, for example `the item's type or clear fields do not match its body`, means that something between the clusters changed the batch.
To change the key, see [Rotate the encryption key](#rotate-the-encryption-key).

### Start the proxy

The proxy is a Quarkus application; each option is a property or an environment variable.
Set at least the shared secret and the URLs of both clusters; the reference lists [all options of the proxy](reference.md#options-of-the-proxy) with their defaults.
With the container image, mount a persistent volume, writable by the user `65532`, at the [state directory](#the-state-file) `/home/build/data`, and pass the options as environment variables:

```shell
docker run -d --name switchyard-proxy -p 8443:8443 -p 9000:9000 \
  -v switchyard-state:/home/build/data -v /etc/switchyard/certs:/certs:ro \
  --env-file /etc/switchyard/proxy.env \
  -e SWITCHYARD_CLUSTERS_BLUE_URL=https://keycloak-blue.internal:8443 \
  -e SWITCHYARD_CLUSTERS_GREEN_URL=https://keycloak-green.internal:8443 \
  -e QUARKUS_HTTP_SSL_CERTIFICATE_FILES=/certs/proxy.pem -e QUARKUS_HTTP_SSL_CERTIFICATE_KEY_FILES=/certs/proxy-key.pem \
  -e QUARKUS_HTTP_INSECURE_REQUESTS=disabled \
  -e QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES=/certs/proxy.pem -e QUARKUS_MANAGEMENT_SSL_CERTIFICATE_KEY_FILES=/certs/proxy-key.pem \
  -e JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/certs/truststore.p12 -Djavax.net.ssl.trustStorePassword=…' \
  quay.io/ahus1/switchyard:<version>
```

`/etc/switchyard/proxy.env` holds the line `SWITCHYARD_SECRET=…`, readable only by the user who starts the container, so the secret appears neither in the command line nor in your shell's history.
A named volume takes the owner of the image's directory; a directory on the host must belong to the user `65532`.

Without the image, start the JAR with the same variables, for example `java -jar switchyard-proxy-<version>-runner.jar` with `SWITCHYARD_SECRET` exported from your secret store.

The public port serves all traffic to Keycloak, except the extension's own paths, for which it answers `404`: `8080` for HTTP, and `8443` for HTTPS once you set a certificate.
The management port, `9000`, serves the ingestion endpoint for the extension, the status, cutover, capture and purge endpoints for you, each with the shared secret as a bearer token, and the [status page](#the-status-page); the reference lists [the endpoints](reference.md#endpoints-of-the-proxy) with their answers.
Expose the management port and the Keycloak instances only on the internal network.

### Put the proxy in the traffic path

1. Start the proxy with a [state file](#the-state-file) on a persistent volume, in mode `BLUE`, the default of `switchyard.initial-mode`.
2. Point your public load balancer or DNS name at the proxy's public port instead of at `BLUE`'s nodes.
   A load balancer that stays in front keeps clients' addresses, if you list it as a [trusted proxy](#trusted-proxies), and the proxy forwards each request to `BLUE` as before.
3. If `BLUE`'s nodes run with a `--proxy-headers` setting other than the proxy's `switchyard.proxy-headers`, or without one, restart them one at a time with the proxy's type, so Keycloak takes the client's address from the proxy's headers; if the setting matches, they need no restart.

None of these steps interrupts users.
The proxy can now stay in place; `GREEN` does not exist yet, so the status shows it as not ready and unreachable.

### Block the extension's endpoints

The extension adds endpoints to Keycloak's public port: the apply, capture and preflight endpoints at `/realms/*/switchyard/…`, which the proxy calls with the shared secret, and the resync endpoint at `/admin/realms/*/switchyard/…` for administrators.
The proxy's public port answers `404` for them, but a client that reaches Keycloak without the proxy can try them with a stolen secret, see [Bypassing the proxy](threat-model.md#tm-3-bypassing-the-proxy) in the threat model.

In every load balancer or reverse proxy in front of Keycloak's public port that clients can reach without the Switchyard proxy, block `/realms/*/switchyard` and `/admin/realms/*/switchyard` and everything below them.
Match the path after percent-decoding and normalization, as Keycloak resolves it, and expose Keycloak only through that load balancer or the proxy.
With Keycloak on a [context path](#keycloak-on-a-context-path), such as `/my-keycloak`, block `/my-keycloak/realms/*/switchyard` and `/my-keycloak/admin/realms/*/switchyard` instead.
Add the rule before the first node starts with the extension; it covers the time while you install the extension before you add the proxy, and the time after you take the proxy out of the traffic path.
Don't block these paths on the cluster's URL that the proxy uses on the internal network: the proxy delivers batches and reads the capture report and the preflight facts there, and you send resync requests there.

### The status page

The management port serves a status page at `/` for a browser, which refreshes itself and follows the browser's light or dark mode.
It shows the mode, the desired capture state and, for each cluster, whether it is ready, its capture state, its pending batches and a verdict:
`OK`, `Attention` for pending batches or a capture state that differs from the desired one, or `Problem` for a cluster that is not ready while it is needed, for batches it could not apply, or for an extension from another Switchyard release than the proxy.
A second table counts, for each cluster, the batches delivered, in flight, failed and rejected, the items dropped because a logout supersedes them, the requests held and the holds that timed out, and shows how long ago the proxy accepted the oldest pending batch.
An advice section lists the next steps for the current state, what blocks each and the command to copy; the status JSON lists the same steps in `advice`.
The page names no causes, IDs, realms or versions; the [status JSON](#cutover) and the proxy's log do.

By default the page needs no credentials, and it shows the clusters' internal URLs and that an upgrade is underway, so whoever reaches the management port can read it; keep the port on the internal network, see [the status page without credentials](threat-model.md#tm-17-the-status-page-and-the-metrics-without-credentials) in the threat model.
Set `switchyard.status.require-secret` to `true` to show the page in full only to a request with the shared secret as a bearer token; any other request sees only the name Switchyard, the logo and that the proxy runs.
A browser cannot send the header by itself, so use it with a tool that adds the header, such as `curl`, or a proxy in front of the management port.

### Health and shutdown

The management port serves `/q/health/ready`, `/q/health/live` and `/q/health/started` without the shared secret, for a load balancer's health check or Kubernetes' probes.
The readiness says whether the proxy has read its state file and serves public traffic; it does not say whether the clusters are ready, so a cluster that is down does not take the proxy out of the load balancer.

When the proxy is asked to stop, for example with `SIGTERM`, it reports not ready and keeps serving for 5 seconds, so the load balancer or the Kubernetes Service stops sending it traffic.
It then stops accepting connections and lets the requests in flight finish, for at most 20 seconds, before it stops.
Both fit within Kubernetes' default grace period of 30 seconds; set `QUARKUS_SHUTDOWN_DELAY` and `QUARKUS_SHUTDOWN_TIMEOUT` to change them, and give the load balancer a health check interval shorter than the delay.

### Trusted proxies

The proxy sends each cluster the client's address, protocol and host in the headers of the type that `switchyard.proxy-headers` sets, and removes the forwarding headers of both types that it receives:

- `forwarded`, the default: one `Forwarded` header with `for`, `proto` and `host`.
- `xforwarded`: `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, and `X-Forwarded-Prefix` when a trusted proxy sent one, from which Keycloak builds its URLs when it runs without `--hostname` behind a load balancer that strips a path prefix.

The same option sets the type that the proxy reads from a trusted proxy; it must match Keycloak's `--proxy-headers`, see [Start Keycloak with the extension](#start-keycloak-with-the-extension).
By default, the client is the peer of the connection.
When a load balancer or an ingress controller in front of the proxy terminates the connection, list it as a trusted proxy, so that Keycloak sees the user's address and not the load balancer's:

```properties
switchyard.trusted-proxies=10.0.0.0/24,192.168.10.5
switchyard.proxy-headers=xforwarded
```

This example is for a load balancer that sends `X-Forwarded-*` headers.
The default, `forwarded`, reads the standard `Forwarded` header instead; then `switchyard.trusted-proxies` alone is enough.

The proxy then takes the client from the headers of the configured type, walking the `for` or `X-Forwarded-For` values from right to left to the first address that is not a trusted proxy.
It takes the protocol and host from the same `Forwarded` element, or from the last `X-Forwarded-Proto` and `X-Forwarded-Host` values, with `X-Forwarded-Port` replacing the host's port and `X-Forwarded-Ssl: on` setting the protocol to `https`, as Keycloak reads them.
If the headers are missing or malformed, it uses the peer, as for an untrusted one.
List only proxies that overwrite or append these headers, because a client can send them itself.

### The state file

The proxy keeps its mode and the desired capture state in `switchyard-state.json` in `switchyard.state.directory`, `data` relative to its working directory by default, and `/home/build/data` in the image.
A restarted proxy routes to the cluster you last chose.
The file holds a format version, the mode, the capture state, and the time and source of the last change; it holds no queue, no `seqId` and no secret.
The directory holds only this file and its temporary file, so mount it from a persistent volume, writable by the proxy's user only.

- The proxy writes the file before it acts on a cutover or a capture change; if it cannot, it logs a `WARN`, keeps its state, and answers the request with `503` and the cause, see [A full state volume](#a-full-state-volume).
- At startup, the proxy creates the directory if needed, and refuses to start with an `ERROR` if it cannot write there, or if the file cannot be read or has an unknown format version.
- Without a file, as on the first start, the proxy starts in `switchyard.initial-mode`, and takes the capture state from what the clusters report: `RECORDING` if any cluster records.
- The Quarkus `dev` and `test` profiles keep the state only in memory, unless `switchyard.state.enabled` is set to `true`.

## Sleeping and recording

Switchyard records only during an upgrade, and sleeps the rest of the time; the administrator wakes it before the clone and puts it to sleep after the upgrade.
While it sleeps, the extension captures nothing, sends no batches and takes no lock, so it adds no overhead; it still applies the batches it receives.
With Keycloak's [metrics](#metrics) on, it counts the items it would send, which costs no time that a login shows.
While it records, it captures every change and sends it to the other cluster, through the proxy or [directly](#the-route-of-replication).

You set one capture state for both clusters through the proxy.
Every running node follows it within a second, and at the latest within the capture refresh interval.
Each node reports its capture state to the proxy, and the status shows how many nodes of each cache cluster record; the advice tells you when all of them do, or, for nodes without a cache cluster, when one capture refresh interval has passed.
On an orderly stop, a node attempts to remove its report from the proxy; if that message is lost or an earlier report arrives later, the proxy applies its existing silent-node and membership rules instead.
The proxy refuses a cutover while a node that the reports of either cluster list does not record, or has not reported for two capture refresh intervals.
A cluster keeps its capture state across restarts, and a cluster started on a clone of another cluster's database starts in that cluster's capture state, so it records from its first request if the other cluster recorded.
A new installation sleeps until you set the capture state through the proxy.

The commands below use the variables `MANAGEMENT_URL` and `SWITCHYARD_SECRET` of [Cutover](#cutover).
Set the capture state:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"state":"RECORDING"}' "$MANAGEMENT_URL/q/switchyard/capture"
```

The proxy writes the state to its [state file](#the-state-file), sends it to both clusters, and answers `200` with what each cluster reports.
A cluster that is not running gets the state when it starts, because the proxy keeps sending it until the cluster confirms it.
The proxy answers `409` while the mode is draining, and `503` if it cannot write its state file, in which case nothing changes.
The status shows the desired capture state as `capture`, and for each cluster what it reports under `targets.<cluster>.capture`, including its `state` and how long ago it was set in `ageMillis`; see [the status JSON](reference.md#the-status-json).
Each node logs `Switchyard on this node of BLUE is now RECORDING` when its state changes.
When a node of a cluster on Keycloak 26.7 or later receives `SLEEPING`, it deletes the cluster's [outbox](#the-outbox) entries, dead letters included, and logs `Switchyard on BLUE deleted 3 outbox entries, as it sleeps now` when there were any, so a clone made while Switchyard sleeps carries none.
While you still need the other cluster, for example for a rollback, put Switchyard to sleep only when both outboxes are empty, because the other cluster never receives the deleted changes.

### Wake before an upgrade

The [timeline](reference.md#the-status-json) records each change of mode and capture state with the caller's address, each change of the [rules file](#the-rules-file), and each start and graceful stop of the proxy while Switchyard records or a drain is open, and is the report of a migration.
Before each new migration, hand the last one's timeline to whoever signs it off, then clear it, so the new timeline holds only the new migration: <!-- R-DOC-37 -->

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status" > last-migration.json
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/timeline/clear"
```

1. Check that every node of the running cluster, here `BLUE`, runs the extension; a node without it does not capture its writes.
   Check the unknown writes that the proxy counted while Switchyard slept, and add rules for them, because the proxy refuses them once Switchyard records, see [Find unknown writes while Switchyard sleeps](#find-unknown-writes-while-switchyard-sleeps).
2. Set the capture state `RECORDING` while only `BLUE` runs.
3. Wait until the status shows `BLUE`'s capture `state` as `RECORDING` with an `ageMillis` larger than its `refreshIntervalMillis`.
   By then, every healthy node of `BLUE` records, also one that missed the change.
   The wait also lets requests and background tasks that started while `BLUE` slept finish, because a node captures only the changes it makes while it records.
   Don't run long tasks, such as a large partial import or a user federation sync, while you wake Switchyard, or wait until they finish before you clone.
4. Clone `BLUE`'s database and start `GREEN` on it, as step 2 of the [cutover procedure](#cutover) describes.
   `GREEN` starts in `BLUE`'s capture state and records from its first request.
   The batches that the proxy queued for `GREEN` since you woke Switchyard bring `GREEN` up to date with the changes the clone does not hold, so don't purge them.

The proxy refuses a request that starts a switch while either cluster does not report `RECORDING`.

### The preflight check

The preflight check reads what both clusters report, and what the extension reads from each database, and lists what could surprise you during the upgrade.
The proxy runs it before every wake and before every request that starts a switch, and you run it any time with `POST /q/switchyard/preflight` and the shared secret as bearer token.
The status JSON and the status page show the result of the last run with its time and the next step of each finding; the page never runs a check.
Three findings refuse the wake or the cutover: a node whose extension comes from another Switchyard release than the proxy, a node whose clock differs from the proxy's by more than 2 seconds, and, for a cutover, a node that does not record.
On the direct route, preflight also compares the clocks of all live nodes: it refuses when the largest difference exceeds half the smallest reported `direct-apply-window`, or when any live node does not report that window.
Synchronize the nodes' clocks, update the extension so every node reports its window, or choose the proxy route.
Every other finding is a warning that blocks nothing; read it, and decide whether it applies to your upgrade.
The [reference](reference.md#preflight-checks) lists the checks.

## The route of replication

The extension sends the changes of a recording cluster to the other cluster on one of two routes, which you choose on the proxy for both clusters:

- **`proxy`**, the default: each node sends its batches to the proxy, which queues them and delivers them in order.
  The queue keeps the changes for a cluster that is not running yet, such as `GREEN` before it starts, and a restart of the proxy loses it. <!-- L-4 -->
- **`direct`**: each node sends its batches to the other cluster's URL, its `peer-url`, and the proxy carries no changes while the mode is `BLUE` or `GREEN`.
  An unplanned restart of the proxy then loses no change, as long as its queue was empty; public traffic still stops until the proxy runs again.
  On Keycloak 26.7 and later, a change that a node cannot send directly waits in its cluster's [outbox](#the-outbox) until the other cluster takes it; it never goes to the proxy instead, where it could overtake a newer change.

Choose the direct route once both clusters run and are ready:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"route":"direct"}' "$MANAGEMENT_URL/q/switchyard/route"
```

The proxy accepts `direct` only while both clusters are ready and every node of both reports that it reaches the other cluster.
Otherwise it answers `409` with `ROUTE_NOT_READY` and names each cluster that is not ready, each node named by a live cache view or the shared database that has no report, and each node that does not reach the other cluster, for example because it has no `peer-url` or its call fails a TLS check.
Check the named nodes and their `peer-url`, wait for their next reports or for the cluster's view and database to reflect nodes that have left, and request again.
It writes the chosen route to its [state file](#the-state-file) and switches the nodes in two steps, so that no batch in its queue arrives after a newer direct send of the same user or session: <!-- R-PRX-114 -->

1. It delivers each new batch before it answers the node, and keeps the nodes on the proxy route until neither cluster's queue has a batch.
2. It then sends the direct route to both clusters, and answers once every live node reports it, usually within a second.

It answers `200` with the route, and logs `Route change by 10.0.0.5: PROXY -> DIRECT`.
If the queues do not empty or the nodes do not report the direct route within 10 seconds, it keeps the proxy route and answers `409` with `QUEUE_NOT_EMPTY` and the batches of each queue, or `ROUTE_NOT_CONFIRMED` and the nodes it waited for; check the status for failed batches and for the nodes, and request again.
While it waits, it refuses another choice of the route and a switch with `ROUTE_CHANGE_RUNNING`.
Return to the proxy route the same way, with `{"route":"proxy"}`, which the proxy always accepts at once; until every live node reports the proxy route, the proxy delivers each batch before it answers, as some nodes may still send directly.
The proxy never changes the chosen route by itself, but it has the nodes send to it during a drain, see [The route in a drain](#the-route-in-a-drain).
The status shows the chosen `route`, and for each node the route it uses and whether it reaches the other cluster; the status page shows the same without node names.

Before you choose the direct route:

- Set each node's `peer-url` to the other cluster's URL, see [Start Keycloak with the extension](#start-keycloak-with-the-extension).
- Let the nodes trust the other cluster's certificate, see [TLS](#tls), and let your network allow the HTTPS calls between the clusters, while it still blocks their cluster traffic.
- Keep the nodes' clocks in sync: a node gives each direct batch a deadline, the time of the send plus `direct-apply-window`, `5s` by default, after which the other cluster does not apply it.
  On the direct route, the [preflight check](#the-preflight-check) refuses a wake and a cutover when the clocks of two live nodes differ by more than half the smallest `direct-apply-window`.
- On Keycloak 26.6, which has no outbox table, a direct send that fails is only logged with the users and sessions to resync, where the proxy route's queue would have kept the batch until the other cluster could take it. <!-- L-47 -->
  Keep the proxy route while a cluster runs 26.6, or, after the other cluster was down, resync the users in the `WARN` lines as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

When the other cluster goes down on the direct route, the nodes' sends to it fail, and on Keycloak 26.7 and later each change waits in the outbox until the other cluster is ready again; the status shows the outbox's pending entries growing, and the route stays `direct`.

### The route in a drain

A drain always carries the changes through the proxy, because only the proxy's queue knows which changes the new cluster still waits for, so it can [hold](#the-hold) a request until they arrive.
When you request a switch while the route is `direct`, the proxy first has every node of both clusters send to it, and waits, within the 10 seconds of the switch's first step, until every live node reports the route `proxy` and the outbox of both clusters is empty.
Only then does the drain start.
If that does not happen in time, the proxy refuses the switch with `409` and `ROUTE_NOT_PROXY`, or `OUTBOX_NOT_EMPTY` when an outbox did not empty, names the nodes and the entries it waited for, and returns the nodes to the direct route; fix what it names, and request again.
While the switch drains and closes, the batches pass through the proxy's queue, so a restart of the proxy in that time loses the batches in its queue, as on the proxy route.
When the switch ends, or you return to the mode you came from, the nodes return to the direct route in the same two steps as when you choose it, but without a time limit: they stay on the proxy route until both queues are empty.
A proxy that starts with the direct route in its state file has an empty queue, and sends the direct route to the nodes at once.

## The freeze

Switchyard replicates users and their sessions, not the realm configuration, so an edit to a client, a role or a realm setting on one cluster would not reach the other.
While Switchyard records, the proxy enforces this freeze for the traffic through it: it refuses the writes that Switchyard does not replicate before they reach Keycloak, so they change neither cluster. <!-- R-PRX-56 -->
While Switchyard sleeps, it forwards every write.
Traffic that bypasses the proxy, such as a script on the internal network that calls a cluster directly, is not refused, so send all traffic through the proxy, see [Preconditions](#preconditions).

### What the proxy refuses and forwards

The proxy looks only at writes, `POST`, `PUT`, `PATCH` and `DELETE`, under `/admin/` and `/realms/{realm}/`, and forwards every other request, also a `GET` of an unknown endpoint.
It sorts each write into one of three kinds, by the rules of your [rules file](#the-rules-file) first and its built-in rules second, as the [reference](reference.md#built-in-rules) describes them:

- **Open** writes change what Switchyard replicates, or nothing, and always pass: users with their credentials, role mappings, group and organization memberships, consents and identity provider links, sessions and sign-outs, logins, tokens and the account console, except its sharing of resources.
- **Frozen** writes change what Switchyard does not replicate, and are refused while Switchyard records: realm settings, clients, client scopes, roles, groups, identity providers, authentication flows, components such as user federations and keys, organizations, workflows, the user profile's configuration, dynamic client registration, SSF streams and SCIM group writes other than membership changes.
  The user-managed access (UMA) writes of users and resource servers are frozen too: the resources that users own, the permission tickets with which they share them, and the user-managed policies, through the protection API and the account console. <!-- L-26 -->
  Organization invitations are frozen, because Switchyard does not replicate them; an invitation sent before the window and accepted during it stays pending on the other cluster, which is harmless, as the membership it grants is replicated. <!-- R-PRX-55 -->
- **Unknown** writes match no rule, for example the writes to the endpoints of your own extensions, and are refused while Switchyard records, so an endpoint that the built-in rules miss cannot change one cluster only. <!-- R-PRX-57 -->

Keycloak also writes some frozen data itself while it serves a login, which no rule can refuse.
A client with a secret rotation policy gets the expiry of its secret at its first authorization or token request, on the cluster that serves it, so the two clusters can disagree on when a secret expires.
A rotation itself happens only when a client is updated or registered, which the proxy refuses.
Before the window, let each client with a rotation policy authenticate once, so the expiry exists in the database that the clone copies, or leave the policy off during the window. <!-- L-44 -->

The proxy decides on the path as Keycloak resolves it, so an encoded or dotted path cannot turn a frozen write into an open one.

### What callers see

A refused write gets `409`, or the status of its rule, and a body that says only that the change is paused, with a reference, in the format the endpoint uses for its own errors:

```json
{"errorMessage":"This change is paused while Keycloak is being upgraded; try again later or contact your administrator (reference 3f9a2c1d)"}
```

- An administrator in the admin console sees the message as an error, and the change is not made; the same edit succeeds once Switchyard sleeps.
- A user who shares a resource in the account console sees the message too.
- A resource server that creates, changes or deletes resources or permission tickets through the protection API gets `409` with `{"error":"temporarily_unavailable","error_description":"…"}`, as does a client that registers itself through dynamic client registration.
  UMA authorization keeps working, because the protection API's permission endpoint, which issues a ticket without storing it, stays open, so a resource server that creates resources as part of normal use, such as one per upload, fails during the window; keep the window short for it.

Set the message with `switchyard.freeze.message`, for example to name a contact or the end of the window.
The body names no rule, path or code, so a caller cannot learn more about your infrastructure than that a change is paused; the reference leads you to the rule in the proxy's log:

```text
INFO  [org.keycloak.switchyard.proxy.freeze.WriteGate] (vert.x-eventloop-thread-1) Refused a write with STRUCTURAL_FREEZE by the rule "POST,PUT,PATCH,DELETE /admin/realms/{realm}/clients/**": 3 refused since the last line, reference 3f9a2c1d, caller={"azp":"security-admin-console","sid":"5a7b…","verified":false}
```

The proxy logs one line per rule and minute with the count, and the caller of one refusal from the token's unverified claims.
To see each refused request with its method and path, raise the category `org.keycloak.switchyard.proxy.freeze.WriteGate` to `DEBUG`.
The status JSON counts the refused writes per code since Switchyard last woke under `writes.refused`, and the status page shows the counts.

### Find unknown writes while Switchyard sleeps

The built-in rules know Keycloak's own endpoints, not those of your extensions, such as a realm resource provider or an admin realm resource provider.
While Switchyard sleeps, the proxy forwards an unknown write, counts it under its key, its method and path up to the provider's segment, and warns when the cluster did not answer `404` or `405`:

```text
WARN  [org.keycloak.switchyard.proxy.freeze.WriteGate] (vert.x-eventloop-thread-1) Forwarded an unknown write "POST /admin/realms/{realm}/my-extension/…" while Switchyard sleeps: 12 since the last line, caller={"azp":"my-app","sid":"…","verified":false}; add a rule for it to the rules file before waking Switchyard
```

So keep the proxy in the traffic path asleep for a while before an upgrade, long enough for your applications' usual writes, and before you wake Switchyard:

1. Read `writes.unknown` of the [status JSON](reference.md#the-status-json), the keys with their counts since the proxy started, and the warnings of the [preflight check](#the-preflight-check), which names these keys and every realm or admin realm resource provider of a node that no rule covers.
2. Decide for each endpoint whether its writes change only users and sessions, which Switchyard replicates, or data that only the cluster that receives the write keeps.
3. Add an open rule for the first and a frozen rule for the second to the rules file, and reload it.

While Switchyard records, an unknown write is refused with `409` and logged at `WARN` as `Refused an unknown write "…"`, counted under the code `UNKNOWN_WRITE`.

### The rules file

Set `switchyard.rules-file` to a YAML file that the proxy can read, for example from a mounted volume or a Kubernetes ConfigMap, to classify writes that the built-in rules do not know, or classify differently:

```yaml
rules:
  - path: /realms/{realm}/my-extension/**
    methods: [POST, PUT]
    category: open
  - path: /admin/realms/{realm}/my-extension/settings
    category: frozen
    status: 403
    message: The settings of my-extension are frozen during the upgrade
```

The proxy tries your rules before its built-in rules, in the order of the file, and the first that matches decides.
Write the paths without Keycloak's [context path](#keycloak-on-a-context-path): the proxy matches them below it, so `/realms/{realm}/my-extension/**` covers `/my-keycloak/realms/{realm}/my-extension/…`, and the status page and the log name unknown writes without it too.
Your rules don't replace the built-in rules: a rule of yours overrides them only for the writes it matches, for example to open a frozen write, and every other write falls through to them.
The release ZIP holds the built-in rules as `builtin-rules.yaml`, in the same format as your file: read it to see how the proxy classifies a write, and as an example for your own rules; the proxy does not read that copy, so changing it has no effect.
A frozen rule can set its own status, message, or body and media type, for clients that expect an error in their own format; the [reference](reference.md#the-rules-file) describes the format and its checks.
The proxy logs the file's path and SHA-256 hash at start, and does not start with an invalid file, naming the rule and the error.

After you edit the file, reload it on the management port:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/rules/reload"
```

The proxy reads the file, uses it only if it is valid, and answers with its SHA-256 hash and the rules it added, removed and changed, which it also logs; for an invalid file it answers `400` with the rule and the error, and keeps the rules it has.
The proxy does not watch the file, so a half-saved file never takes effect.
After a reload, the next unknown write of each key is logged at once, so you see whether the new rules cover it.
The status JSON shows the rules in use under `writes.rules`, and the [timeline](reference.md#the-status-json) records the file's hash each time it changes, so the report of an upgrade shows which rules applied.

A rule that opens a frozen or unknown write lets the clusters drift apart: the change reaches only the cluster that serves it, and you repeat it on the other yourself.

### An urgent edit while Switchyard records

When an edit cannot wait until Switchyard sleeps, such as disabling a compromised client, make the same edit on both clusters, directly from the internal network, bypassing the proxy:

1. Call each cluster's URL, the load balancer in front of its nodes, with the admin REST API, the same request on both.
2. Give explicit values where Keycloak would generate one, so both clusters store the same: for example, set a client's secret in the request instead of letting each cluster generate one, and give a new client its `id`.
3. Check that the result is the same on both clusters.

Each cluster stores the edit on its own; Switchyard does not replicate it.

### Registered nodes and SSF

Some of Keycloak's runtime data is not replicated, and a switch shows it:

- An application adapter that registers its nodes with Keycloak, for the push of revocations, registers them on the cluster that serves it; after a switch, the other cluster knows the nodes only if the adapter registers them periodically.
- With the Shared Signals Framework (SSF), Keycloak keeps each security event token in the outbox of the cluster where the change happened, which pushes it to the receiver or answers the receiver's poll with it. <!-- L-36 -->
  After a switch, a receiver that polls misses the tokens still pending on the other cluster, and a cluster that stops before its outbox is empty loses its tokens.
  The preflight check warns about each stream that delivers by poll; tell the receiver's owner, who decides whether the receiver needs to sync again after the switch, and let the outbox of a cluster empty before you stop it.

## Cutover

The administrator switches the traffic from `BLUE` to `GREEN` and, if needed, back; the on-call SRE watches the status while they do.
The proxy has four modes, but you request only `BLUE` and `GREEN`; the draining modes are states that the proxy passes through:

| Mode | Regular traffic goes to | Login flows and code redemptions started on the other cluster go to |
|---|---|---|
| `BLUE` | `BLUE` | `BLUE` |
| `DRAINING_TO_GREEN` | `GREEN` | `BLUE`, where they started |
| `GREEN` | `GREEN` | `GREEN` |
| `DRAINING_TO_BLUE` | `BLUE` | `GREEN`, where they started |

The commands below use these variables; the sandbox's and the Compose example's `.generated/sandbox.env` set them:

- `MANAGEMENT_URL`, the proxy's management base URL, for example `https://switchyard-proxy:9000`;
- `SWITCHYARD_SECRET`, the shared secret.

With a private certificate authority, add `--cacert` with its certificate to each `curl` command.
Show the status:

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status"
```

It shows the mode, the desired capture state and, for each cluster, whether it is ready, its capture state and its pending, in-flight, delivered and failed batches; the reference describes [each field](reference.md#the-status-json) and its healthy value.

Request a mode:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"mode":"GREEN","drain":"300s"}' "$MANAGEMENT_URL/q/switchyard/cutover"
```

The proxy answers `200` with the mode and the time the drain ends, `400` for a draining mode, which names the mode to request instead, or `409` with the reason when it refuses.
The field `drain` sets the drain time; without it the proxy uses `switchyard.drain.time`, `60s` by default.
The proxy still takes the query parameters `?mode=GREEN&drain=300s` without a body until 1.0, and logs a `WARN` line for each such request that names the body to send instead.
A request that starts a switch first waits, up to 10 seconds, for the batches that are queued for the new cluster at that moment to be applied or to fail, while the proxy keeps routing to the active cluster and delivers each new batch for the new cluster before it answers; so a queue that never empties under load no longer blocks the switch.
The request answers once the drain begins.
If a batch was accepted more than 10 seconds before the request, or the queued batches are not applied within 10 seconds, the proxy answers `409` with the number of pending batches, changes nothing and records the refusal in the timeline: check that the new cluster is healthy and that no batches fail, wait and request again, or [force the cutover](#force-a-cutover).
A second request while the first waits answers `409` as well.
The closing step waits until the queue of the new cluster is empty; a batch that keeps failing ends that wait once it has failed for `switchyard.delivery.max-retry-time`, `5m` by default, counting only the time while the cluster is ready, and the proxy then drops it as failed, so resync it as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.
It refuses a request for the mode it is in, one that would send regular traffic to a cluster that is not ready, and a request that starts a switch while either cluster does not report `RECORDING`; the reference lists [each refusal](reference.md#refusals) with its fix.
It also refuses a request that starts a switch while the [outbox](#the-outbox) of either cluster holds an entry, a dead letter included, with `OUTBOX_NOT_EMPTY`, the cluster and the number of entries, because an entry sent after the switch would overwrite newer changes of the new cluster with an older state.
The closing step does not wait for an entry that arises after the drain started; the status and the alerts show it, and the next switch refuses until it is sent or removed.
The proxy reads both outboxes' counts from the clusters when it checks, and uses the last counts a cluster reported only when it does not answer.

The procedure:

1. [Install Switchyard](#install-asleep) if it is not in place yet, and [wake it](#wake-before-an-upgrade): set the capture state `RECORDING` and wait until the status shows that all nodes record.
2. Clone `BLUE`'s database and start `GREEN`, the new version, on the clone, with the extension and the cluster name `GREEN`.
   In production, a clone is usually a read replica promoted to a writer.
   Before `GREEN` starts, remove `BLUE`'s JGroups discovery rows and certificate from the clone:

   ```sql
   DELETE FROM jgroups_ping;
   DELETE FROM server_config WHERE server_config_key = 'crt_jgroups';
   ```

   Otherwise `GREEN` finds `BLUE`'s nodes, holds the certificate they trust, and may join their Infinispan cluster when both versions' JGroups are compatible.
   Clearing the discovery rows also makes `GREEN` start faster and with fewer warnings.
   `GREEN` creates a certificate of its own.
   Network policies should still block the cluster traffic between `BLUE` and `GREEN`; the cleanup is defence in depth.
   If `BLUE` runs Keycloak 26.7 or later with the feature `stateless`, it keeps the logins in progress in the database, so also remove them from the clone:

   ```sql
   DELETE FROM root_auth_session;
   ```

   The database removes their `auth_session` rows with them.
   Switchyard does not replicate logins in progress, so otherwise `GREEN` holds each one as it was at the clone, and a request that reaches `GREEN` continues from there, for example asks again for a step that the user already passed on `BLUE`, or continues a login that `BLUE` already finished.
   Without the copies, such a login starts again on `GREEN`, as it does without `stateless`.
   `GREEN` migrates the database when it starts.
   On Keycloak 26.7 and later, the clone also holds the entries of `BLUE`'s [outbox](#the-outbox), which are `BLUE`'s to send; `GREEN`'s nodes delete them when they start, and log `Switchyard deleted 2 outbox entries of the other cluster, which this database inherited`, while `BLUE` still sends its own.
   The proxy queues the changes on `BLUE` for `GREEN` and delivers them once `GREEN` is ready.
   Keep the proxy route until then: the proxy accepts the [direct route](#the-route-of-replication) only while both clusters are ready.
3. Wait until the status shows `GREEN` ready with no pending and no failed batches, and the outbox of both clusters empty.
   Now you can choose the [direct route](#the-route-of-replication) for the time until the switch.
4. Request `GREEN` with a drain time that lets the logins started on `BLUE` finish, for example `"drain": "300s"`.
   With the direct route, the proxy first has every node of both clusters send to it again, as the drain needs every change in its queue, see [The route in a drain](#the-route-in-a-drain).
   The mode becomes `DRAINING_TO_GREEN`: new requests go to `GREEN`, and a login that a user started on `BLUE` finishes there.
   The status shows the end of the drain under `cutover`.
5. Wait until the drain ends.
   A new request for `GREEN` moves the end of the drain to its own drain time, so `"drain": "0s"` ends it at once.
   Most users finish a login within a few minutes; one that is still open afterwards starts again on `GREEN`.
   After the drain, the proxy sends nothing more to `BLUE` and switches to `GREEN` as soon as the requests in flight to `BLUE` have finished and the batches queued for `GREEN` are delivered; until then the status shows `cutover` with the step `CLOSING` and says what it waits for, and the timeline records each step.
   When the switch ends, the nodes return to the route you chose.
6. Watch `GREEN`.
   Changes on `GREEN` now flow to `BLUE`, so `BLUE` stays ready for a rollback.
7. To roll back, request `BLUE`, the same way.
   While the switch drains or closes, a request for the mode you came from returns to it at once.
   A proxy that restarts during a drain resumes it with the stored end, or closes it if that time has passed.
8. When you no longer need the rollback, [put Switchyard to sleep](#sleep-after-an-upgrade).

Sessions, tokens and cookies stay valid across each switch, because both clusters share the keys, the hostname and the replicated sessions.

### While a cluster is behind its spill

A cluster is behind its spill from the moment its queue spills until it has taken every batch from the spill, as the status shows in `targets.<cluster>.spill.behindSpill`.
Until then, its database lacks changes that the serving cluster made, so the proxy treats what that cluster writes itself, for example through a workflow, an administrator or a client that calls it directly, with care:

- Sign-outs, revoked grants, used single-use records and deleted users reach the serving cluster at once, and the cluster they came from gets them again after its spill, so a session it had not yet received ends there too.
- Revoked tokens and stored events reach the serving cluster at once.
- Other changes of users and sessions reach the serving cluster only once the cluster has caught up: the proxy keeps their keys, the parked keys, and then asks the cluster to resync the current state of these users and sessions.
  A change of the same user or session that the serving cluster made in the meantime, and that waited in the spill, overwrites the cluster's own change, as the last write wins. <!-- L-41 -->
- Changes of single-use records, such as the approval of a device code, never reach the serving cluster. <!-- L-40 -->

So don't change users or sessions on a cluster directly while it is behind its spill, for example through its admin console or its admin API, and wait until `behindSpill` is `false`.
A change of the serving cluster may overwrite such a change, and if the proxy stops before the resync of the parked keys, the change stays on that cluster only.
Resyncing it by hand doesn't help, as the cluster's other data is stale and a resync would overwrite newer changes of the serving cluster.

The status shows the parked keys and whether their resync runs in `targets.<cluster>.spill`.
The proxy refuses to start a switch with `409 BACKLOG_SPILLED` until no cluster has batches in its spill, parked keys or a resync of them running; `"force": true` does not skip this check.
If the resync gives up, the proxy logs a `WARN` line with the realm and the resync request to send, see [Failed dispatches and resync](#failed-dispatches-and-resync).

In a planned upgrade, nothing writes to the unserved cluster, so none of this happens.
Before you clone the database, pause Keycloak's workflows on the cluster you build, and keep clients and scripts from calling it directly until the cutover.
A workflow that deletes users it finds inactive, run on a cluster that is hours behind, deletes users who logged in meanwhile on the serving cluster too, and a deleted user cannot be restored.
To find the cause of such writes, read `switchyard_behind_spill_items_total` by item type and action, and the alerts `SwitchyardItemsBehindSpill` and `SwitchyardUserDeleteBehindSpill`; the proxy logs a `WARN` line with the realm and the user for each deleted user it forwards.

### Force a cutover

Add `"force": true` to the body when a batch queued for the new cluster blocks a switch that you need now, for example a rollback while the cluster you leave is failing and the batches it queued for the other cluster cannot be delivered:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"mode":"BLUE","drain":"0s","force":true}' "$MANAGEMENT_URL/q/switchyard/cutover"
```

A forced request skips only the waits for pending batches: the entry step's wait and refusals when it starts the switch, and the closing step's wait for the new cluster's queue.
It still refuses a cluster that is not ready or does not record, and the closing step still waits for the requests in flight to the cluster you leave.
The drain lasts the request's drain time, and the proxy keeps delivering the queue in the background.
A forced request for the same mode during a drain or the closing step makes that switch forced; a later request without `force` makes it wait again.

The proxy logs a `WARN` with the pending batches and a resync body for their users and sessions, keeps the body in `forcedCutover` of the [status](reference.md#the-status-json), and records the pending count in the timeline.
The status page shows none of it.
Once the queue is empty, check the users and sessions of the body on the new cluster: a batch that failed, or one that overwrote a newer change, leaves them wrong there or on the other cluster.
Sending the body to the new cluster as [Failed dispatches and resync](#failed-dispatches-and-resync) describes makes the other cluster hold the new cluster's current state of them.

A batch that is still delivered after the switch can overwrite a change that the new cluster made to the same user since. <!-- L-32 -->
Force a cutover only when that is better than waiting.

### The hold

While the proxy is draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy then holds the request until no batch queued for that cluster names the request's user or session, and forwards it.
This covers:

- browser requests with a Keycloak SSO cookie;
- requests to the token, revocation, introspection and logout endpoints with a refresh token, token or ID token hint;
- requests with a bearer token, such as user info, the Account Console or your own REST endpoints, by the token's user and session;
- requests to the admin API, the Admin Console's extensions, the admin API v2 and SCIM whose path names a user or a session, so an administrator who opens or changes a user sees the changes already queued for it;
- a device poll, until the batch with its device code's record is applied;
- a CIBA poll, until no batch with a single-use record of its realm is queued, as the poll does not tell which record it reads.

- `switchyard.hold.timeout` bounds each hold; after it, the proxy forwards the request anyway, which may then fail as if the session did not exist.
- `switchyard.hold.max-requests` bounds the requests held at once per target; further requests are forwarded at once.
- Requests that name neither a user nor a session in one of these ways, such as the steps of a login, and form bodies larger than `switchyard.token-body-limit`, are not held.
- The proxy does not verify the IDs it holds by, so a request that names someone else's user only waits, at most the hold timeout, and is answered as without the hold.
- In `BLUE` and `GREEN`, the proxy holds nothing.
- A held request whose hold times out or whose client disconnects frees its place at once, but the proxy keeps a few dozen bytes for it until the batch it waited for is delivered, fails after `switchyard.delivery.max-retry-time` or is purged.
  While draining, a batch toward a cluster that is down waits until the cluster returns, as the retry time counts only while the cluster is ready, so clients that retry and disconnect meanwhile add to this.
  If the cluster stays down, roll back to end the drain: the proxy then holds no new requests, and you can purge the queue of the cluster that is not ready. <!-- L-42 -->

A hold adds at most the hold timeout to a request.
Raise the timeout if the status shows `holdTimeouts`, for example while the drained-to cluster applies slowly; raise the limit if it shows `holdOverflows`.

### While draining

While draining, the proxy sends a login that started on the drained-from cluster back to it, by a marker on the `AUTH_SESSION_ID` cookie or on the authorization code.
While Switchyard sleeps, the proxy adds no markers and still strips them, so once the logins started while it recorded have ended, you can take the proxy out of the traffic path without breaking a login.
The proxy closes each connection to a cluster after `switchyard.connection.max-lifetime`, 2 minutes by default, once its requests have finished, so a node that restarts or joins behind a Kubernetes Service or another load balancer gets requests again.
The proxy also sends a logout that started on the drained-from cluster back to it, by the same cookie marker: the confirmation of a logout without an ID token hint, and each application's answer in a SAML single logout, so they reach the cluster that runs the logout.
Every other step goes to the drained-to cluster, where it works because Switchyard replicated the state it needs: refreshes, user info and logouts, device and CIBA polls, pushed authorization requests, SAML artifact resolution and action token links from emails.
The architecture guide lists [each protocol step](architecture.md#protocol-steps-while-draining) with how it is routed.

A sign-out on one cluster can race with a session update that the other cluster read before the sign-out reached it.
The proxy drops such session updates from the queue, which the status counts as `droppedItems`, and while draining it also sends each sign-out and revoked grant back to the cluster it came from, counted as `echoedLogouts`.
A session that the user starts at the same moment as a sign-out of all of the user's sessions, or as a revoked grant, may be signed out as well, as if the sign-out had come a moment later.

## After the upgrade

Once the new version serves and you no longer need the rollback, the administrator puts Switchyard to sleep, stops the old cluster, and either hands the proxy over or removes Switchyard.

### Decide when to give up the rollback

No fixed time fits every deployment: keep the rollback until the new version has served the traffic that matters to you, and weigh that against the cost of the window.
Signs that you may give it up:

- The new version has gone through a full cycle of your own traffic: the peak hours, and the scheduled jobs and batch runs of your applications that log in, such as nightly or month-end runs.
- Each important client has logged in, refreshed its tokens and logged out on the new version, including rarely used clients and those that use offline tokens.
- Login failures, error responses and latency on the new version look like they did on the old one, in Keycloak's events, logs and metrics.
- The status shows no failed batches, so the old cluster holds every change, and a rollback would lose nothing.

Each day of the window keeps the freeze on clients and realm settings, and the latency that recording adds.
A rollback stays as safe on the last day as on the first, because Switchyard keeps replicating until you put it to sleep.

### Sleep after an upgrade

1. Set the capture state `SLEEPING` while the mode is steady, here `GREEN`.
2. Stop `BLUE`, and wait until the status shows it as not ready.
3. [Purge](#purge-the-queue-of-a-cluster-that-will-not-return) the batches still queued for `BLUE`.

Until the next upgrade starts a cluster named `BLUE`, the status shows it as not ready and unreachable, and the proxy keeps trying to send it the capture state, which does no harm.

For the next upgrade, the roles swap: `GREEN` runs the current version, and the new version starts as `BLUE` on a clone of `GREEN`'s database.
The clone starts in `GREEN`'s capture state, so it records as soon as `GREEN` does.

### Purge the queue of a cluster that will not return

The proxy never discards queued batches by itself, not when Switchyard sleeps and not while their cluster is gone.
Batches left for a cluster that you stopped would reach the next cluster you start under that name, and overwrite its newer state with an older one.

Purge a cluster's queue only when a new cluster replaces it under the same name and the batches were queued for the old one: stop the old cluster, wait until the status shows it as not ready, and purge before you clone the database for the new one.
Never purge the batches queued since the last wake that the new cluster needs: those queued after the clone bring it up to date with the changes the clone does not hold.
To purge `BLUE`'s queue:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"target":"BLUE"}' "$MANAGEMENT_URL/q/switchyard/queue/purge"
```

The proxy removes every batch queued for that cluster that is not being delivered, in memory and in its spill, and the cluster's parked keys, empties the cluster's list of failed batches, logs an `INFO` line with the number of batches, their `seqId` range, the number of parked keys and the number of failed batches cleared, and answers with the same.
A purge also clears the status's note that the cluster lost spilled batches and needs a new clone.
It answers `409` while the mode is draining, for the cluster that the mode routes to, and for a cluster that is ready, so stop the cluster first and wait until the status shows it as not ready.
The purge is also an escape hatch when the queue of a stopped cluster fills up before you clone its successor.
The proxy cannot tell a cluster that is down for good from one that is starting or briefly not ready, so it cannot apply this rule for you.

### Hand over the proxy

The proxy stays in the traffic path after the upgrade, every request to Keycloak passes through it, until you remove Switchyard.
From the handover, the team that operates Keycloak owns it, as it owns the Keycloak clusters: a proxy that nobody watches is a single point of failure for every login.

- **Monitoring**: the proxy's public and management ports, the status JSON with each running cluster `ready`, and the proxy's log, see the [runbook](#runbook).
- **Restarts**: the proxy restarts or is replaced only while Switchyard sleeps, with the same state volume, see [Replace the proxy](#replace-the-proxy); its certificates and the shared secret follow the team's rotation.
  With the [direct route](#the-route-of-replication) in a steady mode, an unplanned restart loses no change, see [After a proxy restart](#after-a-proxy-restart).
- **Removal**: when the team no longer wants Switchyard, it [removes it](#remove-switchyard).

Hand over the shared secret, the encryption key, the state volume, the certificates and the trust store with it, and this guide.

### Remove Switchyard

To remove Switchyard for good:

1. [Put Switchyard to sleep](#sleep-after-an-upgrade), stop the old cluster and purge its queue, so the status shows both the desired capture state and the running cluster as `SLEEPING`, with no pending batches.
2. Point your public load balancer or DNS name at the running cluster instead of at the proxy, and stop the proxy.
3. Take the extension and its options out of every node of the running cluster, set `--proxy-headers` to match the load balancer now in front of it, and restart its nodes one at a time; a sleeping node captures nothing, so nodes with and without the extension can run side by side during the restart.
4. Remove the rule that [blocks the extension's endpoints](#block-the-extensions-endpoints) once no node runs the extension.

A sleeping cluster sends nothing, so there is nothing left to deliver.
A sleeping cluster keeps no record of the capture state in Keycloak's database, so removing the extension leaves nothing of it behind.

## Between upgrades

Switchyard can stay installed asleep between upgrades; the team that operates Keycloak upgrades and restarts it only then.

### Upgrade Switchyard

Both clusters run the same Switchyard version, so upgrade Switchyard only while it sleeps, between two Keycloak upgrades, and never while it records.
Read the section Upgrading in the release notes of each release you skip first.

1. Check that the status shows both the desired capture state and every running cluster as `SLEEPING`, with no pending or in-flight batches.
2. Replace the extension JAR in the `providers` directory of every node of the running cluster, and restart its nodes one at a time, as when you [installed it](#install-asleep); Keycloak loads providers only at startup.
   A sleeping node captures and sends nothing, so nodes with the old and the new version can run side by side during the restart.
3. Replace the proxy with the new version on the same state volume, as [Replace the proxy](#replace-the-proxy) describes.

The next Keycloak upgrade then installs the new extension version on the new cluster too.

### Replace the proxy

Replace or restart the proxy only while Switchyard sleeps and the status shows no pending batches, because the queue is in memory. <!-- L-4 -->
While Switchyard records with the [direct route](#the-route-of-replication) in a steady mode, the queue stays empty, so a restart that you cannot avoid loses no change; public traffic stops until the proxy runs again.
Start the new proxy with the same state volume: it takes the mode and the capture state from the file.
Don't change the mode or the capture state while the old and the new instance both run, because each writes the whole state file, and one can drop the other's change and its timeline entry. <!-- L-33, R-DOC-37 -->

While Switchyard sleeps, you can run several proxy instances, for example one per site or behind a load balancer, because a sleeping proxy holds no queue and only routes to the active cluster.
Give all instances the same mode and capture state, for example from a copy of the same state file.
Before you wake Switchyard, scale down to one instance, and keep one until both clusters sleep again with no pending batches: each instance tells the clusters its own capture state, so a second, sleeping instance would put a woken cluster back to sleep. <!-- D-60 -->

### Rotate the encryption key

Rotate the key between upgrades, while Switchyard sleeps and the status shows no pending batches, because a cluster accepts only batches of its own key:

1. [Put Switchyard to sleep](#sleep-after-an-upgrade) and wait until the status shows no pending batches.
2. Configure the new key on every node of every running cluster, and restart the nodes.
3. Wake Switchyard for the next upgrade as usual.

## TLS

Use TLS for every call between the components; the administrator sets up these certificates, and these settings have to agree.
The proxy and the extension log a `WARN` line at startup for each of their URLs that uses `http`:

| Call | Server side | Client side | Must agree because |
|---|---|---|---|
| Browsers and applications to the proxy's public port | The proxy's certificate, `quarkus.http.ssl.certificate.files` and `quarkus.http.ssl.certificate.key-files`, and `quarkus.http.insecure-requests=disabled` for HTTPS only | The clients' usual trust in public authorities | Its name is the host of `--hostname`, which both clusters share, so the token issuer and the cookies are the same on both, and a client checks the proxy's certificate against it. |
| The proxy to each cluster's URL | Keycloak's `--https-certificate-file` and `--https-certificate-key-file`, or the certificate of the cluster's load balancer | The proxy's trust store, through `JAVA_TOOL_OPTIONS` | The certificate names the host of `switchyard.clusters.<cluster>.url`, and the proxy's trust store holds its authority. |
| The extension to the proxy's ingestion endpoint | The proxy's management certificate, `quarkus.management.ssl.certificate.files` and `quarkus.management.ssl.certificate.key-files` | Keycloak's `--truststore-paths` | The certificate names the host of `--spi-events-listener--switchyard--proxy-url`, an `https` URL, and Keycloak's trust store holds its authority. |
| You to the proxy's management port | The same management certificate | `curl --cacert` for a private authority | Your status, cutover and capture requests use `https` as well. |
| The extension to the other cluster's URL, for the direct route | The other cluster's Keycloak certificate, or the certificate of its load balancer | Keycloak's `--truststore-paths` | The certificate names the host of `--spi-events-listener--switchyard--peer-url`, an `https` URL, and Keycloak's trust store holds its authority. |

The proxy's trust store is JVM-wide: give the JVM a PKCS12 trust store with `-Djavax.net.ssl.trustStore=/certs/truststore.p12 -Djavax.net.ssl.trustStorePassword=…` in `JAVA_TOOL_OPTIONS`.
The image's entry point starts Java directly, so it does not read `JAVA_OPTS`; every JVM reads `JAVA_TOOL_OPTIONS`.
The trust store replaces the JVM's default authorities for all of the proxy's outgoing calls, so add the authority of anything else it calls over TLS, such as a tracing collector.
The JVM prints `JAVA_TOOL_OPTIONS`, with the trust store's password, to its log at startup; the password guards only the integrity of public certificates, so don't reuse a password that guards anything else.
A trust store with one authority, for example:

```shell
openssl pkcs12 -export -nokeys -jdktrust anyExtendedKeyUsage -in ca.pem -out truststore.p12 -passout pass:changeit
```

The [Compose example](../examples/compose/README.md#what-the-example-sets) sets each of these and says how to check them, for example with `openssl s_client`; Switchyard's end-to-end tests and the sandbox use plain HTTP.

### Protect the replicated data

The batches between the clusters carry credential material, which the extension [encrypts end to end](#the-encryption-key), so the proxy can neither read nor change it:

- password hashes;
- recovery codes, hashed with a weaker algorithm than passwords;
- OTP secrets, which Keycloak stores and sends without hashing, so whoever reads them can generate valid codes;
- WebAuthn credential data;
- tokens stored for identity provider links;
- session data;
- single-use records, whose keys can be bearer secrets, such as device codes, user codes, the `request_uri` of a pushed authorization request and SAML artifacts, and whose notes can hold pending device, CIBA and pushed authorization requests;
- the IDs and expiry times of revoked tokens;
- with event storage enabled, the stored user and admin events, with IP addresses, event details and, where the realm includes them, the representations of admin changes.

Each batch also carries in the clear what the proxy needs to order, hold and drop changes and to log what it discards: the IDs of users, sessions and clients, whether a session is offline, the hashes and expiry times of single-use keys, the IDs and expiry times of revoked tokens, and the IDs, types and times of stored events.
TLS protects these and the shared secret, so configure it for every call in the table above.

## Kubernetes notes

These notes are for the administrator who runs Keycloak on Kubernetes, for example with the Keycloak Operator; they cover only what is specific to Switchyard, each with a small snippet.
The [Kubernetes example](../examples/kubernetes/README.md) holds complete manifests that CI applies on a minikube cluster.

**The Keycloak image** adds the extension with the same pinned line as [above](#add-the-extension-to-the-keycloak-image):

```dockerfile
FROM quay.io/keycloak/keycloak:26.6.4
ADD --checksum=sha256:<sum> https://github.com/ahus1/switchyard-for-keycloak/releases/download/v<version>/switchyard-spi-<version>.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true
```

**The extension's options** go into the Keycloak custom resource as `additionalOptions`, the secret and the key from a Kubernetes Secret; turn off the Operator's Ingress, because clients reach Keycloak only through the proxy:

```yaml
apiVersion: k8s.keycloak.org/v2beta1
kind: Keycloak
metadata:
  name: keycloak-blue
spec:
  image: registry.example.com/keycloak-switchyard:26.6.4
  startOptimized: true
  hostname:
    hostname: https://keycloak.example.com
  proxy:
    headers: forwarded
  ingress:
    enabled: false
  additionalOptions:
    - name: spi-events-listener--switchyard--cluster
      value: BLUE
    - name: spi-events-listener--switchyard--proxy-url
      value: https://switchyard-proxy:9000
    - name: spi-events-listener--switchyard--secret
      secret: {name: switchyard-keycloak, key: secret}
    - name: spi-events-listener--switchyard--encryption-key
      secret: {name: switchyard-keycloak, key: encryption-key}
```

**`GREEN` is a second custom resource**, `keycloak-green`, with the new version's image, the cluster name `GREEN`, the same hostname, and the database settings of the clone; clean the clone before it starts, as step 2 of the [cutover](#cutover) describes.
The Operator gives each resource its own discovery Service, so `GREEN`'s pods don't find `BLUE`'s through DNS; block the cluster traffic between them as well, for example with a NetworkPolicy that lets only a cluster's own pods reach its JGroups port:

```yaml
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: keycloak-blue-jgroups
spec:
  podSelector:
    matchLabels: {app.kubernetes.io/instance: keycloak-blue}
  policyTypes: [Ingress]
  ingress:
    - from:
        - podSelector:
            matchLabels: {app.kubernetes.io/instance: keycloak-blue}
      ports: [{port: 7800}, {port: 57800}]
    - ports: [{port: 8443}, {port: 9000}]
```

The policy lets any pod reach port 8443, which the proxy calls and, on the [direct route](#the-route-of-replication), the other cluster's pods; a stricter policy allows both.

**Each cluster's URL** for the proxy is the Service that the Operator creates for the resource, such as `https://keycloak-blue-service:8443`; it routes only to ready pods, as the [load balancer prerequisite](#a-load-balancer-in-front-of-each-cluster) asks.
The host name in that URL must be in the cluster's certificate; to use a shorter name, add a Service of your own with the selector `app: keycloak` and `app.kubernetes.io/instance: keycloak-blue`.
A Service balances per connection, not per request, and the proxy keeps its connections open, so a Keycloak pod that restarts gets few requests until the proxy opens new connections.
For balancing per request, point each cluster's URL at the Ingress or Gateway in front of that cluster instead, at the cost of another hop.
Set the extension's `peer-url` of each cluster to the other cluster's URL, such as `https://keycloak-green-service:8443` on `BLUE`, so the nodes can use the [direct route](#the-route-of-replication).

**The public Service points at the proxy**, and your Ingress, Route or Gateway points at that Service with TLS passthrough or re-encryption, because the proxy terminates TLS itself:

```yaml
apiVersion: v1
kind: Service
metadata:
  name: switchyard-proxy
spec:
  selector: {app: switchyard-proxy}
  ports:
    - {name: https, port: 8443}
    - {name: management, port: 9000}
```

**The proxy runs as a single replica**, with its state file on a persistent volume that both pods of a rolling update mount, so `ReadWriteMany`.
The rolling update starts the new pod before the old one stops, so the proxy serves throughout; two pods run for a moment, so change the Deployment only while Switchyard sleeps, as [Replace the proxy](#replace-the-proxy) says. <!-- D-60, D-130 -->
The probes use the [health endpoints](#health-and-shutdown):

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: switchyard-proxy
spec:
  replicas: 1
  strategy:
    type: RollingUpdate
    rollingUpdate: {maxSurge: 1, maxUnavailable: 0}
  selector:
    matchLabels: {app: switchyard-proxy}
  template:
    metadata:
      labels: {app: switchyard-proxy}
    spec:
      securityContext: {fsGroup: 65532}
      containers:
        - name: proxy
          image: quay.io/ahus1/switchyard:<version>
          env:
            - name: SWITCHYARD_SECRET
              valueFrom: {secretKeyRef: {name: switchyard-proxy, key: secret}}
            - {name: SWITCHYARD_CLUSTERS_BLUE_URL, value: "https://keycloak-blue-service:8443"}
            - {name: SWITCHYARD_CLUSTERS_GREEN_URL, value: "https://keycloak-green-service:8443"}
          startupProbe:
            httpGet: {path: /q/health/started, port: 9000, scheme: HTTPS}
            failureThreshold: 30
          readinessProbe:
            httpGet: {path: /q/health/ready, port: 9000, scheme: HTTPS}
            periodSeconds: 2
          livenessProbe:
            httpGet: {path: /q/health/live, port: 9000, scheme: HTTPS}
          volumeMounts:
            - {name: state, mountPath: /home/build/data}
            - {name: spill, mountPath: /home/build/spill}
      volumes:
        - name: state
          persistentVolumeClaim: {claimName: switchyard-proxy-state}
        - name: spill
          emptyDir: {sizeLimit: 2Gi}
```

The volume `spill` holds the [spill of the queue](#memory-and-disk); size it from `switchyard.queue.max-size`, and put it on the node's local disk, not in memory.

Add the TLS settings of [TLS](#tls) as environment variables, with the certificates and the trust store from Secrets.
The Secret `switchyard-proxy` holds only the shared secret, and `switchyard-keycloak` the shared secret and the encryption key, so the proxy never sees the key.

## Runbook

The on-call SRE reads the status page, the [status JSON](reference.md#the-status-json) and the logs, and decides whether to wait, roll back, purge or resync.
Most symptoms are a delay that heals itself; a change is lost only when the proxy or the other cluster refused it, or on Keycloak 26.6 when a node could not send it, and then a resync from the active cluster heals it.

### Symptoms and actions

| Symptom | Meaning | Action |
|---|---|---|
| Page `Attention`; `pending` above `0` on a ready cluster and falling | The cluster catches up. | Wait; switch only when `pending` is `0`. |
| Page `Problem`; `ready` `false` on a cluster that should run, `pending` growing | The proxy cannot reach the cluster's capture report; the status names the cause. | Fix the cluster or its URL, see [the reasons](reference.md#refusals); if the cluster will not return, stop it and [purge](#purge-the-queue-of-a-cluster-that-will-not-return) its queue. |
| Page `Problem`; the cluster that the mode routes to is not `ready` | Users get errors from that cluster. | Fix it as any Keycloak outage; if the new version is at fault and the other cluster is ready with `pending` `0`, [roll back](#cutover). |
| Page `Problem`; `failed` above `0`, `failedBatches` with a reason; proxy log `Cluster … rejected batch …` | The other cluster refused a batch; its changes are lost there. | Fix the cause, usually a broken freeze or another encryption key, and [resync](#failed-dispatches-and-resync) the users of the batch. |
| Page `Problem`; `failedBatches` with a reason `gave up after …`; proxy log `Gave up delivering batch …` | The cluster failed every delivery of a batch for the maximum retry time while it was ready, and the proxy dropped the batch; on Keycloak 26.7 and later, it asked the source cluster to write the batch's users and sessions to its outbox. | Fix the cluster; on 26.7 and later, wait until the source's outbox is empty, otherwise [resync](#failed-dispatches-and-resync) with the body the log line names; then clear the failed batches. |
| Proxy log `Gave up asking cluster … for outbox entries …` | The source cluster did not write the outbox entries for a dropped batch. | [Resync](#failed-dispatches-and-resync) with the body the line names. |
| `rejected` above `0`; proxy log `The queue for … is full`; Keycloak log `Dispatch failed for batch … the proxy responded 503` | The queue for that cluster was full and refused batches. | Make the cluster ready, or purge the queue of a cluster that will not return, then resync from the Keycloak log. |
| Keycloak log `Dispatch failed for batch …`, on Keycloak 26.6 | The proxy, or the other cluster on the direct route, did not accept a batch in time. | Resync with the body the line names. |
| Keycloak log `Guard timed out for batch …`, on Keycloak 26.6 | A batch was sent without the race guard and may deliver an older state. | Resync once the queue has drained, see [The race guard](#the-race-guard). |
| Keycloak log `Could not write … to the outbox` | A node could neither send a change nor keep it in the outbox. | Resync with the body the line names, see [Failed dispatches and resync](#failed-dispatches-and-resync). |
| Page `Attention`; `OUTBOX_PENDING`; `capture.outbox.pending` above `0` | Nodes could not send changes and send them again from the [outbox](#the-outbox). | Check that the proxy, or the other cluster on the direct route, is ready; the entries go once it is. |
| Page `Problem`; `OUTBOX_DEAD_LETTERS`; Keycloak log `The outbox entry … is a dead letter` | A change failed for good, so the clusters differ and a switch is refused. | Fix the cause, then requeue or remove the entry, see [Dead letters](#dead-letters). |
| `holdTimeouts` growing while draining | Requests waited the whole hold timeout for their batches. | Wait for `pending` to fall; raise `switchyard.hold.timeout` if the cluster applies slowly, see [The hold](#the-hold). |
| `holdOverflows` above `0` | Too many requests waited at once. | Raise `switchyard.hold.max-requests`. |
| Page `Attention`; a cluster's capture `state` differs from `capture` | A node has not followed the capture state yet. | Wait one capture refresh interval; if it stays, check that the cluster is reachable. |
| Page `Problem`; `switchyardVersion` differs from `proxyVersion` | The cluster runs an extension of another release. | Install the same release on the cluster and the proxy, see [Upgrade Switchyard](#upgrade-switchyard). |
| Cutover, capture or route answers `409` | The proxy refused the change; nothing changed. | Follow the fix in [Refusals](reference.md#refusals). |
| A user or an administrator reports an error with a reference, such as `(reference 3f9a2c1d)`; `writes.refused` above `0` | The proxy refused a write while Switchyard records, see [The freeze](#the-freeze). | Search the proxy's log for the reference to find the rule; make the edit after Switchyard sleeps, or [on both clusters](#an-urgent-edit-while-switchyard-records) if it is urgent. |
| Proxy log `Refused an unknown write …` or `Forwarded an unknown write …`; `writes.unknown` not empty | A write to an endpoint that no rule classifies, such as one of your extensions. | Add a rule for it to the [rules file](#the-rules-file) and reload it. |
| Cutover or capture answers `503`; proxy log `Cutover to … failed` | The proxy cannot write its state file. | See [A full state volume](#a-full-state-volume). |
| The status shows a mode that names a cluster your users have not been working on | The proxy lost its state file, or started in the wrong initial mode. | See [A proxy that points at the wrong cluster](#a-proxy-that-points-at-the-wrong-cluster). |
| `delivered` and the other counters back at `0`, or the proxy's log starts anew | The proxy restarted and lost its queue. | See [After a proxy restart](#after-a-proxy-restart). |
| A Keycloak node of the recording cluster crashed | The batches of its last transactions may be lost without a log line. | See [A Keycloak node that dies](#a-keycloak-node-that-dies). |

The reference lists [all log messages](reference.md#log-messages) that ask for an action.

### Lost, delayed or superseded

The counters of the status JSON fall into three kinds:

- **Lost unless resynced**: `rejected`, batches the proxy refused because the queue was full, which on Keycloak 26.7 and later wait in the source's outbox instead; `failed`, batches the other cluster refused, listed in `failedBatches`, the latest 100 of them; an outbox's dead letters; and, outside the counters, a batch that the proxy discarded on shutdown and, on Keycloak 26.6, a batch the race guard sent without its lock, each with a log line.
  The other cluster misses these changes until you [resync](#failed-dispatches-and-resync) them from the active cluster, or requeue the dead letters.
  A batch that the proxy gave up after its maximum retry time is healed from the source's outbox on Keycloak 26.7 and later.
- **Delayed**: `pending` and `inFlight`, batches on their way; the proxy delivers them once the cluster is ready, in order; and an outbox's pending entries, which its nodes send once their destination is ready.
- **Superseded on purpose**: `droppedItems`, session updates that a later sign-out replaced; nothing to do.

The proxy keeps these counters and its list of failed batches in memory, with its queue, so they all reset when it restarts, and clearing the list resets the list only: after a restart, `failed` at `0` does not mean that nothing failed before it, so read the previous run's log for `rejected batch` lines.

### After a proxy restart

The proxy keeps the mode in its [state file](#the-state-file) and the queue in memory and its [spill](#memory-and-disk).
After a restart, it keeps its mode, but its queue is empty: a restart loses the batches still queued or being delivered, and the proxy deletes the spill files when it starts. <!-- L-4 -->
With the [direct route](#the-route-of-replication) in mode `BLUE` or `GREEN`, the nodes send their changes to each other while the proxy is down, so a restart with an empty queue loses no change, whether planned or not, and you need nothing of this section; the status after the restart shows whether the queue held batches, and the timeline records whether the last stop was graceful.
Users get no answer until the proxy runs again.
During a drain, and on the proxy route, the rest of this section applies.
On a graceful stop, the proxy logs one `WARN` line for each cluster whose queue holds batches or parked keys, with the number of batches in memory, how many of them were being delivered, the number and bytes of the spilled batches, their `seqId` range, the time the oldest was queued and the number of parked keys:

```text
WARN  [org.keycloak.switchyard.proxy.queue.ShutdownReport] (main) Shutdown discards the queue of GREEN: 120 batches in memory, 3 of them in delivery, and 40 spilled batches, of 52428800 bytes, seqId 4711 to 4870, the oldest queued at 2026-11-28T12:01:07Z, and 2 parked keys; they are lost, so clone the database of BLUE again or resync the users who changed since then
```

The line names no batch, user or resync body, as a queue can hold more batches than a log can carry, and the proxy does not read the spill files.
Do as the line says: clone the database of the other cluster again, or resync the users who changed since the time the oldest batch was queued, by their IDs, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.
A batch that was being delivered may have arrived; resyncing its users again does no harm.
The parked keys are changes that the cluster made itself while it was behind its spill; they are lost too, see [While a cluster is behind its spill](#while-a-cluster-is-behind-its-spill).
While Switchyard records or a drain is open, the [timeline](reference.md#the-status-json) records each stop with the counters of each cluster's queue, and each start with whether the last stop was graceful.
A crash or a forced kill logs nothing:

- while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone, as in steps 2 and 3 of the [procedure](#cutover);
- while `GREEN` is active, Keycloak cannot downgrade a database, so resync the users who changed since the last time the status showed no pending batches.

### A proxy that cannot be restarted

When the proxy fails while Switchyard records and does not come back, for example because its host is gone, Keycloak's users get no answer until traffic flows again. <!-- R-DOC-36 -->
Bypass the proxy at the load balancer or DNS name in front of it: send all traffic to the cluster that the mode routed to, the active cluster.
This loses the queue toward the other cluster and the routing of logins in progress, so users in the middle of a login start it again, and the other cluster is no longer a safe target for a switch or a rollback.

To restart the migration, start a proxy with the same state file, or a new one in the active cluster's mode, put it back in the traffic path, and then, as after a crash of the proxy:

- while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone, as in steps 2 and 3 of the [procedure](#cutover);
- while `GREEN` is active, Keycloak cannot downgrade a database, so resync the users who changed since the proxy failed, or give up the rollback.

### A proxy that points at the wrong cluster

If the proxy's mode names a cluster that is not the one your users have been working on, for example after you lost the state file and the proxy started in the default initial mode, do not switch with a cutover.
A cutover is refused while a cluster sleeps or a node does not record, also with `force`, because users would land on a cluster that lacks their changes. <!-- R-CAP-11 -->
Instead, decide which cluster holds the current state of your users, and restart the proxy on it:

1. Stop the proxy, and remove its [state file](#the-state-file), or start a new proxy on a new state directory.
2. Start the proxy with `switchyard.initial-mode` set to `BLUE` or `GREEN`, the cluster that holds the current state, and check the status page.
3. Continue as after a [crash of the proxy](#after-a-proxy-restart): the restart loses the queue, so clone again or resync the users who changed since.

### A full state volume

When the proxy cannot write its [state file](#the-state-file), for example because the volume is full, routing keeps working in the current mode, and the proxy keeps delivering batches.
It refuses every cutover and capture change with `503` and the cause, and logs `Cutover to … failed, the previous mode … stays` or `Capture change to … failed, the previous state stays`.
Free space on the volume, or make the directory writable again, and request the change again.

### A Keycloak node that dies

A Keycloak node sends each batch right after the transaction's commit.
A send that fails or times out leaves outbox entries on Keycloak 26.7 and later, which the cluster's other nodes send, so a node that dies after it wrote them loses nothing.
A node that dies between its commit and its dispatch, for example by a crash, a kill or an out-of-memory error, loses that batch without a log line, because nothing is left to log. <!-- L-31 -->
The other cluster misses those changes, so resync the users that the node changed in its last seconds, for example those whose logins or changes the access log shows shortly before the crash.
If you cannot tell which users those are, restart the migration while `BLUE` is active: stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone, as in steps 2 and 3 of the [procedure](#cutover); while `GREEN` is active, Keycloak cannot downgrade a database, so only a resync helps.

### Log categories

Raise the log level of Switchyard's categories when something goes wrong; both the extension and the proxy log under `org.keycloak.switchyard`.

- The extension, in Keycloak: `--log-level=INFO,org.keycloak.switchyard:debug`, or `KC_LOG_LEVEL=INFO,org.keycloak.switchyard:debug`.
- The proxy: `QUARKUS_LOG_CATEGORY__ORG_KEYCLOAK_SWITCHYARD__LEVEL=DEBUG`.

At `DEBUG`, the proxy logs each failed delivery with its retry and each failed read of a capture report with its cause, such as a failed TLS handshake, and the extension logs the provider each wrapper delegates to and the batches without a stored row to lock.
The `WARN` and `ERROR` lines already name what needs an action.

## The outbox

On Keycloak 26.7 and later, a node that cannot send a change keeps it in its cluster's outbox, Keycloak's table `OUTBOX_ENTRY` in the cluster's database, and the nodes of that cluster send it later, so the other cluster gets it without a resync.
Switchyard needs no option for it, and the [preflight check](#the-preflight-check) reports for each cluster whether it writes outbox entries.
Keycloak 26.6 has no such table: there, a node logs a change that it cannot send with the body of a resync, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

A node writes the changes of a transaction to the outbox, instead of sending them, when:

- the send to the proxy or to the other cluster fails, times out or is refused, for example by a full queue;
- the [race guard](#the-race-guard)'s lock is not taken within the dispatch timeout;
- a user or session of the change already has a pending entry, so the change does not overtake it.

The user's request succeeds in each case.
An entry names a user or a session, not its data; when a node sends it, it reads the current state, so the other cluster gets the latest state, not the one of the failed send.
A sign-out, a removed user, a revoked token, a used single-use record and a stored event cannot be read again, so the entry keeps them, encrypted with the [encryption key](#the-encryption-key).

Each node of the cluster looks for due entries every second and sends them to the destination of the [route](#the-route-of-replication), the proxy or the other cluster, at most 100 per round.
It retries a failed send after 100 milliseconds, doubling the wait up to one minute, and sends nothing while the destination is not ready; a send may take `outbox-send-timeout`, `5s` by default.
After a direct send that got no answer, a node waits until the other cluster can no longer apply that send, its deadline plus 5 seconds, before it sends the change again.

The status shows each cluster's pending entries, dead letters and the age of the oldest entry under `targets.<cluster>.capture.outbox`, and the cluster's verdict is `ATTENTION` with `OUTBOX_PENDING` while it has pending entries, and `PROBLEM` with `OUTBOX_DEAD_LETTERS` while it has dead letters.
The [metrics](#metrics) and the [alerts](#the-alerts) show the same.
A pending entry is only delayed: it is sent once its destination is ready.
The proxy refuses a switch with `OUTBOX_NOT_EMPTY` while either outbox holds an entry, see [Cutover](#cutover); an entry that arises during a drain does not hold the closing step.

A sign-out of all of a user's sessions that waits in the outbox can reach the other cluster after the user signed in again there, and then also ends the user's new sessions, so the user signs in again. <!-- L-46 -->
It happens rarely: on the other cluster, when the race guard's lock was not taken in time, and on the cluster that made the sign-out, while the proxy drains.
It never leaves a session open that should be closed.

### Dead letters

An entry becomes a dead letter when the destination refuses it as not applicable, with `422`, or when it keeps failing for `outbox-max-retry-time`, `1h` by default, counting only the time while its destination is ready.
The node logs it at `WARN` with the entry's type, its user or session and the realm's ID, for example `The outbox entry snapshot of user:1b2c… in realm 5d3a… is a dead letter: <reason>`.
A dead letter stays until you requeue or remove it, and it does not hold back later changes of its user or session, which may repair it.
A destination that becomes ready and not ready again, without end, restarts the retry time each time, so its entries never become dead letters; they stay pending, and the status, the metrics and the cutover's refusal show them. <!-- L-49 -->

To handle a dead letter, read the reason in the node's log line, fix the cause, usually a structural change that broke the [freeze](#the-freeze) or another [encryption key](#the-encryption-key), as for a [rejected batch](#failed-dispatches-and-resync), and requeue it.
Remove it only when the other cluster no longer needs the change, for example after you resynced its user, because a removed entry is never sent.

The calls go to the URL of the cluster that holds the entry, on the internal network, as an administrator with the `manage-users` role of the realm, with the variables of [Failed dispatches and resync](#failed-dispatches-and-resync); in the sandbox, `dev/outbox.sh` makes them:

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/switchyard/switchyard/outbox"
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/switchyard/switchyard/outbox/requeue?id=7c1e…"
curl -sS --fail-with-body -X DELETE -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/switchyard/switchyard/outbox?id=7c1e…"
```

The list shows the pending entries and the dead letters of the realm, oldest first, with the user or session, the attempts, the last error and the times, never the data.
Repeat `id` for more than one entry, or use `all=true` for every dead letter of the realm.
A requeued entry is sent again with its retry time restarted.
Each requeue and removal is logged at `INFO` with the number of entries, and the reference lists [the answers](reference.md#endpoints-of-the-extension).

## Failed dispatches and resync

When a change did not reach the other cluster, the on-call SRE resyncs it from the active cluster, which sends the current state of the users and sessions it names.

After each Keycloak transaction that changed users or sessions, the extension sends the changes to the proxy, or on the [direct route](#the-route-of-replication) to the other cluster, and waits up to the dispatch timeout.
Outside a switch the proxy answers once it has queued the batch and delivers it in the background, so the dispatch timeout covers only the way to the proxy, and a slow or busy cluster costs no change.
While a switch drains, in its closing step and in its entry step, the proxy delivers a batch before it answers, up to the forward timeout, then answers `queued` and goes on delivering.
In normal operation the status can therefore show a few pending batches for a moment.
<!-- R-DLV-8 -->
If that fails, the user's request still succeeds.
On Keycloak 26.7 and later, the node keeps the change in its cluster's [outbox](#the-outbox) and sends it later, and logs the failure only at `DEBUG`; you resync only the changes that the outbox could not keep.
On Keycloak 26.6, which has no outbox, the extension logs a `WARN` line with the request body of a resync that covers every user and session of the change:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Dispatch failed for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]: HttpTimeoutException: request timed out; to resync, send {"users":["1b2c…"],"sessions":[]}
```

On Keycloak 26.7 and later, a node that can write the change neither to the other cluster nor to the outbox, for example because the database refused the entry, logs the same body at `WARN` with `Could not write batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…] to the outbox: …; to resync, send {…}`.

On Keycloak 26.6, the extension logs the `Dispatch failed` line also when the proxy rejects the batch because the queue for the other cluster is full (`switchyard.queue.max-size`), with the reason `the proxy responded 503`.
The proxy then logs only when the queue becomes full and when it accepts batches again, and counts the rejected batches as `rejected` in the status; the Keycloak log is the one place to find them.
A full queue usually means the other cluster has not been ready for a long time; resync once its queue drains.

The proxy retries a batch whose delivery fails with an error or a status other than `204` and `422`, with growing waits, and holds back the later batches of the same users and sessions.
When the batch has failed for longer than `switchyard.delivery.max-retry-time`, counting only the time while the other cluster is ready, it drops the batch, counts it as `failed`, lists it in `failedBatches` among the latest 100, and logs the body to resync:

```text
WARN  [org.keycloak.switchyard.proxy.queue.Deliverer] (vert.x-eventloop-thread-1) Gave up delivering batch 6f1c… (seqId 42) to cluster GREEN: gave up after PT5M of failing deliveries: HTTP 500; to resync, send {"users":["1b2c…"],"sessions":[]}
```

On Keycloak 26.7 and later, the proxy also asks the cluster that sent the batch to write outbox entries for its users and sessions, whose nodes then send their current state, so the batch heals without you once that outbox is empty; the proxy logs `Gave up asking cluster BLUE for outbox entries after PT5M with …: realm …; to resync, send {…}` when that request keeps failing.
Otherwise, resync it once the cluster applies batches again; the later batches of the same users then proceed, and a switch in its closing step no longer waits for the batch.

The body names users, sessions, revoked tokens and stored events by ID only, without credentials or other personal data, for example `{"users":["1b2c…"],"sessions":[],"revokedTokens":[{"id":"9a7d…","expiresAt":1794778570466}],"events":[{"id":"4e5f…","time":1794778510466}]}`; admin events are listed as `adminEvents` in the same form.
A resync makes the extension read the current state of these users and sessions and send it to the other cluster.
It sends a user that no longer exists as a removal, and a session that no longer exists as a sign-out.
It sends a revoked token only while the source still has it, and a stored event as stored, only while the source's event store still holds it.
The other cluster stores an event that it already has only once.

The line names single-use records only by the hash of their key and their expiry time, as `SINGLE_USE_PUT <hash> expires <time>` or `SINGLE_USE_REMOVE <hash>`, because a key can be a bearer secret.
A resync cannot send them; <!-- L-17 --> they are short-lived, and a user whose device authorization or pushed request was lost starts it again.

A proxy shutdown logs no such line for the batches it discards; it logs one line per cluster with their counts, see [After a proxy restart](#after-a-proxy-restart).

On Keycloak 26.6, the [race guard](#the-race-guard) logs a line in the same form for a batch it sent without the lock; resync it as well.

Send each resync to the URL of the cluster that sent the batch, on the internal network, not through the public port, which answers `404` for the endpoint.
Send them while the mode is the steady mode of that cluster, `BLUE` or `GREEN`, as an administrator with the `manage-users` role of the realm.
The commands need `jq` and the variables `BLUE_URL`, `ADMIN_USERNAME` and `ADMIN_PASSWORD`; set `BLUE_URL` to `BLUE`'s URL, such as `https://keycloak-blue.internal:8443`.
In the sandbox, `BLUE_URL` is `BLUE_ADMIN_URL` without the trailing `/admin/`, and `dev/.generated/sandbox.env` sets the other two.

Here the mode is `BLUE`.
Collect the lines from the Keycloak log of each `BLUE` node, here `keycloak.log` in Keycloak's plain-text format, and the proxy's lines for batches from `BLUE`, here from `proxy.log`:

```shell
grep -h -E 'Dispatch failed for batch|Guard timed out for batch|Could not write batch' keycloak.log proxy.log \
  | grep -v '"users":\[\],"sessions":\[\]}$' \
  | sed -E 's/.* of realm ([^ ]+) with .*; to resync, send (\{.*\})$/\1 \2/' > resync.txt
```

Get an admin token and send each line:

```shell
TOKEN=$(curl -sS --fail-with-body -d grant_type=password -d client_id=admin-cli \
  --data-urlencode "username=$ADMIN_USERNAME" --data-urlencode "password=$ADMIN_PASSWORD" \
  "$BLUE_URL/realms/master/protocol/openid-connect/token" | jq -r .access_token)
while read -r realm body; do
  curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    --data "$body" "$BLUE_URL/admin/realms/$realm/switchyard/resync"
  echo
done < resync.txt
```

The second `grep` skips the lines whose batch held only single-use records, which have nothing to resync.
The `admin-cli` token is valid for one minute by default; for a long list, get a new token in the loop.

The extension answers `202` with the resync's `outcome`: `applied` on the other cluster, `queued` for later delivery, or `failed` as not applicable there; the reference lists [the other answers](reference.md#endpoints-of-the-extension).

A resync sends the current state, so it heals lost changes but would overwrite a newer change on the other cluster.
It also makes the other cluster's sessions match: a user's resync sends all the user's sessions and removes the user's other sessions there, and a session's resync removes the client sessions that this cluster no longer has.
This heals a lost sign-out and a lost consent revocation as well.
That is why the proxy accepts it only in a steady mode and only from the active cluster, where the other cluster cannot have a newer change.
After a switch, the resync from the log of the previous cluster no longer applies: check those users on the now active cluster, correct them there if needed, and the correction replicates as usual.

A `WARN` line that starts with `Capture failed in realm` means the extension could not read the changes at all; it names the realm and the users or sessions, and has no resync body.
Resync those users and sessions with a body you write yourself, for example `{"users":["<user ID>"],"sessions":[{"id":"<session ID>","userId":"<user ID>"}]}`.

Batches that the other cluster rejected as not applicable, for example because a role that the change names doesn't exist there, count as failed in the status, and the proxy logs a `WARN` line `Cluster … rejected batch …` with the reason and the body to resync them, which the status JSON lists as `resync` too.
Fix the cause, usually a structural change that broke the freeze or a different [encryption key](#the-encryption-key), and resync with that body.

The status keeps the latest 100 failed batches of each cluster in `failedBatches`, in the order they failed, and counts the earlier ones in `failedBatchesOmitted`; the proxy's log has the line and the body of every failure.
While either one is not empty, the cluster's verdict is `PROBLEM` with `FAILED_BATCHES`, the advice asks for a resync, and a switch to that cluster is blocked, as the status page's note shows; `failed` keeps counting every failure since the proxy started.
After you resynced the users and sessions of the failed batches, clear the list so that the verdict, the advice and the switch no longer wait for it:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"target":"GREEN"}' "$MANAGEMENT_URL/q/switchyard/queue/failed/clear"
```

The proxy answers `200` with the number of failed batches it cleared, logs an `INFO` line with that number and the address that asked, and keeps `failed`; clearing never refuses, whatever the mode or the cluster's readiness, and a purge of the cluster's queue clears the list as well.
Clear the list only after you resynced every failed batch, those beyond the latest 100 included: read their lines in the proxy's log, as the status lists only the latest 100.

## The race guard

A Keycloak cluster with several nodes can change the same user or session on two nodes at the same moment.
To keep the other cluster from ending up with the older change, the extension sends each batch under a database lock on the batch's users and sessions, the race guard; the [architecture guide](architecture.md#the-race-guard) describes how.
The guard is always on and has no option.

What you may notice:

- A Keycloak request can wait up to about twice the dispatch timeout after its commit, once for the lock and once for the proxy, or the other cluster on the direct route.
- Keycloak's own writes to a locked user or session wait as well, at most for the dispatch timeout.

If the lock stays taken for the whole dispatch timeout, for example during a long write to the same user or a send from the [outbox](#the-outbox), the extension on Keycloak 26.7 and later writes the batch to the outbox, which sends it later under the lock, and logs this only at `DEBUG`.
On Keycloak 26.6, it reads and sends the batch without the lock, marks it unguarded, and logs:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Guard timed out for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…], sending it unguarded; to resync, send {"users":["1b2c…"],"sessions":[]}
```

Such a batch can overtake an older one and deliver the older state last.
Resync it once the queue has drained, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

For a user of a user federation without import, the guard locks the row that Keycloak keeps for the user's local data.
A batch without any stored row to lock, for example for such a user without local data whose sessions are kept only in memory, is sent without the lock, and logs only at `DEBUG`, with `No stored rows to lock for batch …`.
If two nodes change such a user at the same moment, resync the user.
For the same reason, a node can send a change of such a user or session while another node writes an outbox entry for it, and the older state can arrive last, until the next change or the outbox sends it again. <!-- L-48 -->

A batch that holds only single-use records, revoked tokens or stored events needs no lock and is sent right after the commit.

Switchyard's tests run on PostgreSQL only; on MySQL, MariaDB, Oracle and SQL Server, the guard relies on Hibernate's support for row locks on that database.

## What Switchyard replicates

The administrator and the migration consultant check here whether a deployment's data reaches the other cluster: users with everything Keycloak stores for them, their sessions, and a few short-lived records.

### User changes

The extension sends a user to the other cluster when Keycloak writes a change to it, with or without a Keycloak event, with or without the user cache, and also with the `stateless` feature.
This covers changes that emit no event, such as a login with a recovery code, the counter of an HOTP or a WebAuthn credential, a password rehash, a changed credential label or position, a periodic user federation sync, and an extension that changes users through Keycloak's API.
A removed user reaches the other cluster as a removal.

A login or a refresh sends only the session, not the user, because the user did not change.
So a user change that the other cluster missed, for example in a batch that a full queue rejected, does not heal with the user's next login; resync the user, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

Changes that bypass Keycloak's user API, for example directly in the database, are not captured, so the [preconditions](#preconditions) rule them out; a user changed this way reaches the other cluster only with a resync.
User-managed access (UMA) permissions, the resources that users own and the permissions they share and request, are not sent, because Keycloak keeps them in the authorization store, not with the user. <!-- L-26 -->
So the proxy refuses their writes while Switchyard records, see [The freeze](#the-freeze); only a permission request that a requesting party makes at the token endpoint passes, and is missing on the other cluster after a switch, so the party asks again.
An administrator's **Clear user cache** changes no user, so the extension sends nothing for it.
**Remove imported users** and **Unlink users** of a user federation change users in bulk, so they are frozen, see [Preconditions](#preconditions).

### Users of a user federation without import

A user federation without import, such as LDAP with import off, keeps its users in the federation, and Keycloak keeps no user row for them.
Keycloak stores what the federation does not hold locally: OTP, recovery code and WebAuthn credentials, required actions, role mappings, group memberships, identity provider links, consents, the time of an administrator's sign-out of all sessions, and attributes that the federation's mappers keep in Keycloak.
The extension sends these to the other cluster as for any other user, together with the user's sessions, so a user who set up OTP on one cluster logs in with it on the other, and a removed credential, role or consent holds on both.

The extension reads and writes this data in Keycloak's own storage and never calls the federation for it, so it adds no load to the directory.
What the federation itself stores, such as the password in LDAP, stays in the federation, which both clusters share, see [Preconditions](#preconditions).
When an administrator removes such a user, the other cluster removes the user's local data and sessions, also without calling the federation.

A resync of such a user sends the user's local data and sessions, as for any other user.

### Verifiable credentials

With the OID4VC feature enabled, Keycloak 26.7 and later store verifiable credentials for users, and the credentials issued from them.
The extension sends them with the user, and the other cluster stores them with the same IDs.
A cluster on a Keycloak version that does not store them, for example 26.6 after a rollback, applies the rest of the user and logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.VerifiableCredentialWriter] (executor-thread-1) User 1b2c… has verifiable credentials on the source's Keycloak 26.8.2, which this Keycloak version does not store
```

The cluster on the newer version keeps them, so they are back after the next switch to it. <!-- L-25 -->

### Single-use records

Keycloak keeps some short-lived records in its single-use store, outside the user and session data.
Switchyard replicates them, so a step that one cluster started can finish on the other, and a record that one cluster used up cannot be used again on the other:

- device and user codes of the device authorization flow, and their approval;
- CIBA requests and their results;
- pushed authorization requests, whose keys Switchyard translates between Keycloak 26.6 and 26.8;
- SAML artifacts;
- used action tokens, such as a password reset link, used OTP codes, DPoP proofs, and client assertions and JWT authorization grants, whose keys Switchyard translates between Keycloak 26.6 and 26.7 or later; <!-- R-APL-29 -->
- revoked tokens, also with the `stateless` feature, which keeps them in the database instead of the single-use store.

Authorization codes stay on the cluster that issued them, because the proxy routes their redemption there.
The records carry credential material, see [Protect the replicated data](#protect-the-replicated-data); the logs show only the hash of their keys.

### Service accounts

A client's service account gets its tokens with the client credentials grant.
By default, Keycloak stores no session for it, so there is nothing to replicate, and the client gets its next token from whichever cluster serves it.

If the client enables **Use refresh tokens for client credentials grant** in its advanced settings, Keycloak stores the session and issues a refresh token, and the extension replicates the session like a user's.
The refresh token then works on the other cluster after a switch, also before its first refresh.
RFC 6749 advises against refresh tokens for this grant, and Keycloak 26.8 deprecates the setting and logs a warning for each such token request.

### Stored events

With **Save events** enabled in a realm's user events settings or admin events settings, Keycloak stores its user or admin events, for example for an audit.
The extension sends each stored event to the other cluster, which stores it with the same ID and time, also when its own event settings would not save it.
So each cluster's event history covers the whole migration window, including the events of the cluster that was not active, and an audit after a switch or a rollback finds every event in one place.
The other cluster's listeners don't see these events, and each cluster expires its events with the realm's expiry settings.

Only stored events are replicated.
Events that Keycloak does not store, for example event types that the realm does not save, reach only the event listeners of the cluster where they happen.

A newer Keycloak version can add event types that the other cluster's version does not know.
The other cluster then skips such an event, applies the rest of the batch, and logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.StoredEventWriter] (executor-thread-1) Skipped the stored user event 4e5f… of the unknown type … from Keycloak 26.8.2
```

With Keycloak's metrics enabled (`--metrics-enabled=true`), the counter `switchyard_apply_skipped_events_total` on the management port's `/metrics` counts the skipped events, with the tag `kind` set to `user` or `admin`.
A skipped event is in the history of the cluster where it happened only.

## Custom extensions

This section is for teams that run Keycloak with their own providers, and for the migration consultant who checks a customer's deployment: which kinds of extension work with Switchyard, which need a test, and which don't work.
Test your providers with Switchyard before the upgrade, in the [Compose example](../examples/compose/README.md#choose-the-versions-and-the-realm), which loads the JARs of its `providers/` directory into both clusters.

| Kind of extension | With Switchyard |
|---|---|
| Authenticators, required actions, protocol mappers, themes, REST endpoints and other providers that change users and sessions through Keycloak's API | Work; their changes to users and sessions are captured. |
| Writes from scheduled tasks and background jobs through Keycloak's API | Work; they are captured like any other write while Switchyard records. |
| Event listeners, such as audit or provisioning listeners | Work, but see each event only on the cluster where it happens, see below. |
| User storage providers and user federations | Need a test: users with import are replicated like local users, users without import through Keycloak's local storage, see [Users of a user federation without import](#users-of-a-user-federation-without-import); the federation itself must be the same on both clusters. |
| Custom credential types | Need a test: credentials that Keycloak stores for a user are replicated with the user. |
| Your own user provider, user federated storage, event store, single-use store or revoked token store | Need a test, and the right order, see below. |
| A replaced user session provider | Needs a test: works if it keeps Keycloak's persistent sessions in the database, see below. |
| Custom JPA entities and their tables | Not replicated, see below. |
| Code that casts a user or the user provider to a concrete class | Fails, see below. |

**REST endpoints of your own** are unknown to the proxy's built-in rules, so it refuses their writes while Switchyard records until a rule of your rules file opens or freezes them; find them while Switchyard sleeps, see [Find unknown writes while Switchyard sleeps](#find-unknown-writes-while-switchyard-sleeps).
Open an endpoint only if its writes change users and sessions through Keycloak's API, which Switchyard replicates.

**Custom JPA entities and tables** are not replicated: Switchyard knows only Keycloak's own user and session data.
Treat them as part of the freeze, so nothing writes them during the migration window, or migrate their changes to the other cluster yourself.

**Casts to concrete classes fail.**
Switchyard wraps the user provider and the user models it returns in proxies that implement only interfaces, so a cast such as `(UserAdapter) user` or `(JpaUserProvider) session.users()` throws a `ClassCastException`.
Use the interfaces, such as `UserModel` and `UserProvider`, instead.

**Provider order.**
Switchyard wraps five provider types: the user provider, the user federated storage, the event store, the single-use store and the revoked token store.
Its wrapper has the order `100`, so Keycloak selects it, and it delegates to the provider with the highest order below it.
A provider of your own of these types needs an order below `100` and higher than, not equal to, the order of every other provider of its type, so Switchyard delegates to it and captures its writes.
Don't select your provider with an option such as `--spi-user--provider`, `--spi-user-federated-storage--provider`, `--spi-events-store--provider`, `--spi-single-use-object--provider` or `--spi-revoked-token--provider`: Keycloak then bypasses the wrapper, Switchyard does not see its writes, and the extension logs at startup:

```text
WARN  [org.keycloak.switchyard.spi.Wrapping] (main) Keycloak uses the SingleUseObjectProvider provider '…' instead of 'switchyard', so Switchyard does not see its writes; do not select a provider for this SPI
```

With a bypassed single-use store or revoked token store, the records it keeps, such as pushed authorization requests and revoked tokens, are not replicated.
Options of the wrapped providers themselves, such as `--spi-single-use-object--infinispan--…` or `--spi-events-store--jpa--…`, keep working, because the wrapper only delegates.

**Replaced session providers.**
Switchyard does not wrap the user session provider: it reads sessions through Keycloak's session API, writes the sessions it receives into Keycloak's persistent sessions in the database, and lets the session provider load them from there.
A replaced session provider works if it keeps Keycloak's persistent sessions in the database, as Keycloak's own provider does since Keycloak 26.0; one that keeps sessions elsewhere does not receive the replicated sessions.

**Event listeners** don't see the changes that Switchyard applies from the other cluster, because Switchyard applies them without user or admin events.
Each event reaches the listeners of the cluster where it happens, once; so a listener that audits or provisions sees every event as long as it runs on the active cluster, and the cluster that only receives changes stays silent.
Stored events are replicated to the other cluster's event store, see [Stored events](#stored-events).

## Metrics

The extension and the proxy expose metrics in the Prometheus format: what each node captures, also what it would capture while Switchyard sleeps, and the proxy's queue, delivery, replication lag, hold and freeze.
The [reference](reference.md#metrics) lists every metric with its type, tags and meaning.
The folder `examples/metrics/` of the distribution holds a Grafana dashboard, example alerts and the Prometheus configuration that the [developer sandbox](sandbox.md) uses.

### Turn the metrics on

Enable Keycloak's metrics on both clusters; `--metrics-enabled` is a build option, and `--http-metrics-histograms-enabled` adds the latency histograms that the dashboard's heatmaps of logins and token requests need:

```shell
bin/kc.sh build --metrics-enabled=true
bin/kc.sh start --optimized --http-metrics-histograms-enabled=true
```

Keycloak serves its metrics and the extension's on the management port, `:9000/metrics`, or below Keycloak's [context path](#keycloak-on-a-context-path) if it has one, such as `:9000/my-keycloak/metrics`.
Without `--metrics-enabled=true`, the extension counts nothing and takes no time for its metrics.

The proxy always serves its metrics on its management port, `:9000/q/metrics`, without the shared secret and with the port's TLS settings, next to the status page.
They hold no secret and no ID, but tell the mode, the queues, the names of the rules that refused writes and the keys of unknown writes, which name the paths of extensions, so keep the port on the internal network, as for [the status page](#the-status-page).
Besides Switchyard's, the proxy serves the JVM's metrics, such as the heap, the garbage collection and the uptime, and no metrics per request path.

### Scrape the nodes and the proxy

Each Keycloak node reports only its own metrics, so Prometheus scrapes every node, and a label tells which cluster each belongs to.
The scrape configuration of [`examples/metrics/prometheus/prometheus.yaml`](../examples/metrics/prometheus/prometheus.yaml) does this for one node per cluster; list all nodes of a cluster as its targets:

```yaml
scrape_configs:
  - job_name: switchyard-proxy
    metrics_path: /q/metrics
    static_configs:
      - targets: ["switchyard-proxy:9000"]
  - job_name: keycloak-blue
    metrics_path: /metrics
    static_configs:
      - targets: ["kc-blue-1:9000", "kc-blue-2:9000"]
        labels:
          cluster: BLUE
  - job_name: keycloak-green
    metrics_path: /metrics
    static_configs:
      - targets: ["kc-green-1:9000", "kc-green-2:9000"]
        labels:
          cluster: GREEN
```

Use `BLUE` and `GREEN` as the values of `cluster`, as the proxy names the clusters, since the dashboard and the alerts compare the two.
With TLS on a management port, add `scheme: https` and the `tls_config` that trusts its certificate authority, as the comments of the file show.
To get a cluster's total, sum over its nodes, for example the items that `BLUE` captures per second, by type:

```promql
sum by (type) (rate(switchyard_capture_items_total{cluster="BLUE"}[5m]))
```

### Size the queue from the metrics

While Switchyard sleeps and Keycloak's metrics are on, each node counts the items it would send if it recorded, with the tag `state="SLEEPING"`, without reading or sending anything.
Turn the metrics on some days before the upgrade, and read the rate at your busiest time:

```promql
sum by (type) (rate(switchyard_capture_items_total{cluster="BLUE", state="SLEEPING"}[5m]))
```

Multiply each type's rate by its size and add them up, to get the bytes per second that the queue for `GREEN` grows by while `GREEN` is not ready:

| Item type | Size | Sent for |
|---|---|---|
| `SESSION_SYNC` | 2.0 KB | each login (two items, see [Size the queue](#size-the-queue)), refresh and other change to a session |
| `USER_UPSERT` | 1.9 KB | each change to a user |
| `SESSION_LOGOUT` | 0.7 KB | each logout |
| `TOKEN_REVOKE` | 0.6 KB | each revoked token |

The sizes come from the end-to-end tests, with a session of one client and a user with a password and two realm roles, each item in a batch of its own; plan with a margin as [Size the queue](#size-the-queue) says.
Count the other types, such as single-use records and stored events, as a session, and more for stored admin events that include representations.
Divide `switchyard.queue.max-size` by the sum to get the time the queue bridges, and compare it to the time the clone and the start of `GREEN` take.
Once Switchyard records, `sum(rate(switchyard_capture_batch_bytes_sum{cluster="BLUE"}[5m]))` gives the bytes per second that the nodes send, and `switchyard_queue_bytes` the bytes that the proxy holds.

### The dashboard

Import [`examples/metrics/grafana/switchyard.json`](../examples/metrics/grafana/switchyard.json) into Grafana; it has two variables:

- **Data source**: the Prometheus that scrapes the nodes and the proxy.
- **Target cluster**: the cluster the proxy delivers to, `GREEN` for an upgrade from `BLUE`; the panels of the queue, the delivery and the replication lag show the queue for this cluster, the panels of the capture show the other cluster's nodes, and the panel of the applies shows this cluster's nodes.
  Switch it to `BLUE` for a rollback.

The annotation **Draining** shades the time series while the proxy drains, so you see whether a peak in the lag, the held requests or the queue falls into a switch.
The top row shows the mode, each cluster's readiness, the queue for the target cluster and whether that queue spills to disk at a glance; it does not depend on the variable, except for the queue and the spill.

The row **Spill** shows, for the target cluster, the memory against its limit, the disk of the spill against its unread bytes, the mean and the maximum time of a write, and an estimate of the time until the spill is read back.
The estimate divides the unread bytes by the rate at which they fell over the last 5 minutes, and it appears only while they fall.
The row shows the lost batches, the parked keys, the resyncs of the parked keys by outcome and the items that the target cluster wrote while it was behind its spill, by type and action.
The cluster behind its spill is the one whose queue spills, so these panels show the target cluster's own writes.

The row **Outboxes and direct replication** shows both clusters side by side, whatever the target variable says.
It has the pending entries and the dead letters of each cluster's outbox, the age of the oldest pending entry and of the oldest entry of either status, the rates at which entries are written, sent, dead-lettered and removed, and the rates of direct sends by origin and outcome.
The panels of the queue, the delivery and the replication lag, and the oldest queued batch, name the proxy route in their titles: they measure replication through the proxy, not the direct route.

Read the row with these three caveats:

- **Maximum, not sum**: every node of a cluster reads the same outbox, so the counts and ages show the highest value that a cluster's nodes report, and summing them would count each entry once per node.
  Each node counts at its own pace, so a value can lag a change by a node's refresh.
  The rates of entries and of direct sends are per node, so they show the sum of the nodes' rates.
- **Zero is not always zero**: a node reports `0` before its first count, and on Keycloak 26.6, which has no outbox, so a zero is a real count only on a cluster whose nodes have counted.
- **No data is not zero**: a cluster with no scraped node, or a metric that no node reports, shows no data in the panels; the pending entries and the dead letters have a panel for each cluster, so each cluster's missing data shows by itself, as a gray No data tile; green means a count of zero, and a gray tile never means healthy.
  Check the scrape targets of that cluster before you read it as an empty outbox.
  The alerts below never turn missing data into zero: a cluster without a value raises no alert, and an alert that was firing resolves once its series disappears, which does not mean that the outbox is empty or healthy.
  A node that stops reporting keeps its last value until its series goes stale, which can delay the end of an alert.

### The alerts

[`examples/metrics/prometheus/switchyard-rules.yaml`](../examples/metrics/prometheus/switchyard-rules.yaml) holds example alerts in three groups by their label `severity`; the file states each expression and threshold, which are starting points to tune.

| Alert | Severity | Means | What to do |
|---|---|---|---|
| `SwitchyardOldestBatchTooOld` | `page` | Changes for a cluster have waited for more than a minute. | Check that the target cluster is ready and applies, and the status for failed batches. |
| `SwitchyardQueueNearLimit` | `page` | A queue is over 80% of its limit, `switchyard.queue.max-size`, or `switchyard.queue.memory-size` for a queue that cannot spill; when it is full, the proxy rejects batches. | Bring the target cluster back; a higher limit needs a restart of the proxy, which loses the queue, so size it before the upgrade. |
| `SwitchyardBatchRejected` | `page` | A full queue rejected batches, so the clusters differ. | Free the queue as above, then [resync](#failed-dispatches-and-resync) from the nodes' logs. |
| `SwitchyardDeliveryFailed` | `page` | The proxy gave up on a batch, so the clusters differ. | Find the batch in the status and the proxy's log, its reason in the target's log, and resync. |
| `SwitchyardSpillBatchLost` | `page` | The proxy could not read a record of a spill, so it lost batches and the cluster needs a new clone. | Read the proxy's log for the record, check the disk of the spill directory, then clone the cluster again. |
| `SwitchyardParkedResyncFailed` | `page` | A resync of the parked keys of a cluster failed, so snapshots that it wrote may be stale on the other cluster. | Check the proxy's log and the cluster's readiness, then resync the users and sessions by hand. |
| `SwitchyardParkedKeyLost` | `page` | The proxy could not keep the key of a snapshot that a cluster wrote while it was behind its spill. | Check the disk of the spill directory and the proxy's log, then resync the users and sessions it names. |
| `SwitchyardOutboxDeadLetter` | `page` | A cluster's outbox holds a dead letter, a change that it gave up sending, so the clusters differ and a cutover is refused. The alert uses the maximum of the cluster's nodes and has no delay. | List the entries with the [outbox calls](reference.md#for-operators-1), find the reason in the Keycloak log, then requeue or remove them. |
| `SwitchyardOutboxPendingTooOld` | `warning` | The oldest pending entry in a cluster's outbox has waited more than a minute for 5 minutes, so its destination does not accept changes. | Check that the proxy, or the other cluster on the direct route, is ready, and the nodes' log for failed sends. |
| `SwitchyardSendTimeouts` | `warning` | More than 1% of a cluster's sends to the proxy time out, and those changes wait for a resync. | Check the proxy's load and the network; the extension's `dispatch-timeout` sets the limit. |
| `SwitchyardAppliesRejected` | `warning` | A cluster's nodes refuse batches from the proxy. | Read the reason in the Keycloak log, such as a wrong secret, key or version. |
| `SwitchyardDrainingTooLong` | `warning` | The proxy has drained for 15 minutes. | Check the status for the pending and in-flight batches and the target's readiness, or [finish the switch](#while-draining). |
| `SwitchyardDeliverySaturated` | `warning` | All delivery slots are busy and the queue grows. | Check how fast the target applies, or raise `switchyard.delivery.concurrency`. |
| `SwitchyardClusterNotReady` | `warning` | A cluster that the mode needs is not ready. | Check its nodes and the readiness probe. |
| `SwitchyardItemsBehindSpill` | `warning` | A cluster wrote while the proxy still held its changes in a spill. | Look for a workflow or a client that calls that cluster directly while the other cluster is served. |
| `SwitchyardUserDeleteBehindSpill` | `warning` | The proxy forwarded the deletion of a user that a cluster behind its spill sent; it cannot be undone. | Find the user in the proxy's log, and the workflow or client that deleted it. |
| `SwitchyardSpillWriteSlow` | `warning` | A write to a spill took more than 150 ms, which shows a disk that stalls or too little room for the cache in the proxy's memory limit. | Check the disk and the memory limit of the proxy. |
| `SwitchyardProxyRestarted` | `info` | The proxy restarted in the last 5 minutes, which loses the queue. | See [After a proxy restart](#after-a-proxy-restart). |
| `SwitchyardMixedVersionsInCluster` | `info` | The nodes of a cluster have run different extension versions for 30 minutes. | Finish the rolling update, or find the node that did not restart. |
| `SwitchyardWritesRefused` | `info` | The freeze refused writes. | Expected during a switch; otherwise find who sends them, see [What callers see](#what-callers-see). |

## Tracing

With OpenTelemetry tracing enabled in Keycloak and in the proxy, one trace follows each batch from the Keycloak request that changed a user or session, through the proxy's queue, to the apply on the other cluster, and shows the latency each hop adds.
Tracing is off by default.

Enable it in Keycloak on both clusters; `--tracing-enabled` is a build option, so build with it or don't start with `--optimized`:

```shell
bin/kc.sh build --tracing-enabled=true
bin/kc.sh start --optimized --tracing-endpoint=http://otel-collector:4317 --tracing-service-name=keycloak-blue
```

The extension uses Keycloak's tracing and has no option of its own.
Enable it in the proxy with Quarkus' properties:

| Property | Environment variable | Value |
|---|---|---|
| `quarkus.otel.sdk.disabled` | `QUARKUS_OTEL_SDK_DISABLED` | `false` to enable tracing; the proxy sets `true`. |
| `quarkus.otel.exporter.otlp.endpoint` | `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT` | The OTLP endpoint of your collector, for example `http://otel-collector:4317`. |
| `quarkus.otel.service.name` | `QUARKUS_OTEL_SERVICE_NAME` | The service name, for example `switchyard-proxy`. |

The other [Quarkus OpenTelemetry options](https://quarkus.io/guides/opentelemetry), such as sampling and TLS to the collector, apply as well.
Sample all traces while you measure: with a ratio below one, each component samples on its own, and a trace can miss a hop.

A trace of a batch has these spans:

| Span | Recorded by | Covers |
|---|---|---|
| `switchyard dispatch` | the extension on the source, as a child of the Keycloak request's span | the race guard's lock, the read of the batch and the call to the proxy, which the Keycloak request waits for after its commit; the guard's retries and timeout are events on it |
| `switchyard ingest` | the proxy | the ingestion, including the immediate delivery when the target is ready |
| `switchyard deliver` | the proxy, one per attempt | the delivery to the target; a later attempt continues the trace of the batch |
| `switchyard apply` | the extension on the target | the apply in Keycloak's transaction |

Each span carries the batch ID (`switchyard.batch.id`), the realm, the source and target cluster, the source's Keycloak version, the item types with their counts, such as `USER_UPSERT=1,SESSION_SYNC=1`, whether the race guard's lock was held, and the outcome; the proxy's spans also carry the `seqId`.
They carry no user ID, session ID, single-use key or credential material.
While draining, the proxy records [the hold](#the-hold) of a public request as a child span `switchyard hold` of the request's span, with the target, the number of keys it waited for and the outcome (`released`, `cancelled`, `timeout` or `overflow`; the last two are errors; `cancelled` means the client disconnected and its slot was freed), and links to the ingest spans of up to 10 batches it waited for.

With tracing and metrics on, Keycloak and the proxy attach a recent sampled trace to their histograms as an exemplar, such as a delivery's trace on the proxy's `switchyard_replication_lag_seconds`, so a dashboard can lead from a slow request or delivery to its trace.
To see the exemplars, follow Keycloak's guide [Analyzing outliers and errors with exemplars](https://www.keycloak.org/observability/exemplars) for the nodes and the proxy alike: enable exemplar storage in Prometheus, scrape with the protocol `OpenMetricsText1.0.0` only, as the proxy, like Keycloak, answers with the plain text format, which has no exemplars, whenever Prometheus also offers that, link the Prometheus data source to your traces, and turn on exemplars in the dashboard's queries.
The files of `examples/metrics/` leave exemplars off.
Grafana's link from an exemplar to a data source asks for a TraceQL query, which a Jaeger data source does not answer, so with Jaeger give the destination a URL to the trace in the Jaeger UI instead, such as `https://jaeger.example.com/trace/${__value.raw}`, written with `$${__value.raw}` in a provisioning file, which Grafana would otherwise read as an environment variable.

The [developer sandbox](sandbox.md) runs Jaeger and enables tracing by default, and its Prometheus and Grafana show the exemplars.

## What users and operators may notice

These are the limitations of this release that users and operators may notice, what causes each, and what to do about it.

Delivery and switching:

- One user's changes are applied on the other cluster one at a time, in order, so a user that changes very often, or a slow target, makes that user's batches wait in the queue and arrive later. <!-- L-1 -->
  The total throughput is bounded by the [concurrent deliveries](reference.md#options-of-the-proxy) per target.
  Outside a switch, the proxy answers the extension once a batch is queued; while a switch drains, a batch that exceeds the forward timeout queues up and is delivered later, so the other cluster shows the change later.
- The proxy runs as a single instance and keeps its queue in memory and its [spill](#memory-and-disk), so it is a single point of failure for public traffic during the migration window. <!-- L-4 -->
  A restart keeps the mode in the [state file](#the-state-file), and starts in the configured initial mode only without one, but loses the queued changes, in memory and in the spill files, which the proxy deletes when it starts.
  With the [direct route](#the-route-of-replication) in mode `BLUE` or `GREEN`, the clusters send their changes to each other without the proxy, so a restart with an empty queue, planned or not, loses no change; users still get no answer until the proxy runs again, and a drain sends every change through the proxy.
  A graceful stop logs per cluster the number of its lost batches, in memory, in delivery and spilled, their `seqId` range and the time the oldest was queued; a crash or a forced kill does not, so a sign-out or a revocation in a lost batch does not hold on the other cluster, and no log line names it.
  While `BLUE` is active, restore the guarantee by stopping `GREEN`, cloning `BLUE`'s database again and starting `GREEN` on the new clone; while `GREEN` is active, Keycloak cannot downgrade a database, so resync the users who changed since the crash, see [After a proxy restart](#after-a-proxy-restart).
  Several proxy instances run only while Switchyard sleeps, and you [replace the proxy](#replace-the-proxy) only then.
- While two proxy instances run, for example during a rolling update of the proxy, each writes the whole state file, so one can drop the other's change of the mode or the capture state and its timeline entry. <!-- L-33 -->
  Update the proxy only while Switchyard sleeps, and change neither the mode nor the capture state during the update.
- A Keycloak node that dies between a transaction's commit and the dispatch of its batch loses that batch without a log line, so the other cluster misses the change until you resync the users it touched, see [A Keycloak node that dies](#a-keycloak-node-that-dies). <!-- L-31 -->
  A dispatch that fails or times out leaves [outbox](#the-outbox) entries on Keycloak 26.7 and later, which the cluster's nodes send later, and is logged with the users and sessions to resync on Keycloak 26.6; a crash leaves neither behind.
  Where you cannot tell which users the node touched, restart the migration: while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone.
- A node that misses a change of the capture state, and every refresh after it, for example because its database is unreachable, keeps capturing in its previous state until it can read the state again. <!-- L-23 -->
  Waiting one capture refresh interval before cloning covers a missed notification, not a longer outage, so clone a cluster's database only while all its nodes are healthy.
- One shared secret guards all Switchyard endpoints in both directions: the extension's deliveries, the applies on the other cluster, also the direct calls between the clusters, the capture state, the status, the cutover and the purge. <!-- L-15 -->
  The [encryption key](#the-encryption-key) keeps a holder of the secret alone from reading or forging changes, but whoever holds the secret can post a recorded change again, switch the traffic, put Switchyard to sleep and purge a queue.
  Changing the secret needs a restart of the proxy and of every Keycloak node.
- While draining, a device poll or a CIBA poll is [held](#the-hold) until the change it depends on reaches the new cluster, but only for the hold timeout. <!-- R-PRX-64, R-PRX-65 -->
  When the hold times out during a long backlog, a poll that comes before the approval, or before the user session of an approved device code, gets `authorization_pending`, and the next poll succeeds.
  A poll that comes before the record of the device authorization or the CIBA request itself gets `invalid_grant`, which ends the flow for the client, and the user starts the flow again.
  A CIBA poll also waits, up to the hold timeout, while other logins of its realm are queued for the new cluster, as the proxy cannot tell which of their records it reads.
- While draining, when both clusters change the same user or session at the same moment, for example an administrator on the new cluster and a required action of a login that started on the old one, each cluster applies the other's change over its own, so each ends with the other's and they disagree. <!-- L-37 -->
  The [hold](#the-hold) narrows this to changes made within moments of each other: an administrator's request for a user, or a request with a user's bearer token, waits until the changes of that user already queued for its cluster are applied, but not for a change still on its way from the other cluster, and the steps of a login are not held.
  The next change of that user on the cluster that serves repairs it; if you notice it, for example after concurrent edits during the drain, [resync](#failed-dispatches-and-resync) the user from that cluster.
  To rule out the likely case, an administrator's edit, freeze the admin API's user writes for the drain only: add a frozen rule for `/admin/realms/{realm}/users/**` to the [rules file](#the-rules-file), reload it before you switch, and remove it and reload again once the drain has ended; logins go on as usual.
  If this matters in your deployment, tell us in an [issue](https://github.com/ahus1/switchyard-for-keycloak/issues) how often both clusters change the same user during a drain and what a disagreement costs you, so we can judge how far to go to prevent it.

- While the proxy drains, a change that a node fails to send to the proxy waits in the [outbox](#the-outbox), and the [hold](#the-hold) does not know of it until the outbox has sent it, so a request on the new cluster can miss that change until then. <!-- L-45 -->
  The status shows the cluster's pending entries, and the switch completes only after both outboxes are empty, so the change arrives before it.
  A send to the proxy fails during a drain only when the proxy is overloaded or unreachable, which also stops the users' requests.
- On Keycloak 26.6, which has no outbox table, a change that a node fails to send directly to the other cluster is only logged with the users and sessions to resync, where the proxy route's queue would have kept it until the other cluster could take it. <!-- L-47 -->
  Keep the proxy route while a cluster runs 26.6, or resync the users in the `WARN` lines after the other cluster was down, see [The route of replication](#the-route-of-replication).
- A change that waits in the outbox becomes a dead letter only after it failed for `outbox-max-retry-time` while its destination was ready, and that time starts again whenever a node finds the destination not ready. <!-- L-49 -->
  So a destination that becomes ready and not ready again without end never turns its entries into dead letters: they stay pending, the status and the metrics show their number and age, and a switch is refused while they exist.
  Fix the destination, or requeue or remove the entries, see [Dead letters](#dead-letters).
- While the nodes switch between the routes, a batch that the proxy cannot deliver within its forward timeout, `200ms`, is answered as queued and delivered later, so it can arrive after a newer direct send of the same user or session and undo it. <!-- L-50 -->
  The proxy then logs `Batch … for … was answered before it was applied while the nodes switch between the routes` with the body to resync; resync those users and sessions, see [Failed dispatches and resync](#failed-dispatches-and-resync).
  This needs the other cluster to take longer than the forward timeout during the second or so until every node reports the new route.

Logins and email links:

- With online sessions kept only in memory, a SAML single logout through the browser, the front channel, that is still open when draining ends fails at the next application, because only the cluster that started it knows how far it got. <!-- L-34 -->
  With [sessions in the database](#keep-online-sessions-in-the-database), Switchyard replicates the logout's progress, so the other cluster continues the logout and asks the applications not yet reached once more.
  While draining, the proxy sends each step of the logout to the cluster where it started, so only a logout that takes longer than the whole drain is affected.
  The user stays signed in to Keycloak on the new cluster, and the applications that the logout did not reach yet keep their sessions until the user signs out again.
  A back-channel logout, where Keycloak calls each application directly, completes within one request and is not affected; a chain with at least one front-channel application is.
- While draining, an email link of a login in progress, such as a password reset, an email verification or a required action, reaches the cluster where the login started only if the browser still carries that cluster's marker. <!-- L-16 -->
  It does not, for example, in another browser, after a newer login in the same browser, or after the draining ended.
  Then a password reset, an email verification or a required action starts a fresh flow on the other cluster and completes, and the user logs in again.
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made; the user starts the login with the identity provider again.

Single-use records:

- Single-use records of a batch that could not be delivered, such as a used authorization code, a used DPoP proof or a device authorization, are not resynced, because their keys can be secrets, so the logs show only a hash of each key, and a resync cannot find a record by its hash. <!-- L-17 -->
  Until such a record's short lifespan ends, the other cluster accepts its token, code or proof once more, or lacks a device authorization or pushed authorization request that it held.

Users:

- A cluster on a Keycloak version that does not store verifiable credentials, for example 26.6 after a rollback, does not store those it receives, so users cannot use them there; the cluster on the newer version keeps them, and they are back after the next switch to it, see [Verifiable credentials](#verifiable-credentials). <!-- L-25 -->
- After a switch between different Keycloak versions, an Admin Console or Account Console that is open in a browser can show an error, because the other version's console loads different files, and it may not accept the tokens that the open page holds; for example, a security fix in Keycloak may make the admin API refuse the open page's tokens. <!-- L-30 -->
  This is one example of such differences between Keycloak versions, not a complete list.
  The administrator or user reloads the page, stays logged in and gets new tokens; applications are not affected.
- After a forced cutover, a batch that the proxy delivers to the new cluster after the switch can overwrite a change that this cluster made to the same user since, see [Force a cutover](#force-a-cutover). <!-- L-32 -->
  The forced cutover logs the users and sessions of the pending batches, and the status keeps them, so you can purge the queue and resync them instead.
- User-managed access (UMA) is not replicated: the resources that users own, the permissions with which they share them, the permission requests they receive and the user-managed policies stay on the cluster where they were made. <!-- L-26 -->
  A share revoked on one cluster would still hold on the other, and a resource, share or request made on one cluster would be missing on the other, so the proxy refuses these writes while Switchyard records, see [The freeze](#the-freeze).
  An owner who revokes a share during the window gets an error, and the requesting party keeps access until Switchyard sleeps; to revoke it sooner, make the revoke on both clusters as an [urgent edit](#an-urgent-edit-while-switchyard-records).
  A resource server that creates resources or shares as part of normal use gets errors during the window.
  A permission request that a requesting party makes at the token endpoint during the window is not refused and is missing on the other cluster after a switch; this grants no access, and the party asks again.
- SSF's security event tokens are not replicated: each cluster keeps the tokens of its own changes in its outbox, from which it pushes them or answers a poll, see [Registered nodes and SSF](#registered-nodes-and-ssf). <!-- L-36 -->
  After a switch, a receiver that polls misses the tokens still pending on the other cluster, and a cluster stopped before its outbox is empty loses them; the preflight check warns about each stream that delivers by poll.
- Switchyard does not replicate the state of Keycloak's workflows, which are enabled by default: each running workflow's state, with the step that is due next and when, stays on the cluster where an event started it, and the scheduled task that runs due steps runs on both clusters. <!-- L-28 -->
  A step that is due may run twice, once on each cluster, such as an email sent twice or a user disabled on both clusters, or not at all after a switch, because the serving cluster lacks the workflow's state.
  Workflows that an event starts run once, on the serving cluster.
  The preflight check warns about each enabled workflow; disabling a workflow does not help, because a disabled workflow still lacks its state on the other cluster after a switch.
  Judge for each workflow what a step that runs twice or not at all means in your environment, and plan for it: for example, schedule the migration window so that no step falls due in it, accept a duplicate email, or check after the window which steps ran.
- Switchyard does not replicate brute-force detection: each cluster counts failed logins and keeps temporary lockouts and unlocks for itself. <!-- L-38 -->
  Keycloak 26.6 and 26.7 keep them only in memory, so `GREEN` starts without them and a switch loses them; Keycloak 26.8 and later keep them in the database by default, so the clone copies them, and the clusters differ from then on.
  After a switch, a user locked out temporarily can try again with a new count, and a user whom an administrator unlocked on one cluster may still be locked out on the other, for example after a rollback; unlock the user again on the serving cluster.
  A permanent lockout disables the user, which Switchyard replicates.

- A sign-out of all of a user's sessions that waits in the [outbox](#the-outbox) can reach the other cluster after newer changes of the user, and then also ends the sessions the user started since. <!-- L-46 -->
  It happens on the other cluster when the race guard's lock was not taken in time, and on the cluster that made the sign-out while the proxy drains.
  Users are signed out of sessions they still use and sign in again; no session outlives the sign-out, so it does not weaken security.
- A user of a user federation without import and without local data, and a session kept only in memory, have no stored row for the [race guard](#the-race-guard) to lock. <!-- L-48 -->
  So a node can send a change of such a user or session while another node writes an outbox entry for it, and the older state can arrive last on the other cluster, until the next change or the outbox sends it again; if you notice it, resync the user.

Changes that need a resync:

- A resync sends the current state of a user and their sessions, so it would overwrite a newer change on the other cluster and remove sessions that the source does not have; the proxy's checks allow a resync only where the other cluster cannot have a newer change, see [Failed dispatches and resync](#failed-dispatches-and-resync). <!-- L-6 -->
