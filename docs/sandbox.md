# Developer sandbox

This guide is for contributors who change Switchyard, and for anyone who wants to try or show it from a checkout: one command starts Switchyard with two Keycloak clusters on your machine, so you can log in with a browser, switch modes, watch the queue and roll back.
Unlike production, where Switchyard starts asleep, the sandbox starts recording, so every change reaches `GREEN` from the start.
Its nodes report every 10 seconds so the status page updates quickly, and a node that stops reporting becomes silent after about 20 seconds.
It uses the same container environment as the end-to-end tests (`SwitchyardEnvironment` in `switchyard-e2e`).

## Prerequisites

- JDK 21 or later, with `JAVA_HOME` set.
- A Docker or Podman socket that Testcontainers can reach; for Podman, see the [Testcontainers documentation](https://java.testcontainers.org/supported_docker_environment/).
- `curl` for the helper scripts, and optionally `jq`, which indents the output of `dev/status.sh`.
- Free ports 8080 to 8085, 8089 and 8090 on `localhost`, and 8086 to 8088 with `--debug`.
- For the walkthrough with a user from LDAP: `ldapsearch`, from the OpenLDAP client tools, and an authenticator app on your phone.

The Maven wrapper provides Maven.
The first start pulls these images and builds the others from them, which takes about five to ten minutes, depending on your connection; later starts take about a minute:

| Image | Pulled from | Used for |
|---|---|---|
| `quay.io/keycloak/keycloak`, the versions of `BLUE` and `GREEN` | Quay | Each cluster's image, built with the extension and the sandbox's theme |
| `mirror.gcr.io/library/postgres:17` | Google's mirror of Docker Hub | The database of each cluster |
| `mirror.gcr.io/jaegertracing/jaeger:2.11.0` | Google's mirror of Docker Hub | The Jaeger UI |
| `quay.io/prometheus/prometheus:v3.16.0` | Quay | Prometheus, which scrapes both clusters and the proxy and loads the example alerts |
| `mirror.gcr.io/grafana/grafana:13.3.2` | Google's mirror of Docker Hub | Grafana, with the Switchyard dashboard |
| `mirror.gcr.io/library/alpine:3.22` | Google's mirror of Docker Hub | The LDAP directory, built with OpenLDAP |
| `registry.access.redhat.com/hi/openjdk:21-runtime` | Red Hat | The proxy's image, built from `switchyard-proxy/target/` |
| `testcontainers/ryuk` | Docker Hub | Testcontainers' cleanup of the containers when the process ends |

## Start and stop

```shell
dev/sandbox.sh
```

The script builds the project and runs the sandbox in the foreground.
While it starts, it prints a line with the seconds since the start for each component that is ready; the first start downloads the images and takes a few minutes.
When it is ready, it prints the URLs and the path of `dev/.generated/sandbox.env`, which holds the URLs, credentials, the shared secret and the encryption key (`ENCRYPTION_KEY`).
The file is git-ignored, readable only by you, and removed when the sandbox stops.

The passwords that you type in the browser are fixed, so you don't need to look them up:

| Login | Username | Password |
|---|---|---|
| Admin console of `BLUE` and `GREEN` | `admin` | `admin` |
| User in the realm `switchyard` | `alice` | `password` |
| User from LDAP in the realm `switchyard-ldap` | `lara` | `password` |

The sandbox generates everything else that only scripts and containers read: the shared secret, the client secret, the secret of the bootstrap admin client, the database and LDAP bind passwords, and the encryption key.
When `SANDBOX_PUBLIC_URL` names a host other than `localhost` or a `127.*` address, the sandbox is reachable from other machines, and it generates every password.

| What | Where |
|---|---|
| Public URL (through the proxy, the `--hostname` of both clusters) | `http://localhost:8080` |
| Admin console of `BLUE`, directly | `http://localhost:8081/admin/` |
| Admin console of `GREEN`, directly, once started | `http://localhost:8082/admin/` |
| Jaeger UI with the traces of both clusters and the proxy | `http://localhost:8083/` |
| Proxy management interface, with the status page | `http://localhost:8084/` |
| LDAP directory that both clusters share, for `ldapsearch` | `ldap://localhost:8085` |
| Prometheus, with the metrics and the example alerts, scraping every 5 seconds | `http://localhost:8089/` |
| Grafana with the dashboard "Switchyard" and its exemplars linked to Jaeger; on `localhost` it needs no login, otherwise sign in as `admin` with the admin password above | `http://localhost:8090/` |

```mermaid
flowchart LR
    browser["Browser"] -- ":8080" --> proxy["Switchyard proxy"]
    browser -- ":8083" --> jaeger["Jaeger"]
    scripts["dev/*.sh"] -- ":8084" --> proxy

    subgraph blue["BLUE: Keycloak 26.6"]
        blueKc["Keycloak"] --- blueDb[("Database")]
    end

    subgraph green["GREEN: Keycloak 26.8"]
        greenKc["Keycloak"] --- greenDb[("Database")]
    end

    proxy <--> blueKc
    proxy <--> greenKc
    blueKc <-. "direct route" .-> greenKc
    blueKc --> ldap[("LDAP directory")]
    greenKc --> ldap
    blueDb -. "green: clone" .-> greenDb
```

All containers run on a private network; only the ports in the table are mapped to `localhost`, including the admin consoles of `BLUE` and `GREEN`, which the diagram leaves out.
Both clusters reach the same LDAP directory, as an operator keeps it for the migration window.
The proxy routes the browser's traffic and carries the batches between the clusters, unless you choose the direct route, where the clusters send them to each other; every component sends its traces to Jaeger.

Commands in the sandbox console:

- `rebuild-green` builds `GREEN`'s image again from the extension JAR in `switchyard-spi/target/` when the JAR changed, clones the `BLUE` database and starts `GREEN` on the clone; `BLUE` and the proxy keep running.
  The first time, it starts `GREEN`; later, in mode `BLUE`, it replaces `GREEN` with a fresh clone.
- `stop`, `exit` or `quit` stops the sandbox and removes its containers and network; Ctrl+C does the same.
- `help`, Enter or an unknown command lists the commands.

To try a change to the extension on `GREEN`, build the JAR in another terminal, then type `rebuild-green` in the sandbox console:

```shell
./mvnw -B -pl switchyard-spi -am package -DskipTests
```

To use other ports, set `SANDBOX_PUBLIC_URL`, for example `SANDBOX_PUBLIC_URL=http://localhost:9080 dev/sandbox.sh`; the admin consoles then use the next two ports, the Jaeger UI the third, the proxy's management interface the fourth, and the LDAP directory the fifth; Prometheus and Grafana use the ninth and tenth, after the debug ports.

### Debug

`dev/sandbox.sh --debug` also opens a debug port in each Keycloak cluster and in the proxy, after the other ports: `BLUE` on 8086, `GREEN` on 8087 and the proxy on 8088, or the sixth to eighth port after `SANDBOX_PUBLIC_URL`'s.
Each component starts without waiting for a debugger; the sandbox names its port in the line that reports it ready, so you can attach during the startup, and prints all ports with the URLs.
Attach your IDE's remote JVM debugger to one of them, and set breakpoints in `switchyard-spi` or `switchyard-proxy`.
The ports stay the same across restarts and for each new `GREEN`, so one remote debug configuration per component is enough; reattach after `rebuild-green`.

Your IDE's HotSwap reloads changed method bodies over the debugger without a restart; a changed signature or a new class needs a new start of the sandbox.

Helper scripts, run from another terminal.
Each script prints the `curl` request it sends before it sends it, with the secret written as `$SWITCHYARD_SECRET`, so you can copy the request into a runbook.
Set `SANDBOX_CACERT` to the path of a certificate authority file when the proxy's management interface uses a private one; the scripts pass it to `curl` as `--cacert`.

- `dev/status.sh` shows the mode and, for each cluster, its readiness and the pending, delivered and failed batches.
  It indents the answer when `jq` is installed.
- `dev/preflight.sh` runs the [preflight check](operations.md#the-preflight-check) and shows each check, indented when `jq` is installed; the proxy also runs it before every wake and every switch.
- `dev/cutover.sh <mode> [drain]` requests `BLUE` or `GREEN`, with an optional drain time such as `0s` or `5m`.
  A request for the other cluster's mode drains and then switches by itself; the proxy refuses with `409` a request for the mode it is in, or one that would send regular traffic to a cluster that is not ready or has a backlog.
- `dev/sleep.sh` puts Switchyard to sleep, and `dev/wake.sh` wakes it; both print what each cluster reports.
  The proxy refuses with `409` while the mode is draining.
- `dev/capture.sh <state>` sets the capture state of both clusters, `RECORDING` or `SLEEPING`, as `dev/wake.sh` and `dev/sleep.sh` do.
- `dev/route.sh <direct|proxy>` chooses the route of replication through the proxy: `proxy`, the default, or `direct`, where the nodes send to the other cluster without the proxy.
  The proxy accepts `direct` only while both clusters are ready and every node reaches the other cluster; otherwise it refuses with `409`, `ROUTE_NOT_READY` and the nodes that do not.
  `dev/status.sh` shows the chosen `route` and the route of each node.
- `dev/purge.sh <cluster>` purges the batches queued for `BLUE` or `GREEN`; purge only as the [operations guide](operations.md#purge-the-queue-of-a-cluster-that-will-not-return) says, for example for a `GREEN` that is down before you type `rebuild-green`.
  The proxy refuses with `409` while the mode is draining, for the cluster that the mode routes to, and for a cluster that is ready.
- `dev/outbox.sh <cluster> list|requeue|remove [id...]` lists, requeues or removes the [outbox entries](reference.md#endpoints-of-the-extension) of `BLUE` or `GREEN` in the sandbox's realm, logging in as the sandbox's administrator; without IDs, `requeue` and `remove` take every dead letter, and `OUTBOX_REALM` names another realm.
  Keycloak 26.6 has no outbox table, so the calls answer `409` with `no_outbox` there.
- `dev/reload-rules.sh` reloads the proxy's rules file, `dev/.generated/rules/switchyard-rules.yaml`, after you edit it; the [operations guide](operations.md) describes the rules, which classify writes to the endpoints of your own extensions as open or frozen while Switchyard records.
  The sandbox writes the file from a commented example with no active rules when it is missing, and keeps your edits across restarts.
  When the proxy refuses the file, the script prints the rule and the error and exits with an error, and the rules in use stay.

## Walkthrough

This follows the end-to-end scenario by hand.
Load the values with `. dev/.generated/sandbox.env` to print them with `echo`.
A browser keeps a login to only one admin console at a time, since both are on `localhost`; open the second admin console in a private window.

1. Run `dev/status.sh`: the mode is `BLUE`, `BLUE` is ready, `GREEN` is not.
2. Open `ACCOUNT_URL` (`http://localhost:8080/realms/switchyard/account/`) in a private browser window and log in as `TEST_USERNAME` with `TEST_PASSWORD`.
   `BLUE` serves the login, and the account console's logo shows `BLUE` and its Keycloak version.
3. Run `dev/status.sh`: `GREEN` has pending batches for the login, which wait, because `GREEN` is not running.
4. Type `rebuild-green` in the sandbox console and wait for `GREEN is running.`
   `GREEN` migrates the cloned database, becomes ready, and the proxy delivers the pending batches; `dev/status.sh` shows them as delivered.
   In `GREEN`'s admin console, log in with `ADMIN_USERNAME` and `ADMIN_PASSWORD`; the realm `switchyard` shows the user's session under **Sessions**.
5. Run `dev/cutover.sh GREEN 5s`: the proxy drains for five seconds and switches to `GREEN`; `dev/status.sh` shows the mode.
6. Reload the account console: you are still logged in, now served by `GREEN`, and the logo shows `GREEN` and its Keycloak version.
   Batches now flow from `GREEN` to `BLUE`.
7. Roll back: run `dev/cutover.sh BLUE 0s` and reload the account console: you are still logged in, served by `BLUE` again.
8. Sign out in the account console; after delivery, the session also disappears from `GREEN`'s admin console.
9. Run `dev/status.sh`: no pending and no failed batches.
10. Open the Jaeger UI and search for the service `keycloak-blue` or `keycloak-green` and the operation `switchyard dispatch`: each trace follows a batch from the request that changed it through the proxy's queue to the apply on the other cluster, and shows the latency each hop adds.

### Choose the direct route

The direct route lets the nodes send their changes to the other cluster without the proxy, see [The route of replication](operations.md#the-route-of-replication).
Start after the walkthrough, in mode `BLUE` with `GREEN` running.

1. Run `dev/route.sh direct`: the proxy checks that every node reaches the other cluster, waits until its queues are empty and every node reports the direct route, and answers with the route.
   `dev/status.sh` shows `route` `direct`, and each node of both clusters with the route `direct`.
2. Log in to the account console again, and run `dev/status.sh`: the login added no pending batch for `GREEN` at the proxy, because `BLUE` sent it to `GREEN` directly.
3. Run `dev/cutover.sh GREEN 5s`: before the drain starts, the proxy hands the nodes over to the proxy route, so `dev/status.sh` during the drain shows each node with the route `proxy`.
   After the switch, the nodes return to the route `direct`.
4. Run `dev/route.sh proxy` to return to the default.

### Requeue a dead letter

A change that the other cluster refuses to apply becomes a dead letter in the outbox of the cluster that made it, and blocks the cutover until you requeue or remove it, see [Dead letters](operations.md#dead-letters).
`BLUE` runs Keycloak 26.6, which has no outbox, so this starts in mode `GREEN` with the direct route, where `GREEN` sends its changes to `BLUE` itself.

1. Run `dev/cutover.sh GREEN 0s` and `dev/route.sh direct`, unless the sandbox is already there.
2. Break the freeze on purpose: in `GREEN`'s admin console, opened directly at `http://localhost:8082/admin/` and not through the proxy, add the realm role `only-on-green` in the realm `switchyard`, and assign it to `TEST_USERNAME`.
   `GREEN` sends the user to `BLUE`, which answers `422`, because the role does not exist there.
3. Run `dev/outbox.sh GREEN list`: the user's entry is a dead letter, with the reason that `BLUE` gave; `GREEN`'s log has the line `The outbox entry … is a dead letter: …`, and `dev/status.sh` shows `deadLetters` `1` in `GREEN`'s `capture.outbox`.
4. Run `dev/cutover.sh BLUE 0s`: after waiting up to 10 seconds for the outboxes to empty, the proxy refuses with `409` and `OUTBOX_NOT_EMPTY`, naming `GREEN` and its dead letter, and the nodes keep the route `direct`.
5. Fix the cause: add the realm role `only-on-green` in `BLUE`'s admin console, opened directly at `http://localhost:8081/admin/`.
6. Run `dev/outbox.sh GREEN requeue`: `GREEN` sends the user again, `BLUE` applies it, and `dev/outbox.sh GREEN list` shows no entries.
   Instead of requeueing, `dev/outbox.sh GREEN remove` drops the dead letter; `BLUE` then lacks the role assignment until the user changes again on `GREEN`.
7. Run `dev/cutover.sh BLUE 0s`: the switch succeeds, and `BLUE`'s admin console shows the role assigned to the user.

### See the queue spill

The sandbox starts the proxy with `switchyard.queue.memory-size` set to `256K` and prints it with the URLs.
Some dozens of logins fill that memory while `GREEN` is not running, so you can watch the queue spill to disk and catch up.

1. Start the sandbox and do not type `rebuild-green`, so `GREEN` stays stopped.
   If you started `GREEN` before, stop the sandbox and start it again.
2. Open the Grafana dashboard "Switchyard", select the target `GREEN`, and find the row **Spill**.
3. Sign in until the memory is full: a few dozen logins in browser windows, or about 150 `curl` requests for a token of the client `admin-cli` in the realm `master` with `ADMIN_USERNAME` and `ADMIN_PASSWORD`, each of which opens a session.
   `dev/status.sh` shows the pending batches of `GREEN` growing.
4. Once the memory is full, the row **Spill** shows the memory at its limit and the disk bytes growing, and `dev/status.sh` reports that `GREEN` spills.
   While it spills, a cutover to `GREEN` is refused with `BACKLOG_SPILLED`.
5. Type `rebuild-green`.
   When `GREEN` is ready, the proxy reads the spill back and the row **Spill** shows the unread bytes and the disk bytes going back to zero.
   A backlog this small drains within seconds, so the estimate of the catch-up, which needs the unread bytes falling for a while, shows only with a larger spill.

### Follow an exemplar to its trace

The sandbox's Prometheus keeps the exemplars of its scrapes, the trace of a recent request or delivery that a histogram's bucket counted, and its Grafana links them to the Jaeger UI.
Unlike the files of `examples/metrics/`, the sandbox's dashboard shows the exemplars on its latency panels.

1. Type `rebuild-green` and sign in a few times, so the clusters and the proxy record requests and deliveries.
2. Open the Grafana dashboard "Switchyard" and select the target `GREEN`.
3. The panels **Login request latency**, **Token request latency**, **Send latency**, **Replication lag** and **Replication lag distribution** show the exemplars as small markers once Prometheus has scraped them.
4. Hover over a marker and choose **Open in Jaeger** to open the trace in the Jaeger UI; it follows the batch from the Keycloak request through the proxy to the apply on the other cluster.

### A user from LDAP without import

The realm `switchyard-ldap` has a user federation for the LDAP directory with import off, so Keycloak keeps no user row for its users, only their credentials, consents and sessions.
Start from mode `BLUE` with `GREEN` running.

1. Open `LDAP_ACCOUNT_URL` (`http://localhost:8080/realms/switchyard-ldap/account/`) in a private browser window, log in as `LDAP_USERNAME` with `LDAP_PASSWORD`, and set up an authenticator app under **Account security** › **Signing in**.
2. Run `dev/cutover.sh GREEN 5s`.
3. Sign out and log in again: `GREEN` asks for the code of the authenticator app, which it received from `BLUE`, and checks the password against the directory.
4. Search the directory for the user, which neither database holds a row for: `ldapsearch -x -H "$LDAP_URL" -D "$LDAP_BIND_DN" -w "$LDAP_BIND_PASSWORD" -b dc=switchyard,dc=test "(uid=$LDAP_USERNAME)"`.
5. Roll back with `dev/cutover.sh BLUE 0s`.

The admin consoles are reached directly and not through the proxy, so each one always shows its own cluster, whatever the mode.
The account console's logo comes from a sandbox-only theme that each cluster's image provides in its own variant; the realm configuration is the same on both clusters.
This is so you can see which cluster is currently serving the account console.
In production, all traffic, including admin traffic, goes through the proxy. <!-- C-14 -->
Admin changes to users and their sessions are replicated, even when made directly on one cluster's admin console.
Changes to the realm configuration, clients or groups are not; the operational preconditions freeze them during a migration window. <!-- C-14 -->

## Troubleshooting

- Container logs: `docker ps` lists the containers, and `docker logs <id>` shows their output.
- A port is in use: stop what uses it, or set `SANDBOX_PUBLIC_URL`.
- The sandbox died without cleaning up: Testcontainers removes its containers shortly after the process ends.
  A killed sandbox leaves `dev/.generated/sandbox.env` behind, with the secrets of containers that no longer exist; the next start overwrites it.
- The helper scripts read `dev/.generated/sandbox.env`; set `SANDBOX_ENV_FILE` to point them at the file of another environment, for example `SANDBOX_ENV_FILE=/path/to/sandbox.env dev/status.sh`.
