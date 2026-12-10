# Switchyard Compose example

<!-- R-CMP-1, R-CMP-2, R-CMP-3, D-160, D-165, D-166 -->

This example is for administrators who want to try an upgrade and a rollback by hand before they install Switchyard, and who want a starting point for their own deployment.
It runs a minimal deployment of Switchyard with Docker Compose or Podman Compose, with TLS everywhere:

- one PostgreSQL server with a database for each cluster, `blue` and `green`,
- `BLUE` and `GREEN` Keycloak, one node each, with the Switchyard extension,
- the Switchyard proxy, with TLS on its public port 8443 and on its management port 9000,
- a realm `demo` with one client and one test user, and a minimal theme that shows which cluster serves the account console.

The ports are published on `127.0.0.1` only, and the passwords you type in a browser are fixed: `admin` with the password `admin` for the admin console, and `test` with the password `password` for the realm `demo`.
The shared secret, the encryption key, the client secret and the database password are generated.
Don't expose the example to a network, and don't reuse its settings in production without reading the [operations guide](../../docs/operations.md).

## Quick start

You need Docker Compose v2 or Podman Compose, and nothing else.

1. Download and unpack the ZIP of the latest [release](https://github.com/ahus1/switchyard-for-keycloak/releases), which holds this example with the extension and points to the published proxy image of the same release.
   Download it from the release page, or with the GitHub CLI:

   ```shell
   gh release download --repo ahus1/switchyard-for-keycloak --pattern 'switchyard-*.zip'
   unzip switchyard-*.zip
   cd switchyard-*/examples/compose
   ```

2. Remove what an earlier run left, build the images, create the certificates and the secrets, and start the example:

   ```shell
   docker compose --profile green down -v
   docker compose --profile green --profile setup build
   docker compose --profile setup run --rm setup
   docker compose up -d
   ```

   The first command deletes the containers, the databases and the proxy's state of an earlier run, and does nothing on a first run.
   The second builds every image again, as `docker compose up` would reuse an image of an earlier run even when the extension or the proxy has changed since; this takes a few minutes.
   With Podman, use `podman compose` instead of `docker compose`, whether it calls `docker-compose` or `podman-compose`.
   If `podman compose` calls `docker-compose` and stops with "failed to connect to the docker API", start Podman's API socket once with `systemctl --user enable --now podman.socket`.
   The commands name the profile of each service that `up` does not start (`green`, `setup` and `clone`), so they work with both `docker compose` and `podman compose`.

3. Open <https://switchyard.localhost:8443/realms/demo/account>, accept the browser's warning for the generated certificate authority, and log in as `test` with the password `password`.
   The logo at the top shows the cluster that serves the page: `BLUE`.

The `setup` service creates a certificate authority, the certificates and the secrets in `.generated/`, which is ignored by Git, and keeps them when you run it again.
`docker compose --profile setup run --rm setup --force` starts over; run `docker compose --profile green down -v` before, because the databases hold the old secrets.

Keycloak needs a minute to start.
Check that both the proxy and `BLUE` are ready:

```shell
bin/status.sh
```

`targets.BLUE.ready` is `true` once Keycloak runs.
The management interface also serves a status page for a browser at <https://switchyard.localhost:9000/>, which needs no secret.

Stop the example with `docker compose --profile green down`; add `-v` to delete the databases and the proxy's state as well.
To start over, run step 2 again.

<!-- checkout-only:start -->
## Developer mode

In a checkout, the example builds the extension and the proxy from the checkout, so you can try a change, or a commit that has no release.
It needs Java 21 or later and the same Docker or Podman; the Maven wrapper brings Maven.
In a checkout, `compose.yaml` builds the Keycloak images with the extension from `switchyard-spi/target/` and the proxy image from `switchyard-proxy/target/image/`; the ZIP's `compose.yaml` takes the published proxy image of its release instead.

From the repository root:

```shell
./mvnw -B -pl switchyard-spi,switchyard-proxy -am package -DskipTests
cd examples/compose
docker compose --profile green down -v
docker compose --profile green --profile setup build
docker compose --profile setup run --rm setup
docker compose up -d
```

After a change, build again and run `docker compose up -d --build`; after a change to `setup/`, run `docker compose --profile setup run --rm --build setup --force`; to replace only `GREEN`, see [Rebuild GREEN](#rebuild-green).
If the JAR of the extension is missing, the build of the Keycloak images fails with a message that names the Maven command above.
The proxy and the extension always come from the same release or the same commit.
<!-- checkout-only:end -->

## Choose the versions and the realm

`.env` in this directory, or the environment, sets the variables below.

| Variable | Default | Meaning |
|---|---|---|
| `BLUE_VERSION` | `26.6.4` | The Keycloak version of `BLUE`. |
| `GREEN_VERSION` | `26.8.2` | The Keycloak version of `GREEN`. |
| `REALM_FILE` | `realm-demo.json` | The realm that `BLUE` imports, a file in `realm/`. Use your own to rehearse an upgrade with it. |
| `SWITCHYARD_HOST` | `switchyard.localhost` | The public host name; `setup` puts it in the certificate, and both clusters use it as their `--hostname`. Run `setup --force` after you change it. |

The defaults are the default upgrade path of the supported versions, and a check in the repository keeps them equal.
`GREEN` imports no realm, because it starts on a clone of the database of `BLUE`.

To add your own providers, such as a custom authenticator or a user storage provider, copy their JARs to [`providers/`](providers/README.md) and build again.
Both clusters get them.

## What the example sets

### Keycloak

Both clusters are built from `keycloak/Dockerfile`, which copies the extension, the JARs of `providers/` and the theme into the image and runs `kc.sh build`.
The theme sets the logo of the account console to the colour and the name of the cluster, nothing else.

| Option | Value | Must match, and why |
|---|---|---|
| `--hostname` (`KC_HOSTNAME`) | `https://switchyard.localhost:8443` | The same on both clusters, and the proxy's public URL: tokens carry it as their issuer, so a token from one cluster is valid on the other only with the same one. |
| `--proxy-headers` | `forwarded` | The proxy sends a `Forwarded` header, which Keycloak trusts to build its URLs; it must match the proxy's `switchyard.proxy-headers`, whose default is `forwarded`. |
| `--https-certificate-file` and `--https-certificate-key-file` | `kc-blue.pem` and `kc-green.pem`, with their keys | The certificate of each cluster names the host that the proxy calls, `kc-blue` or `kc-green`, and the proxy trusts its authority. |
| `--truststore-paths` | `ca.pem` | The extension calls the proxy's management port over TLS, so Keycloak has to trust the authority that signed the proxy's certificate. |
| `--spi-events-listener--switchyard--cluster` | `BLUE` or `GREEN` | The name of the cluster; the proxy uses it to route batches to the other cluster. |
| `--spi-events-listener--switchyard--proxy-url` | `https://proxy:9000` | The base URL of the proxy's management interface, which the extension calls. The host has to be in the proxy's certificate. |
| `--spi-events-listener--switchyard--peer-url` | `https://kc-green:8443` on `BLUE`, `https://kc-blue:8443` on `GREEN` | The other cluster's base URL, which each cluster uses to check that it reaches the other and, once you choose the direct route, to send changes to it. The example's certificates name `kc-blue` and `kc-green`, and the shared authority in `--truststore-paths` lets each cluster trust the other's certificate. In your own deployment, use an endpoint of the other cluster that reaches its ready nodes, over TLS, with a certificate the cluster trusts. |
| `--spi-events-listener--switchyard--secret` | the generated secret | The same as the proxy's `SWITCHYARD_SECRET` and on both clusters, because the calls between the components carry it as a bearer token. |
| `--spi-events-listener--switchyard--encryption-key` | the generated key | The same on both clusters, and unknown to the proxy, which only carries the encrypted bodies. |
| `--db`, `--health-enabled`, `--metrics-enabled` | `postgres`, `true`, `true` | Build options, set in the Dockerfile. |

The peer URL makes the direct route available but does not choose it: the proxy route stays in use until you choose `direct`, for example with `bin/route.sh direct` or a `POST` of `{"route":"direct"}` to `/q/switchyard/route`, and `bin/route.sh proxy` returns to it.
The services do not wait for their peer: `BLUE` starts before `GREEN`, so its peer check fails, and the proxy refuses the direct route with `ROUTE_NOT_READY`, until `GREEN` runs and each node has reported again.

The [reference](../../docs/reference.md) lists every option of the extension and the proxy.

### The proxy

| Option | Value | Must match, and why |
|---|---|---|
| `SWITCHYARD_SECRET` | the generated secret | The same as the extension's `secret`; a different one makes every call answer `401`. |
| `SWITCHYARD_CLUSTERS_BLUE_URL`, `SWITCHYARD_CLUSTERS_GREEN_URL` | `https://kc-blue:8443`, `https://kc-green:8443` | Each cluster's URL for the proxy, which it uses to forward requests, to read the capture state and to deliver batches. |
| `SWITCHYARD_INITIAL_MODE` | `BLUE` | The mode of a first start; the proxy keeps its mode in a state file on a volume after that. |
| `QUARKUS_HTTP_SSL_CERTIFICATE_FILES` and `…_KEY_FILES` | `proxy.pem` with its key | The certificate of the public port, valid for `switchyard.localhost`, which the browser checks. |
| `QUARKUS_HTTP_INSECURE_REQUESTS` | `disabled` | The proxy answers on HTTPS only. |
| `QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES` and `…_KEY_FILES` | `proxy.pem` with its key | The certificate of the management port, valid for `proxy`, the host in the extension's ingestion URL. |
| `JAVA_TOOL_OPTIONS` | `-Djavax.net.ssl.trustStore=/certs/truststore.p12 …` | The trust store of the whole JVM, with the generated authority, so the proxy trusts the certificates of the clusters. |

The proxy's image has no shell and its entry point does not read `JAVA_OPTS`, so the example passes the trust store through `JAVA_TOOL_OPTIONS`, which every JVM reads.

### The secrets, the key and the URLs

`.generated/keycloak.env`, `.generated/proxy.env` and `.generated/postgres.env` hold the generated values under the variable names that each service reads with `env_file`, and each file holds only what its service needs.
The proxy never gets the encryption key: it only queues the encrypted bodies of the batches and cannot read them, so a compromised proxy still does not expose the replicated data.
Only the Keycloak nodes hold the key.
`.generated/sandbox.env` holds the same for the helper scripts in `bin/` and the smoke test, with the URLs and the path of the authority.

| What | Where |
|---|---|
| The shared secret | `SWITCHYARD_SECRET` in `.generated/sandbox.env` |
| The encryption key, a base64 256-bit key | `ENCRYPTION_KEY` in `.generated/sandbox.env` |
| The client secret of the client `demo-app` | `CLIENT_SECRET` in `.generated/sandbox.env` |
| The public URL, which users and the `--hostname` use | `https://switchyard.localhost:8443` |
| The proxy's management URL, for you: status, capture and cutover | `https://switchyard.localhost:9000` |
| The proxy's URL for the extension | `https://proxy:9000`, inside the Compose network only |
| Each cluster's URL for the proxy | `https://kc-blue:8443` and `https://kc-green:8443`, inside the Compose network only |

### Verify the setup

- The certificate of the management port, and that it chains to the generated authority:

  ```shell
  echo | openssl s_client -connect localhost:9000 -servername switchyard.localhost -CAfile .generated/certs/ca.pem 2>&1 | grep 'Verification'
  ```

  The answer is `Verification: OK`.
- The status JSON, shown in the quick start: for each running cluster `ready` is `true`, `keycloakVersion` is the version you chose, `switchyardVersion` equals `proxyVersion`, and `failed` is `0`.
- The capture report of a cluster, which the proxy reads and which is only reachable inside the network: `targets.<cluster>.capture` in the status JSON shows `reachable`, the `state` and whether it is `stored`.
- A login whose session the other cluster receives, which the walkthrough shows: after the switch, you are still logged in to the account console, and the smoke test refreshes a token from before it.

### First-run errors

| What you see | Cause and fix |
|---|---|
| The status shows a cluster `ready: false`, or a switch is refused with a reason that says the capture endpoint answers `401`. | The extension and the proxy have different secrets. Run `setup --force` and `docker compose --profile green down -v`, or set the same secret on both. |
| The same, with `capture` not `reachable` and no `401`; or the extension's log shows a failed TLS handshake when it calls the proxy; or the proxy's debug log shows an `SSLHandshakeException`. | A side does not trust the authority that signed the other's certificate: check `JAVA_TOOL_OPTIONS` of the proxy and `--truststore-paths` of Keycloak, and that the certificate names the host in the URL. |
| A batch is `failed` in the status, with `failedBatches` showing a reason the receiving cluster gave with `422`. | The clusters have different encryption keys. The proxy cannot tell, and the receiving cluster cannot decrypt the batch and rejects it. Give both the same key, and resync. |
| The browser shows a warning. | The browser does not know the generated authority. Accept it for this example, or import `.generated/certs/ca.pem` into your browser or your system. |
| `switchyard.localhost` does not resolve. | Most systems resolve `*.localhost` to the loopback interface; if yours does not, add `127.0.0.1 switchyard.localhost` to your hosts file. |

## Walkthrough: an upgrade and a rollback

The walkthrough follows the [checklist of the operations guide](../../docs/operations.md#checklist), in the browser and with the helper scripts in `bin/`, run from this directory: `status.sh`, `preflight.sh`, `wake.sh`, `cutover.sh`, `sleep.sh`, `capture.sh` and `purge.sh`.
Each script finds the example's settings in `.generated/sandbox.env` and prints the `curl` request it sends to the proxy's management API, with the secret as `$SWITCHYARD_SECRET`, so you learn the requests for your own runbook.

In production, you promote a read replica of the database instead of the dump and restore that the clone service uses here.

1. **Install asleep.**
   `docker compose up -d` started `BLUE` and the proxy with Switchyard asleep: the extension records nothing.
   `bin/status.sh` shows `BLUE` ready and `GREEN` not ready, which is fine, because `GREEN` does not exist yet.

2. **Wake.**
   Set the capture state `RECORDING` on both clusters:

   ```shell
   bin/wake.sh
   ```

   Each cluster here has one node, which records as soon as it stores the state.
   With several nodes, the others follow within a second through a cluster event, and at the latest after one capture refresh interval, 60 seconds by default, which you wait before you clone in production.

   Log in to the account console as `test`, after signing out if you already are, so a session exists that the extension records.

3. **Clone.**
   Copy the database of `BLUE` to `GREEN`, with the discovery rows and the certificate of `BLUE`'s JGroups nodes removed, so `GREEN` does not join `BLUE`'s Infinispan cluster:

   ```shell
   docker compose --profile clone run --rm clone
   ```

4. **Start GREEN.**
   `GREEN` is in the profile `green`, so `docker compose up` does not start it:

   ```shell
   docker compose --profile green up -d --build kc-green
   ```

   `GREEN` migrates the database, which takes a minute.
   The proxy queues the changes on `BLUE` and delivers them once `GREEN` is ready.
   Run `bin/status.sh` until both clusters are `ready`, with `pending` `0` and `failed` `0`, and each `keycloakVersion` is the one you chose.
   Run `bin/preflight.sh` to see what could surprise you during the switch; the proxy runs the same check before it switches, and refuses only on an `ERROR`.

5. **Switch.**
   Request `GREEN` with a drain time.
   New requests go to `GREEN` while the drain lasts, and a login that a user started on `BLUE` finishes there; the logins take a few minutes in practice and no time here, so a few seconds are enough.
   When the drain ends, the proxy switches to `GREEN` by itself:

   ```shell
   bin/cutover.sh GREEN 5s
   bin/status.sh
   ```

   In the browser, reload the account console: `GREEN` serves it with the session it received, so you are still logged in, and the logo is green.
   Changes on `GREEN` now flow to `BLUE`.

6. **Roll back.**
   Run `bin/cutover.sh BLUE 0s`.
   The session is on `BLUE` again, and the logo is blue.

7. **Sleep.**
   When you don't need the rollback any more, put Switchyard to sleep:

   ```shell
   bin/sleep.sh
   ```

   Then stop `GREEN` with `docker compose --profile green down kc-green`, or keep running on it after a switch and stop `BLUE`, wait until the status shows the stopped cluster as not ready, and [purge its queue](../../docs/operations.md#purge-the-queue-of-a-cluster-that-will-not-return), here `GREEN`'s:

   ```shell
   bin/purge.sh GREEN
   ```

   The [operations guide](../../docs/operations.md) has the details of each step, and the [reference](../../docs/reference.md) the answers and refusals of the endpoints.

A request the proxy refuses answers `409` with the reason, for example when `GREEN` has pending batches or does not record yet; wait and ask again.

### Smoke test

[`../smoke-test.sh`](../smoke-test.sh) runs the walkthrough's switch automatically, with `curl` and `sed` only: it logs in as the test user through the proxy over TLS with the authorization code flow, reads the account as the account console does, refreshes the token, switches to `GREEN` with a short drain, refreshes the token and reads the account on `GREEN`, switches back, and refreshes once more.
It then waits until the nodes of both clusters report that they reach the other cluster over TLS, chooses the direct route, waits until the nodes of both clusters report it, and returns to the proxy route in the same way.
Each wait lasts 180 seconds at most (`ROUTE_TIMEOUT`).
If the direct request fails in a way that may have left the direct route in place, the script requests the proxy route once before it stops.
It stops with a message that names the failed step and a non-zero exit code, and it leaves the proxy in mode `BLUE` and the route `proxy`.
It refuses to start while the route is `direct`, so it does not replace your choice.

It needs what steps 1 to 4 of the walkthrough create: Switchyard awake, and `BLUE` and `GREEN` running and ready, with `GREEN` on a clone of `BLUE`, and the route `proxy`.
It reads the settings from `.generated/sandbox.env`, or from `SANDBOX_ENV_FILE`, or from the environment: `PUBLIC_URL`, `MANAGEMENT_URL`, `SWITCHYARD_SECRET`, `CLIENT_ID`, `CLIENT_SECRET`, `TEST_USERNAME`, `TEST_PASSWORD`, and optionally `SANDBOX_CACERT`.

```shell
../smoke-test.sh
```

### Rebuild GREEN

While the mode is `BLUE`, rebuild `GREEN` from a fresh clone, for example after a change to the extension or to try another version:

```shell
docker compose --profile green down kc-green
docker compose --profile clone run --rm clone
docker compose --profile green up -d --build kc-green
```

`BLUE` and the proxy keep running.
If `bin/status.sh` shows `pending` batches for `GREEN` once it is not ready, they were queued for the old `GREEN`: [purge](../../docs/operations.md#purge-the-queue-of-a-cluster-that-will-not-return) them as in step 7, before the clone, not after it.
If Switchyard sleeps, for example after step 7, wake it as in step 2 before the clone: the clone then records too, and the proxy refuses a switch to `GREEN` unless both clusters record.
For another version, set `GREEN_VERSION` in `.env` before the last command.
Once `GREEN` is the active cluster, Keycloak cannot downgrade its database, so don't clone over it; see the operations guide.

## Files

| Path | Purpose |
|---|---|
| `../smoke-test.sh` | The smoke test, see [Smoke test](#smoke-test). |
| `compose.yaml` | The services: `postgres`, `kc-blue`, `kc-green` (profile `green`), `proxy`, `clone` (profile `clone`) and `setup` (profile `setup`). |
| `.env` | In the distribution ZIP only: the versions and the realm to choose, commented out. |
| `bin/` | The helper scripts, which call the proxy's management API and print each request; in a checkout, links to the scripts in `dev/`. |
| `setup/` | The helper container: a Red Hat UBI image with `openssl`, and `setup.sh`, which creates `.generated/`. |
| `keycloak/` | The Dockerfile of both clusters and the theme. |
| `realm/realm-demo.json` | The realm `demo` with the client `demo-app` and the user `test`. |
| `clone/clone.sh` | The clone of `blue` into `green`. |
| `providers/` | Your own provider JARs. |
| `.generated/` | The certificates and the secrets; ignored by Git. |
