# Reference

This page is for administrators and on-call SREs who look up an option, an endpoint, a status field or a log message while they install or run Switchyard: it lists them all in one place.
The [operations guide](operations.md) explains when and why you use them.

## Options of the extension

The Switchyard extension reads these options of Keycloak; as environment variables, they are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.

| Option | Value |
|---|---|
| `--spi-events-listener--switchyard--cluster` | `BLUE` or `GREEN`, the name of this cluster. |
| `--spi-events-listener--switchyard--proxy-url` | The base URL of the proxy's management interface, such as `https://<proxy>:9000`, without a path; the extension appends the paths of the endpoints it calls. |
| `--spi-events-listener--switchyard--secret` | The shared secret, the same as the proxy's, at least 32 bytes in UTF-8. |
| `--spi-events-listener--switchyard--encryption-key` | The [encryption key](operations.md#the-encryption-key), a base64-encoded 256-bit key, the same on both clusters and unknown to the proxy. |
| `--spi-events-listener--switchyard--dispatch-timeout` | How long a Keycloak request waits after its commit for the lock of the [race guard](operations.md#the-race-guard), and then for the proxy; default `300ms`. |
| `--spi-events-listener--switchyard--resync-max-entries` | The maximum number of users, sessions, revoked tokens and stored events in one resync request; default `100`. |
| `--spi-events-listener--switchyard--capture-refresh-interval` | How often each node checks the capture state again, in case it missed a change; default `60s`. |
| `--spi-events-listener--switchyard--outbox-send-timeout` | On Keycloak 26.7 and later, how long a node may take to send a change from its outbox, including the wait for the lock of the race guard; default `5s`. |
| `--spi-events-listener--switchyard--outbox-max-retry-time` | On Keycloak 26.7 and later, how long a change in the outbox may keep failing while its destination is ready, before it becomes a dead letter; default `1h`. |
| `--spi-events-listener--switchyard--peer-url` | The other cluster's internal base URL, not the proxy listener; set it to enable direct routing and peer checks. |
| `--spi-events-listener--switchyard--direct-apply-window` | The time added to the send time for `Switchyard-Apply-By` on direct sends; default `5s`. |

## Options of the proxy

The proxy is a Quarkus application; each option is a property or an environment variable.
The proxy refuses to start with a property `switchyard.*` or a variable `SWITCHYARD_*` that is not one of these options, apart from the variables that Kubernetes sets for a Service named `switchyard` or `switchyard-*`.

| Property | Environment variable | Value |
|---|---|---|
| `switchyard.secret` | `SWITCHYARD_SECRET` | The shared secret, at least 32 bytes in UTF-8; the proxy does not start without it. |
| `switchyard.clusters.blue.url` | `SWITCHYARD_CLUSTERS_BLUE_URL` | `BLUE`'s URL for the proxy: a load balancer on the internal network that routes only to `BLUE`'s ready nodes, for example `https://keycloak-blue.internal:8443`; see [A load balancer in front of each cluster](operations.md#a-load-balancer-in-front-of-each-cluster). Its path is Keycloak's `--http-relative-path`, such as `/my-keycloak`, and must be the same as `GREEN`'s, plain segments without a query or fragment, or the proxy refuses to start. |
| `switchyard.clusters.green.url` | `SWITCHYARD_CLUSTERS_GREEN_URL` | `GREEN`'s URL for the proxy, as for `BLUE`, for example `https://keycloak-green.internal:8443`. |
| `switchyard.initial-mode` | `SWITCHYARD_INITIAL_MODE` | The mode after a start; default `BLUE`. |
| `switchyard.forward-timeout` | `SWITCHYARD_FORWARD_TIMEOUT` | How long the proxy tries to apply a batch on the peer before it answers the extension while a switch drains, in its closing step and in its entry step; outside a switch it answers once the batch is queued. Default `200ms`, shorter than the extension's dispatch timeout. |
| `switchyard.delivery.concurrency` | `SWITCHYARD_DELIVERY_CONCURRENCY` | Concurrent deliveries per target; default `8`. |
| `switchyard.delivery.request-timeout` | `SWITCHYARD_DELIVERY_REQUEST_TIMEOUT` | How long one delivery of a queued batch may take before the proxy retries it; default `30s`. The cluster must apply the batch 5 seconds before this time ends, or half of it for a timeout shorter than 10 seconds, and answers `503` after that. |
| `switchyard.delivery.initial-backoff` | `SWITCHYARD_DELIVERY_INITIAL_BACKOFF` | The wait before the first retry of a batch whose delivery failed with an error, a timeout or a status other than `204` and `422`; it doubles with each attempt; default `100ms`. A rejected batch, with `422`, is not retried. |
| `switchyard.delivery.max-retry-time` | `SWITCHYARD_DELIVERY_MAX_RETRY_TIME` | How long a batch may keep failing before the proxy stops retrying it, counts it as failed and logs its resync body; only the time while the cluster is ready counts; default `5m`. |
| `switchyard.delivery.max-backoff` | `SWITCHYARD_DELIVERY_MAX_BACKOFF` | The longest wait between two retries of a batch; default `10s`. Until the batch applies, later batches of the same users and sessions wait too. |
| `switchyard.delivery.poll-interval` | `SWITCHYARD_DELIVERY_POLL_INTERVAL` | How often the delivery looks for batches to deliver, besides when a batch arrives or a cluster turns ready; default `1s`. |
| `switchyard.token-body-limit` | `SWITCHYARD_TOKEN_BODY_LIMIT` | The largest token request body the proxy reads to route a code, and while draining the largest token, revocation, introspection or logout request body it reads to [hold](operations.md#the-hold) a request, and the largest SAML message it reads to route a single logout; default `64K`. |
| `switchyard.connection.max-lifetime` | `SWITCHYARD_CONNECTION_MAX_LIFETIME` | How long a pooled connection to a cluster stays open, for public traffic and deliveries, before the proxy closes it once its requests have finished, so a node that restarts or joins gets requests; default `2m`. |
| `switchyard.hold.timeout` | `SWITCHYARD_HOLD_TIMEOUT` | How long the proxy holds a request while draining and a queued batch names its user or session, or the record of its device or CIBA poll, see [The hold](operations.md#the-hold); default `2s`. |
| `switchyard.hold.max-requests` | `SWITCHYARD_HOLD_MAX_REQUESTS` | The most requests held per target; further requests are forwarded without a hold; default `1000`. |
| `switchyard.drain.time` | `SWITCHYARD_DRAIN_TIME` | How long a switch drains when the request names no `drain`, as a duration such as `60s` or `5m`; default `60s`. |
| `switchyard.readiness.interval` | `SWITCHYARD_READINESS_INTERVAL` | How often the proxy reads each cluster's capture endpoint, which tells whether the cluster is ready; default `1s`. |
| `switchyard.readiness.timeout` | `SWITCHYARD_READINESS_TIMEOUT` | How long one read of the capture endpoint may take before the cluster counts as not ready; default `2s`. |
| `switchyard.trusted-proxies` | `SWITCHYARD_TRUSTED_PROXIES` | Upstream proxies whose forwarding headers name the client, as IP literals or CIDR ranges; none by default, so the peer is the client. |
| `switchyard.proxy-headers` | `SWITCHYARD_PROXY_HEADERS` | The type of forwarding headers that the proxy reads from a trusted proxy and sends to the clusters, which must match Keycloak's `--proxy-headers`, see [Trusted proxies](operations.md#trusted-proxies): `forwarded` (default) reads and sends `Forwarded`; `xforwarded` reads `X-Forwarded-For`, `-Proto`, `-Host`, `-Port`, `-Ssl` and `-Prefix`, and sends `X-Forwarded-For`, `-Proto`, `-Host` and, from a trusted proxy, `-Prefix`. It replaces `switchyard.trusted-proxy-headers`, with which the proxy refuses to start. |
| `switchyard.queue.max-size` | `SWITCHYARD_QUEUE_MAX_SIZE` | The most the queue for one cluster takes, its batches' JSON in memory and its spill files on disk together, so the spill directory needs no more; default `2G`. With the spill on, the proxy keeps 16 MiB of it free for the read-back, so it rejects a batch 16 MiB before the limit. A full queue rejects further batches, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). With the spill off the proxy ignores it and `switchyard.queue.memory-size` bounds the queue. |
| `switchyard.queue.memory-size` | `SWITCHYARD_QUEUE_MEMORY_SIZE` | The bytes of the queued batches that the proxy keeps in memory per cluster; default `64M`, at least `1K`. |
| `switchyard.queue.spill-directory` | `SWITCHYARD_QUEUE_SPILL_DIRECTORY` | The directory for the queued batches that do not fit in memory, relative to the proxy's working directory; default `spill`, and `/home/build/spill` in the container image. An empty value turns the spill off. The proxy refuses to start when it cannot write the directory, deletes the files of a previous run at start, and logs a `WARN` line when the free space is below `switchyard.queue.max-size`. |
| `switchyard.rules-file` | `SWITCHYARD_RULES_FILE` | The path of a YAML [rules file](#the-rules-file) with rules that classify writes to custom endpoints as open or frozen, ahead of the built-in rules; none by default. The proxy logs the file's path and SHA-256 hash at start, and does not start with an invalid file. |
| `switchyard.freeze.message` | `SWITCHYARD_FREEZE_MESSAGE` | What a [refused write](#refused-writes) tells its caller, before its reference; default `This change is paused while Keycloak is being upgraded; try again later or contact your administrator`. The proxy does not start with a blank message. |
| `switchyard.state.directory` | `SWITCHYARD_STATE_DIRECTORY` | The directory of the [state file](operations.md#the-state-file), relative to the working directory; default `data`. |
| `switchyard.state.enabled` | `SWITCHYARD_STATE_ENABLED` | Whether the proxy keeps its mode and capture state in the state file; default `true`, and `false` in the Quarkus `dev` and `test` profiles. |
| `switchyard.status.require-secret` | `SWITCHYARD_STATUS_REQUIRE_SECRET` | Whether the status page shows in full only with the shared secret as a bearer token; without it, the page shows only the name Switchyard, the logo and that the proxy runs; default `false`. |
| `quarkus.http.port` | `QUARKUS_HTTP_PORT` | The public port; default `8080`. |
| `quarkus.management.port` | `QUARKUS_MANAGEMENT_PORT` | The management port; default `9000`. |
| `quarkus.shutdown.delay` | `QUARKUS_SHUTDOWN_DELAY` | How long the proxy reports not ready and keeps serving after it is asked to stop, see [Health and shutdown](operations.md#health-and-shutdown); default `5s`, and `0s` in the Quarkus `dev` and `test` profiles. |
| `quarkus.shutdown.timeout` | `QUARKUS_SHUTDOWN_TIMEOUT` | How long the proxy then waits for the requests in flight before it stops; default `20s`. |

### Quarkus options Switchyard relies on

The proxy takes its TLS settings from Quarkus; the [TLS section](operations.md#tls) of the operations guide says how to set them.

- `quarkus.http.ssl.certificate.files` and `quarkus.http.ssl.certificate.key-files` (`QUARKUS_HTTP_SSL_CERTIFICATE_FILES`, `QUARKUS_HTTP_SSL_CERTIFICATE_KEY_FILES`): the certificate and key of the public port, which then serves HTTPS on `8443`, see the [Quarkus HTTP reference](https://quarkus.io/guides/http-reference#ssl).
- `quarkus.http.insecure-requests` (`QUARKUS_HTTP_INSECURE_REQUESTS`): `disabled` to answer on HTTPS only.
- `quarkus.management.ssl.certificate.files` and `quarkus.management.ssl.certificate.key-files` (`QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES`, `QUARKUS_MANAGEMENT_SSL_CERTIFICATE_KEY_FILES`): the certificate and key of the management port, see the [Quarkus management interface reference](https://quarkus.io/guides/management-interface-reference).

The proxy turns off Quarkus' metrics of its HTTP server, its HTTP client, Vert.x and Netty with `quarkus.micrometer.binder.http-server.enabled`, `quarkus.micrometer.binder.http-client.enabled`, `quarkus.micrometer.binder.vertx.enabled` and `quarkus.micrometer.binder.netty.enabled` set to `false`, as their tags would carry the paths of the public traffic with realm names and IDs; don't turn them on.

The container image sets `SWITCHYARD_STATE_DIRECTORY` to `/home/build/data`, the directory to mount a persistent volume at, see [The state file](operations.md#the-state-file).

## Endpoints of the proxy

The public port, `8080` by default, serves all traffic to Keycloak.
It answers `404` for `/realms/*/switchyard` and `/admin/realms/*/switchyard` and everything below them, without contacting a cluster, in every form Keycloak resolves to them, such as percent-encoded characters, dot segments, repeated slashes and path parameters, and `400` for a path that does not decode as UTF-8 percent-encoding.

The management port, `9000` by default, serves the endpoints below.
Each endpoint under `/q/switchyard/` needs the shared secret as a bearer token and answers `401` without it; the health endpoints and the metrics need no secret, and the status page needs none unless `switchyard.status.require-secret` is `true`.

### For operators

| Endpoint | Purpose | Answers |
|---|---|---|
| `GET /q/switchyard/status` | The [status JSON](#the-status-json). | `200`. |
| `POST /q/switchyard/cutover` with the JSON body `{"mode": "<mode>", "drain": "<duration>", "force": true}`, of which `drain` and `force` are optional | Requests `BLUE` or `GREEN`. A request for the other cluster's mode starts a switch: the proxy first waits up to 10 seconds, in the entry step, for the batches already queued for the new cluster to be applied or to fail, and then the mode becomes `DRAINING_TO_<cluster>` for the drain time, `drain` (a duration such as `5m`, `0s` ends the drain at once) or `switchyard.drain.time`, and then the proxy closes the drain and switches by itself. A new request for the same mode while the switch drains or closes moves the end of the drain to its own drain time. A request for the mode the switch left returns to it at once. `"force": true` skips the entry step and the closing step's wait for the queue of the new cluster, see [Force a cutover](operations.md#force-a-cutover); a later request for the same mode without it makes the closing step wait again. The query parameters `?mode=<mode>&drain=<duration>&force=true` without a body still work until 1.0, and the proxy logs a `WARN` line for each such request, naming the body to send instead. | `200` with the `mode` and, when the request starts or moves a drain, the `drainDeadline` as a UTC time; `400` for a missing or unknown mode, an invalid `drain` or `force`, a body that is not a JSON object, has another field or a field of the wrong type, a body together with any of the query parameters, or a draining mode, which names the mode to request instead; `409` with the reason and the next step, see [Refusals](#refusals); `503` when the proxy cannot write its state file, and the mode stays. |
| `POST /q/switchyard/capture` with `{"state":"RECORDING"}` or `{"state":"SLEEPING"}` | Sets the capture state of both clusters. | `200` with the desired state and what each cluster reports; `400` for a missing or unknown state; `409` while draining, or with the reason and the next step when a node's extension comes from another Switchyard release, see [Refusals](#refusals); `503` when the proxy cannot write its state file, and the state stays. |
| `POST /q/switchyard/route` with `{"route":"direct"}` or `{"route":"proxy"}` | Chooses the route that the nodes of both clusters send captured changes by: `proxy`, the default, or `direct`, to the other cluster. The proxy keeps the choice in its state file and writes it to the capture record of both clusters, where Switchyard records, so the nodes learn it as they learn the capture state; the proxy never changes the chosen route on its own. `direct` is accepted only while both clusters are ready and every node of both has reported that it reaches the other cluster; the request then waits, up to 10 seconds, until the proxy's queues are empty and every live node reports `direct`, see [The route of replication](operations.md#the-route-of-replication). | `200` with the chosen `route` and what each cluster reports; `400` for a missing or unknown route; `409` with `ROUTE_NOT_READY` and the `nodes` that do not meet this, or with `QUEUE_NOT_EMPTY`, `ROUTE_NOT_CONFIRMED` or `ROUTE_CHANGE_RUNNING`, see [Refusals](#refusals); `503` when the proxy cannot write its state file, and the route stays. |
| `POST /q/switchyard/preflight` | Runs the [preflight check](#preflight-checks) against both clusters, as it runs before every wake and cutover. | `200` with the time and each check as `code`, `status` (`OK`, `WARN` or `ERROR`), `cluster`, `detail` and, unless `OK`, `next`; `401` without the secret. |
| `POST /q/switchyard/queue/purge` with `{"target":"BLUE"}` or `{"target":"GREEN"}` | Removes the batches queued for a cluster that will not return, those spilled to disk included, and deletes the cluster's spill files and its parked keys, and empties the cluster's list of failed batches. | `200` with the number of batches, their `seqId` range, the number of parked keys dropped and the number of failed batches cleared (`failedBatches`); `400` for a missing or unknown target; `409` with the reason, see [Refusals](#refusals). |
| `POST /q/switchyard/queue/failed/clear` with `{"target":"BLUE"}` or `{"target":"GREEN"}` | Empties the cluster's list of failed batches and its count of omitted ones, after you resynced them; `failed` keeps its count. It works in every mode and for a ready cluster, and answers `0` when nothing is open. | `200` with `{"target":"GREEN","cleared":3}`, the number of failed batches that were open; `400` for a missing or unknown target. |
| `POST /q/switchyard/rules/reload` | Reads the [rules file](#the-rules-file) again and uses it if it is valid; the counts of refused writes stay, and the logged lines of refused and unknown writes start again at once. | `200` with `sha256` and the lists `added`, `removed` and `changed` of rule names, empty for an unchanged file; `400` with the rule and the error when the file is invalid or unreadable, and the rules in use stay; `409` when the option is not set, see [Refusals](#refusals). |
| `POST /q/switchyard/timeline/clear` | Starts a new [timeline](#the-status-json) whose first entry records the clearing and your address; nothing else clears it. During a drain, the new timeline also keeps the entry of the drain, so a forced drain stays forced and shown. | `200` with the new timeline; `503` when the proxy cannot write its state file, and the timeline stays. |
| `GET /` | The status page, for a browser; it shows the chosen route, for each cluster the route and peer reachability of its nodes, its outbox's pending entries, dead letters and oldest entry, and the observed direct send totals with what they may miss, always as states and counts without node names, peer URLs or entry details; it shows the numbers of refused and unknown writes, and no paths, realms or keys, and it needs no secret unless `switchyard.status.require-secret` is `true`, and then a request without it gets a page with only the name, the logo and that the proxy runs. | `200`. |
| `GET /q/health/ready` | Readiness, for a load balancer or a Kubernetes probe: whether the proxy has read its state file and serves public traffic, not whether the clusters are ready; it needs no secret. Without a state file, the proxy also waits until each cluster has answered or failed its first capture report, and refuses the writes that the freeze refuses until then. | `200` with `UP`; `503` with `DOWN` before the proxy serves, until the first capture reports are in when there is no state file, and while it stops. |
| `GET /q/metrics` | The [metrics](#metrics) in the Prometheus text format, for Prometheus to scrape; it needs no secret. | `200`. |
| `GET /q/health/live` and `GET /q/health/started` | Liveness and startup, for Kubernetes probes; they need no secret. | `200` with `UP`; `503` with `DOWN`. |

### Internal to Switchyard

The extension calls these endpoints; don't call them yourself.
They are listed so you can allow them in network policies and the rules of other proxies, from the Keycloak nodes only.

| Endpoint | Purpose | Answers |
|---|---|---|
| `POST /q/switchyard/events` | The extension sends its batches here. | `202` with the batch's `seqId` and its outcome; `204` without a `seqId` when the proxy parked or dropped all its items, as the cluster that sent it is behind its spill; `400` for a malformed batch; `409` for a resync batch while the mode is not the steady mode of the cluster that sent it; `413` for a body larger than the limit; `503` when the queue for the other cluster is full. |
| `POST /q/switchyard/nodes` | Each node sends its report here every capture refresh interval; the proxy keeps the latest report of each node in memory. A report marked `departing` removes the matching node process's report and adds its final observed direct sends; a departure for an absent or replaced process changes nothing. | `204`; `400` for a report that lacks its cluster, node name, capture state or a positive refresh interval, or a departure without a process incarnation; `401` without the secret; `413` for a body larger than 64 KiB. |

## Endpoints of the extension

The extension adds these endpoints to each cluster; reach them on the internal network, not through the proxy's public port.

### For operators

| Endpoint | Purpose | Answers |
|---|---|---|
| `POST /admin/realms/<realm>/switchyard/resync` | An administrator resends users, sessions, revoked tokens and stored events, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). | See the next table. |
| `GET /admin/realms/<realm>/switchyard/outbox` | On Keycloak 26.7 and later, an administrator with `manage-users` in the realm lists the cluster's outbox entries of the realm, the changes that wait to be sent and the dead letters, oldest first, with the entity, the type, the attempts, the last error and the times, never the data; `max`, at most 1000, sets how many, 100 by default. | `200` with `pending`, `deadLetters` and `truncated`, which is `true` when there may be more; `401` and `403` as for the resync; `409` with the error `no_outbox` on Keycloak 26.6, which has no outbox table; `503` when the extension is not configured. |
| `POST /admin/realms/<realm>/switchyard/outbox/requeue` | Makes the entries that `id` names, repeated for more than one, or with `all=true` every dead letter of the realm, wait to be sent again, with their retry time restarted. | `200` with `requeued`, the number of entries; `400` unless the request names entries or `all=true`, not both; the other answers as for the list. |
| `DELETE /admin/realms/<realm>/switchyard/outbox` | Removes the entries that `id` names, or with `all=true` every dead letter of the realm, which the other cluster then never receives. | `200` with `removed`, the number of entries; the other answers as for the requeue. |

The resync endpoint answers:

| Response | Meaning |
|---|---|
| `202` | The proxy accepted the resync; the body shows its `seqId` and its `outcome`: `applied` on the other cluster, `queued` for later delivery, or `failed` as not applicable there. |
| `400` | The body is not a valid resync request. |
| `401`, `403` | The token is missing or expired, or the administrator lacks `manage-users` in the realm. |
| `409` | The proxy refused it: the mode is draining, or the active cluster is not the one that sent it; or, with the error `sleeping`, Switchyard sleeps on this node. |
| `502` | The extension could not reach the proxy, or the proxy did not answer within the dispatch timeout; try again. |
| `503` | The extension is not configured on this cluster, or, with the error `locked`, the rows of the users or sessions stayed locked for the dispatch timeout; try again. |

### Internal to Switchyard

The proxy calls these endpoints; don't call them yourself, and set the capture state through the proxy.
They are listed so you can allow them in network policies and the rules of other proxies, from the Switchyard proxy only.

| Endpoint | Purpose | Answers |
|---|---|---|
| `POST /realms/<realm>/switchyard/apply` | The proxy delivers a batch, with the shared secret as a bearer token, and the header `Switchyard-Apply-By` with the time in epoch milliseconds after which the cluster must not apply it. | `204` when applied; `400` for a malformed batch or header; `401` for a wrong secret, or when the extension is not configured; `409` with the error `apply_retry` and the reason when Keycloak refused a change for a reason that may pass on a later attempt, such as a concurrent change, which the proxy and the outbox relay retry; `422` with the reason when the batch does not apply, for example because a role it names does not exist; `503` with the error `apply_too_late` when the batch could not lock its users and sessions and apply before the time of `Switchyard-Apply-By`, which the proxy retries; a batch that names only a single-use key checks that time once before it applies and does not lock a row, so one that runs past the time can still commit after the proxy delivered a later batch of the same key. <!-- L-43 --> |
| `GET` and `POST /realms/master/switchyard/capture` | The proxy reads and sets the capture state and, with `"route":"proxy"` or `"route":"direct"` beside the state, the route, with the shared secret as a bearer token. | `200` with the capture report, which on Keycloak 26.7 and later has `outbox`, the counts of the cluster's outbox, `pending`, `deadLetters`, `oldestCreatedAt` and `oldestPendingCreatedAt`, counted in the database at each call; `400` for a missing or unknown state or route; `401` for a wrong secret, or when the extension is not configured; `404` in a realm other than `master`; `503` on Keycloak 26.7 and later when the count of the outbox fails, so the proxy takes the cluster as not ready. |
| `POST /realms/<realm>/switchyard/resync` | The proxy asks the cluster to resync the users and sessions it changed while it was behind its spill, with the shared secret as a bearer token and the body of an administrator's resync; the extension sends their current state to the proxy, which queues it for the other cluster. | As the administrator's resync, but `401` for a wrong secret, or when the extension is not configured, instead of `401`, `403` and the `503` for a missing configuration; and `400` with the error `too_many` and `maxEntries` for a request with more entries than `resync-max-entries`, which the proxy then sends in smaller parts; with `"outbox": true` in the body, on Keycloak 26.7 and later, the extension writes an outbox entry for each user and session instead of sending them and answers `202` with the outcome `outbox` and the number of entries, and `400` for a body that names revoked tokens or stored events. |
| `GET /realms/master/switchyard/preflight` | The proxy reads the facts that the cluster's database holds for its preflight check, with the shared secret as a bearer token; the read changes nothing. | `200` with the database's vendor and version, and each realm that allows user-managed access or has an enabled workflow with a delayed step, a `schedule.after` or scheduled steps, with those workflows and why; `401` for a wrong secret, or when the extension is not configured; `404` in a realm other than `master`. |

## Refusals

The proxy answers `409` or `503` with one of these reasons, and changes nothing.
Every `409` and `503` of the proxy has a JSON body with a stable code, the reason and the next step, for example:

```json
{"code":"BACKLOG","reason":"3 of the 12 batches queued for GREEN at the request were not applied within 10 seconds","next":"read the status for the queue and the failed batches of GREEN, wait until its queue shrinks, then request again, or force the cutover with \"force\": true"}
```

A script matches the code; the reason and the next step are free text that can change between releases.
The first column names the code, see [Codes](#codes).
A refused write on the public listener is the exception: its caller learns only that the change is blocked, as [Refused writes](#refused-writes) shows, and the codes `STRUCTURAL_FREEZE`, `UMA_FREEZE` and `UNKNOWN_WRITE` appear only in the proxy's log and in `writes.refused` of the status JSON.

| Code | Reason | Fix |
|---|---|---|
| `RESYNC_WRONG_MODE` | `a resync batch from BLUE is accepted only in mode BLUE, the mode is …` | Resync from the cluster that the mode routes to, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). |
| `TRANSITION_NOT_ALLOWED` | `transition BLUE -> GREEN is not allowed` | Request the other cluster's mode: from `BLUE` request `GREEN`, from `GREEN` request `BLUE`; while a switch drains, request its target or the mode it left. |
| `CLUSTER_NOT_READY` | `cluster GREEN is not ready: …` | The reason names the cause: the cluster does not answer at its URL, its capture endpoint answers `401` because the extension has another secret, `404` because the cluster runs without the extension or the URL does not lead to Keycloak, or another status because Keycloak is starting. Fix the cause and wait until the status shows the cluster ready. |
| `CLUSTER_NOT_RECORDING` | `cluster GREEN reports the capture state SLEEPING, not RECORDING` | [Wake Switchyard](operations.md#wake-before-an-upgrade) and wait one capture refresh interval. |
| `CLOCK_DIFFERS` | `the clocks of these nodes differ from the proxy's: green-1 (-3 s)`; answered for a wake and for a request that starts a switch, while a node's clock differs from the proxy's by more than 2 seconds plus half the time the proxy took to receive its report. | Synchronize the clocks of the nodes and of the proxy, for example with NTP, then request again. |
| `VERSION_MISMATCH` | `the extension of GREEN runs Switchyard 1.0.0, the proxy 1.1.0`; answered for a wake, for a request that starts a switch, and for a batch whose `Switchyard-Version` header differs from the proxy's; the extension logs the reason with the failed dispatch. | Run the same Switchyard release in the proxy and on every node, then request again; resync a refused batch from the Keycloak log. |
| `NODE_NOT_RECORDING` | `cluster GREEN has nodes that do not record or do not report: a, b`; answered for a request that starts a switch while a member of a reported view of either cluster does not report `RECORDING` or has not reported. | Wake Switchyard on the cluster, start or fix the named nodes, wait until they report `RECORDING`, then request again. |
| `OUTBOX_NOT_EMPTY` | `the outbox of cluster GREEN has 2 pending entries and 1 dead letter`; answered at once for a request that starts a switch while the outbox of either cluster has an entry, a dead letter included. A cluster that does not report an outbox, such as one on Keycloak 26.6, or that does not answer, blocks nothing here; an unreachable cluster is refused as `CLUSTER_NOT_READY`. The proxy reads the counts from each cluster when it checks, and falls back to the counts it last read when that read fails. | Wait until the pending entries are sent. List the entries with `GET /admin/realms/<realm>/switchyard/outbox` on the named cluster, requeue a dead letter with `POST /admin/realms/<realm>/switchyard/outbox/requeue?id=<id>` or remove it with `DELETE /admin/realms/<realm>/switchyard/outbox?id=<id>`, using `all=true` for all entries, then request again. |
| `BACKLOG` | `3 of the 12 batches queued for GREEN at the request were not applied within 10 seconds`; answered for a request that starts a switch, after its entry step waited 10 seconds. | Check that `GREEN` is healthy and has no failing batches, wait until the queue shrinks, then request again, or [force the cutover](operations.md#force-a-cutover). |
| `BACKLOG_TOO_OLD` | `a batch queued for GREEN was accepted more than 10 seconds ago, 12 batches are pending`; answered at once for a request that starts a switch. | As for `BACKLOG`: the queue is not being delivered. |
| `BACKLOG_SPILLED` | `cluster GREEN has 120 spilled batches and 3 parked keys, and a resync of them is in progress`; answered at once for a request that starts a switch while a cluster has batches in its spill, parked keys or a resync of them in progress. | Wait until the status shows no spill, no parked keys and no resync running for the cluster, then request again; read `targets.<cluster>.spill`. |
| `ENTRY_STEP_RUNNING` | `the entry step of another cutover request toward GREEN is running`; answered for every other cutover request, forced or not, while one waits in its entry step. | Wait for the other request to answer, read the status, then request again. |
| `MODE_CHANGED_CONCURRENTLY` | `the mode changed concurrently, now …`; also answered for a request that waited in its entry step when the mode changed meanwhile. | Another request changed the mode; read the status and decide again. |
| `CAPTURE_CHANGE_WHILE_DRAINING` | `the capture state cannot be changed while the mode is DRAINING_TO_GREEN` | Finish the switch, or return to the mode you came from, first. |
| `ROUTE_NOT_READY` | `the direct route needs both clusters ready and every node reaching the other cluster`, with `nodes` naming each cluster that is not ready, each cluster without a node report, and each node that does not report, has no peer URL configured, has not checked the other cluster yet or does not reach it; answered for a request for the route `direct`. | Check that the `peer-url` of each cluster leads to the other cluster's Keycloak, wait for the next node reports, and request again; the route `proxy` is always accepted. |
| `QUEUE_NOT_EMPTY` | `the queues did not empty within 10 seconds: GREEN has 1 pending and 0 in-flight batches`; answered for a request for the route `direct`, which keeps the nodes on the proxy route until neither queue has a batch; the route stays `proxy`. | Read the status for the queue and the failed batches of the cluster, wait until both queues are empty, then request again. |
| `ROUTE_NOT_CONFIRMED` | `the nodes did not report the route direct within 10 seconds: node blue-1 of cluster BLUE still reports the route proxy`; answered for a request for the route `direct` after the proxy sent it to both clusters; the proxy sends `proxy` again, and the route stays `proxy`. | Check that both capture endpoints and their nodes are reachable and that each node reports, then request again. |
| `ROUTE_CHANGE_RUNNING` | `a choice of the route direct waits for the queues and the nodes`; answered for a request for a route and for a cutover request while a request for the route `direct` waits. | Wait for that request to answer, read the status, then request again. |
| `ROUTE_NOT_PROXY` | `the route was not confirmed on every capture record and live node, or the outboxes did not empty within 10 seconds: node blue-1 of cluster BLUE still reports the route direct`, or `the capture record of cluster BLUE names the route direct, not proxy`; answered for a request that starts a switch. While the chosen route is `direct`, the request first has the nodes of both clusters send to the proxy and waits within the entry step for every live node to report `proxy` and for both outboxes to be empty; an unreachable capture report or a node that stopped reporting also blocks the entry, and the chosen route returns when the switch ends or the drain is reverted. | Check that both clusters and their capture endpoints are ready and every live node reports the route `proxy`, then request again. When the refusal names an outbox, handle it as for `OUTBOX_NOT_EMPTY`. |
| `PURGE_WHILE_DRAINING` | `the queue cannot be purged while the mode is DRAINING_TO_GREEN` | Finish the switch first. |
| `PURGE_ROUTED_TARGET` | `the queue of GREEN cannot be purged while the mode GREEN routes to it` | Purge only the queue of a cluster that the mode does not route to. |
| `PURGE_READY_TARGET` | `cluster BLUE is ready` | Stop the cluster and wait until the status shows it as not ready. |
| `STATE_FILE_NOT_WRITABLE` | The proxy cannot write its state file; answered with `503`, and the previous mode or capture state stays. | Make the state directory writable and request again. |
| `QUEUE_FULL` | The queue of the cluster is full; answered with `503` to the extension, which keeps the batch in its log. | Make the cluster ready or purge its queue, then resync from the Keycloak log. |
| `RULES_INVALID` | The reason names the rule and the error of the rules file, such as `rule 2 ("POST,… /realms/{realm}/custom/{thing}"): names an unknown response "…"`; answered with `400`, and the rules in use stay. | Fix the file and reload again. |
| `RULES_FILE_NOT_SET` | `the option switchyard.rules-file is not set, so the proxy has no rules file to read` | Set the option and restart the proxy, then reload after each edit. |
| `STRUCTURAL_FREEZE` | A write to the public listener that Switchyard does not replicate, refused by a rule while Switchyard records; answered with `409`, or the status of the rule. | Make the edit after Switchyard sleeps, or on both clusters directly if it is urgent. |
| `UMA_FREEZE` | As `STRUCTURAL_FREEZE`, for the UMA resources, permissions and policies of users. | As for `STRUCTURAL_FREEZE`. |
| `UNKNOWN_WRITE` | A write to the public listener that no rule classifies, refused while Switchyard records; answered with `409`. | Add a rule for the endpoint, or make the edit after Switchyard sleeps, or on both clusters directly if it is urgent. |

### Refused writes

A refused write answers in the format that Keycloak uses for its own errors at that endpoint, with the [configured message](#options-of-the-proxy) or the message of the rule, and a reference, and with `Cache-Control: no-store`:

```json
{"errorMessage":"This change is paused while Keycloak is being upgraded; try again later or contact your administrator (reference 3f9a2c1d)"}
```

Dynamic client registration, the UMA protection API and the stream management of SSF answer `{"error":"temporarily_unavailable","error_description":"…"}` with the same text.
A rule with its own media type and body answers that body, with each `{reference}` in it replaced by the reference.
The reference stands for the rule, or for the key of an unknown write, and changes when the proxy restarts: search the proxy's log for it to find the rule, and turn on `DEBUG` for the category `org.keycloak.switchyard.proxy.freeze.WriteGate` to see each refused request with its method, path and caller.

## The rules file

The option `switchyard.rules-file` names a YAML file with rules that classify writes, `POST`, `PUT`, `PATCH` and `DELETE`, under `/admin/` and `/realms/{realm}/` as open or frozen.
The proxy reads the operator's rules first and the [built-in rules](#built-in-rules) second, and the first rule that matches decides; a write that no rule matches is unknown.
The [operations guide](operations.md#the-freeze) describes when the proxy refuses which writes.

```yaml
responses:
  settings-frozen:
    status: 403
    message: The settings of my-extension are frozen during the upgrade
rules:
  - path: /realms/{realm}/my-extension/**
    methods: [POST, PUT]
    category: open
  - path: /admin/realms/{realm}/my-extension/settings
    category: frozen
    response: settings-frozen
  - path: /admin/realms/{realm}/my-extension/reports/{report}
    methods: [DELETE]
    category: frozen
    mediaType: application/json
    body: '{"error":"paused","ref":"{reference}"}'
```

| Key | Meaning |
|---|---|
| `responses` | Optional; a mapping of names to responses, each with the optional fields `status`, `message`, `mediaType` and `body` of a rule, so several rules share one. |
| `rules` | Required; the list of rules in the order the proxy tries them, which may be empty. |
| `path` | Required; the path from the root, starting with `/`. A segment `{name}` matches any one segment, and `**`, allowed only alone as the last segment, matches the rest of the path, also nothing; every other segment matches itself, case-sensitive. |
| `methods` | Optional; a list of `POST`, `PUT`, `PATCH` and `DELETE`; all four by default. |
| `category` | Required; `open` forwards the write, `frozen` refuses it while Switchyard records. |
| `response` | Optional, for a frozen rule; the name of a response of `responses`. |
| `status` | Optional, for a frozen rule; the status of the refusal, from `400` to `599`; `409` by default. |
| `message` | Optional, for a frozen rule; replaces `switchyard.freeze.message` in the refusal. |
| `mediaType`, `body` | Optional, for a frozen rule, and only together; the proxy answers this body with this media type instead of the [refusal's JSON](#refused-writes), with each `{reference}` replaced by the reference. |

The proxy matches a rule against the path as Keycloak resolves it, without the query, matrix parameters, empty segments and `.` segments, and with `..` resolved, and against the path decoded before and after it is split into segments; a write is frozen when any of these forms is frozen, and unknown when any is unknown and none is frozen.
A frozen rule of the operator refuses with the code `STRUCTURAL_FREEZE`.
The proxy names each rule by its methods and path, such as `POST,PUT /realms/{realm}/my-extension/**`, in its log lines, its status JSON and its errors.

The proxy does not start with an invalid file, and a [reload](#endpoints-of-the-proxy) of an invalid file keeps the rules in use; the error names the rule.
A file is invalid when it is larger than 1 MiB, does not parse, uses YAML anchors or aliases, has a field that the table does not list, or has a rule that:

- has the same path and methods as another rule;
- has a path that does not start with `/`, has an empty segment, or has `**` anywhere but alone as its last segment;
- has an unknown category or method;
- is open and sets a response or any of its fields;
- names an unknown response, or names one and sets fields of its own;
- sets a status outside `400` to `599`, or a media type without a body or a body without a media type.

The proxy logs `Using the rules file … with … rules, SHA-256 …` at start, and records the file's SHA-256 hash in the timeline when it differs from the last one there.

## Built-in rules

The proxy holds its built-in rules, for every supported Keycloak version, and tries them after the operator's rules, in their order.
They are in the format of the [rules file](#the-rules-file), in [builtin-rules.yaml](../switchyard-proxy/src/main/resources/builtin-rules.yaml), which the release ZIP holds as `builtin-rules.yaml` for reference; the proxy does not read that copy.
Two fields appear only in the built-in rules: `code`, `STRUCTURAL_FREEZE` or `UMA_FREEZE`, and `errorStyle: oauth`, which answers `{"error":"temporarily_unavailable","error_description":"…"}` instead of `{"errorMessage":"…"}`.

One exception is not in the file: a `PATCH` of `/realms/{realm}/scim/v2/Groups/{id}` that changes only the group's `members` is open, and the proxy reads up to 1 MiB of its body to tell, so a larger, compressed or unreadable body stays frozen.
Every other write under `/admin/` or `/realms/{realm}/` that no rule matches is unknown, such as the writes to the endpoints of an extension; its key is its method and its path up to the provider's segment, such as `POST /admin/realms/{realm}/my-extension/…`.

## The status JSON

`GET /q/switchyard/status` answers with these fields; the healthy value is the one to expect during an upgrade when nothing needs your attention.

| Field | Meaning | Healthy |
|---|---|---|
| `schemaVersion` | The version of this JSON; it rises only when a field is removed or changes meaning, not when a field or a code is added. | The one your script expects. |
| `proxyVersion` | The proxy's version. | The release you installed. |
| `mode` | The current mode. | The mode you requested. |
| `route` | The route of replication that the operator chose, `proxy` or `direct`; the nodes use it while Switchyard records. | `proxy` unless you chose `direct` with `POST /q/switchyard/route`. |
| `capture` | The desired capture state; absent until it is set or adopted from the clusters. | `RECORDING` during an upgrade, `SLEEPING` between upgrades. |
| `captureSince` | When the capture state last changed, as a UTC time; absent until the capture state is known. Read it with `capture` as "recording since" or "sleeping since". | Matches the start of your upgrade, or of the sleep after it. |
| `advice` | The next steps for the current state, see [Advice](#advice). | The steps you expect next. |
| `advice[].code` | The [advice code](#advice) of the step. | A step of your upgrade. |
| `advice[].cluster` | The cluster the step concerns; `null` when it concerns none. | The cluster you expect. |
| `advice[].command` | The command to copy, with the variables `SWITCHYARD_SECRET` and `MANAGEMENT_URL`; `null` when the step has none. | A command for the step. |
| `advice[].blockedBy` | What blocks the step, each as `code` and `cluster`; empty when nothing does. | Empty for the step you do next. |
| `advice[].blockedBy[].code` | The state or refusal code of the blocker. | None for the step you do next. |
| `advice[].blockedBy[].cluster` | The cluster the blocker concerns; `null` when it concerns none. | None for the step you do next. |
| `advice[].notBefore` | The UTC time before which the step is not safe; `null` when there is none. | `null`, or past. |
| `cutover` | The switch in progress: `from`, `to`, `step` (`DRAIN` or `CLOSING`), `deadline` (the end of the drain as a UTC time), `millisLeft` (absent once the drain ended), `requestsInFlight` (to the cluster the switch leaves), `pendingBatches` (queued for the target) and `codes`; absent unless the mode is a draining mode. | Absent, or a drain that ends soon. |
| `forcedCutover` | The latest cutover that `"force": true` requested: `at` (UTC time), `by`, `to`, `pendingBatches` (queued for the target then) and `resync`, the request body that resyncs their users and sessions, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). Absent until a forced cutover, and after a restart or a cutover that is not forced; the proxy logs the same body. Only here and in the log, never on the status page. | Absent. |
| `timeline.entries` | The latest 100 changes of mode and capture state, of the rules file and of the proxy's starts and stops, oldest first. Each has `at` (UTC time), `kind` (`MODE`, `CAPTURE`, `DEADLINE`, `CLOSING`, `REFUSED`, `CLEARED`, `RULES`, `START` or `STOP`), `from` and `to` (the mode or capture state; absent for `CLEARED`; for `DEADLINE` and `CLOSING`, `to` is the draining mode, a `REFUSED` entry records a cutover that the entry step refused with `from` the mode that stays, `to` the requested mode and `pendingBatches`, the batches queued for the new cluster that it counted, and a `DEADLINE` entry has `deadline`, the new end of the drain) and `by` (the address of the caller, or `adoption` for a capture state the proxy took from the clusters at start). A `MODE` or `DEADLINE` entry of a request with `"force": true` has `forcedPending`, the batches pending toward the target at that moment. A `MODE` entry has `counters`: `pending`, `delivered`, `failed` and `rejected` of each cluster at the switch, and, when it leaves a draining mode, `drainMillis`, the duration of the drain in milliseconds. A `RULES` entry records that the SHA-256 hash of the operator's rules file differs from the last one in the timeline, at the proxy's start or after a reload, and has `rulesHash` and `by`, the address of the caller or `start`; a `CAPTURE` entry to `RECORDING` has `rulesHash` too, so the timeline shows which rules applied during an upgrade. A `START` and a `STOP` entry record the proxy's start and graceful stop, only while Switchyard records or a drain is open: `START` has `version`, `rulesHash` (absent without a rules file) and `lastStopGraceful`, which is `false` when the proxy before it did not stop gracefully, so batches it queued are lost, and `STOP` has `counters` of each cluster's queue. The proxy keeps it in its state file across restarts, sleeps and wakes. | The changes you made. |
| `timeline.dropped` | How many older entries the proxy dropped since the timeline was last cleared. | `0`. |
| `writes.refused` | The writes that the proxy refused while Switchyard records, per [code](#refusals) (`STRUCTURAL_FREEZE`, `UMA_FREEZE`, `UNKNOWN_WRITE`), counted since Switchyard last woke; the counts start again at each change of the capture state to `RECORDING`. The proxy keeps them in memory, so a restart empties them. | `{}`. |
| `writes.since` | The time from which `writes.refused` counts: the change of the capture state to `RECORDING` that the counts follow. `null` while Switchyard has not woken since the proxy started. | `null`. |
| `writes.unknown` | The writes that no rule matched, per key, counted since the proxy started and not emptied by a wake or a reload: the method and the path up to the provider segment, such as `POST /admin/realms/{realm}/my-extension/…`, with the realm as `{realm}`. The proxy counts at most 1,000 keys; the writes of further keys are counted under `other`. | `{}`. |
| `writes.rules` | The operator's rules file in use: `path`, `sha256`, `loadedAt` (UTC time of the start or of the last valid [reload](#endpoints-of-the-proxy)) and `rules`, each with `name`, `methods`, `pattern`, `category` (`FROZEN` or `OPEN`) and, when the rule sets any, `response` with its `status`, `message`, `mediaType` and `body`. Absent when `switchyard.rules-file` is not set. | Absent. |
| `targets.<cluster>.keycloakVersion` | The Keycloak version the cluster last reported; `null` until it answers. | The version you run on it. |
| `targets.<cluster>.switchyardVersion` | The version of the extension the cluster last reported; `null` until it answers. | The same as `proxyVersion`. |
| `targets.<cluster>.verdict` | The verdict of the cluster, the same as on the status page: `OK`, `ATTENTION` or `PROBLEM`. | `OK`. |
| `targets.<cluster>.codes` | The [state codes](#states) behind the verdict; empty when it is `OK`. | Empty. |
| `targets.<cluster>.ready` | Whether the cluster answers on its capture endpoint. | `true` for every running cluster. |
| `targets.<cluster>.pending` | Batches queued for the cluster. | `0`, or falling; it grows while the cluster is not ready. |
| `targets.<cluster>.inFlight` | Batches being delivered now. | Low, at most `switchyard.delivery.concurrency`. |
| `targets.<cluster>.oldestPendingSeqId` | The `seqId` of the oldest pending batch; `null` when there is none. | `null`, or moving on. |
| `targets.<cluster>.oldestPendingAcceptedAt` | When the proxy accepted the oldest pending or in-flight batch, as a timestamp; `null` when there is none. | `null`, or recent. |
| `targets.<cluster>.delivered` | Batches the cluster applied since the proxy started. | Growing with the traffic. |
| `targets.<cluster>.failed` | Batches the cluster rejected as not applicable, batches the proxy gave up after the maximum retry time, and batches it could not write to its spill, since the proxy started; clearing the failed batches does not change it. | `0`; otherwise read `failedBatches`, fix the cause and resync. |
| `targets.<cluster>.failedBatches` | The latest 100 failed batches since the list was last cleared, in the order they failed, each with its `seqId`, `batchId`, `realm`, `sourceCluster`, `reason` and `resync`, the body that resyncs its users and sessions, without item contents. | Empty. |
| `targets.<cluster>.failedBatchesOmitted` | The failed batches left out of `failedBatches` since the list was last cleared, as it keeps only the latest 100; the proxy's log has the `resync` body of each. | `0`. |
| `targets.<cluster>.rejected` | Batches the proxy refused because the cluster's queue was full. | `0`; otherwise resync them from the extension's log. |
| `targets.<cluster>.lastError` | The last delivery error, such as `HTTP 503` or a connection error; `null` when there is none. | `null`, or an old error while everything else is healthy. |
| `targets.<cluster>.droppedItems` | Session updates that a later sign-out superseded. | Any value. |
| `targets.<cluster>.echoedLogouts` | Sign-outs sent back to the cluster they came from while draining. | Any value. |
| `targets.<cluster>.held` | Requests [the hold](operations.md#the-hold) delayed. | Any value while draining. |
| `targets.<cluster>.holdTimeouts` | Held requests forwarded after the hold timeout. | `0`, or rare. |
| `targets.<cluster>.holdOverflows` | Requests forwarded without a hold because `switchyard.hold.max-requests` was reached. | `0`. |
| `targets.<cluster>.spill.spilling` | Whether the queue toward the cluster spills to disk now. | `false`, or `true` while the cluster is away. |
| `targets.<cluster>.spill.spilledBatches` | Batches in the spill, which `pending` counts. | `0`, or falling once the cluster returns. |
| `targets.<cluster>.spill.spilledBytes` | The JSON size of the batches in the spill. | `0`, or falling. |
| `targets.<cluster>.spill.diskBytes` | The bytes that the target's spill segments take on disk, which are larger than the JSON size by the encryption's overhead. | `0`, or falling. |
| `targets.<cluster>.spill.memoryBytes` | The JSON size of the batches in memory, against `switchyard.queue.memory-size`. | Below the memory size. |
| `targets.<cluster>.spill.behindSpill` | Whether the cluster is behind its spill: it spills, its first batch in memory came back from the spill, or its spill was lost and not yet cleared. | `false`. |
| `targets.<cluster>.spill.parkedKeys` | Keys of state snapshots that the cluster wrote while it was behind its spill and that its resync has not answered. | `0`. |
| `targets.<cluster>.spill.resyncRunning` | Whether the resync of the parked keys runs. | `false`. |
| `targets.<cluster>.spill.lostKeys` | Parked keys that could not be kept since the proxy started. | `0`; otherwise clone the cluster's database again or resync the users who changed. |
| `targets.<cluster>.spill.lostBatches` | Batches lost to a spill with a record that could not be read, since the proxy started. | `0`. |
| `targets.<cluster>.spill.needsClone` | Whether the cluster lost its spill and needs a new clone of the other cluster's database; it stays `true` until you purge the queue of the cluster or put Switchyard to sleep. | `false`. |
| `targets.<cluster>.capture.reachable` | Whether the last read of the cluster's capture endpoint succeeded. | `true` for every running cluster. |
| `targets.<cluster>.capture.state` | The capture state the cluster reports, only while it answers. | The desired `capture`. |
| `targets.<cluster>.capture.stored` | Whether the cluster records after a stored capture state; `false` while it sleeps. | `true` once you wake Switchyard. |
| `targets.<cluster>.capture.ageMillis` | How long ago the cluster's capture state was set to `RECORDING`; none while it sleeps. | Larger than `refreshIntervalMillis` before you clone or switch. |
| `targets.<cluster>.capture.outbox` | The counts of the cluster's outbox, which the cluster counts in its database whenever the proxy reads its capture report: `pending` (entries to send), `deadLetters` (entries that failed for good) and `oldestAgeMillis` (the age of the oldest entry by the proxy's clock; absent without one). Absent on Keycloak 26.6, which has no outbox, and until the proxy has read a report; while the cluster does not answer, the last reported counts, see `outboxState`. A cutover starts only when both are `0` on both clusters, see [`OUTBOX_NOT_EMPTY`](#refusals). | `pending` and `deadLetters` are `0` before you switch. |
| `targets.<cluster>.capture.outboxState` | What the proxy knows of the cluster's outbox: `REPORTED` (`outbox` has current counts, an empty outbox shows `0`), `STALE` (the cluster does not answer, and `outbox` shows the last counts it reported, which may have changed since), `UNAVAILABLE` (no counts yet, so neither empty nor not empty) or `UNSUPPORTED` (the cluster runs Keycloak 26.6, which has no outbox). | `REPORTED` on Keycloak 26.7 and later, `UNSUPPORTED` on 26.6. |
| `targets.<cluster>.capture.refreshIntervalMillis` | How often each node of the cluster reads the capture state again. | The extension's `capture-refresh-interval`. |
| `targets.<cluster>.nodes` | The latest report of each node of the cluster since the proxy started; each node reports at its start, after each change of its capture state and of its cache cluster, and every capture refresh interval. | One entry per node you run. |
| `targets.<cluster>.nodes[].name` | The node's name in its cache cluster. | The names of your nodes. |
| `targets.<cluster>.nodes[].captureState` | The capture state the node acts on. | The desired `capture`. |
| `targets.<cluster>.nodes[].route` | The route the node sends captured changes by. | The chosen `route`; a node that has not read the latest record yet, or sleeps, shows `proxy`. |
| `targets.<cluster>.nodes[].peerConfigured` | Whether the node has a peer URL, independently of its reachability. | `true` for every node before you choose `direct`. |
| `targets.<cluster>.nodes[].peerReachable` | Whether the node reached the other cluster's capture endpoint at its last check; absent until it checked. | `true` for every node before you choose `direct`. |
| `targets.<cluster>.nodes[].cacheCluster` | The name of the node's cache cluster; `null` without one, such as with `--cache=local`. | The same for every node of the cluster. |
| `targets.<cluster>.nodes[].view` | The node's view of its cache cluster: `id` and the `members` by name; without a cache cluster, only the node itself. | The same `members` for every node, listing all of them. |
| `targets.<cluster>.nodes[].sharedDatabase` | Each cache cluster whose nodes announce themselves in the cluster's database within the last minute, as `name` and `members`; Keycloak before 26.7 records no time for these entries, so the node lists only its own cache cluster. | One cache cluster with all your nodes. |
| `targets.<cluster>.nodes[].receivedAt` | When the proxy received the node's latest report. | Within the last refresh interval. |
| `targets.<cluster>.nodes[].silent` | Whether the node has not reported for two capture refresh intervals. | `false`; a node's accepted departure removes its report. Without a departure, the proxy forgets it with the next report of a node of its cluster, once no reporting node of its cache cluster lists it, or once the database no longer lists its cache cluster. |
| `targets.<cluster>.directSends` | The direct send attempts that the nodes of the cluster made towards the other cluster, as the proxy observed them in the nodes' reports since the proxy started: `counts`, one `attempts` total for each `origin` (`live`, `outbox_relay`, `resync`) and `outcome` (`acknowledged`, `rejected`, `timeout`, `failure`), `complete`, and `incomplete`, the reasons the totals may miss attempts. The totals do not decrease when a node stops reporting, leaves or restarts, and survive Switchyard sleeping; they reset when the proxy restarts. A node's first report only sets its starting point, so attempts before it are not counted, and attempts after its last report are not either. Retries count again, and a `timeout` does not say whether the peer applied the batch. Only the authenticated status shows them, and they carry no node name. | `complete` is `true` and the totals grow with the direct route; they do not increase while nodes use the `proxy` route. |
| `targets.<cluster>.directSends.incomplete` | Why the totals may miss attempts: `NO_REPORTS` (no node of the cluster has reported), `SILENT_NODES` (a node has stopped reporting), `MISSING_NODES` (a member of a reported view has not reported), `UNSUPPORTED_NODES` (a node's extension does not count direct sends) and `CHECKPOINT_LIMIT` (the proxy tracks 10,000 node starts per cluster and ignores later ones until it restarts). | Empty. |
| `targets.<cluster>.cacheClusters` | One entry per cache cluster of the cluster, or per node without one: `name` (`null` without a cache cluster), `members` and `recording` (how many of the members of the reported views report `RECORDING`), `split`, `reporting`, `views`, `notReporting` and `otherState`. | `recording` equals `members`, `split` is `false` and `reporting` is `true`. |
| `targets.<cluster>.cacheClusters[].split` | Whether the reporting nodes of the cache cluster report different views, so it has not merged. | `false`. |
| `targets.<cluster>.cacheClusters[].reporting` | `false` while no node of the cache cluster has reported lately, or none has reported although the database lists the cache cluster. | `true`. |
| `targets.<cluster>.cacheClusters[].views` | Each view that nodes report, as `id`, `members` and `reportedBy`, all by node name. | One view. |
| `targets.<cluster>.cacheClusters[].notReporting` | The members that have not reported or have stopped reporting, by node name. | Empty. |
| `targets.<cluster>.cacheClusters[].otherState` | The members that report another capture state than `RECORDING`, by node name. | Empty while Switchyard records. |
| `preflight` | The result of the last [preflight check](#preflight-checks): `at` and `checks`, each as in the answer of `POST /q/switchyard/preflight`; absent until a check has run. | No check with `status` `ERROR`. |

A script matches the codes and the schema version, not the free text of a reason.

## Codes

Every code is stable: it is never renamed or reused, and a release may add codes.
The [refusal codes](#refusals) are in the table of the refusals.
A unit test checks that this page and the proxy name the same codes, in the first column of the tables of this section and of the refusals.

### States

The status JSON lists these codes per cluster in `codes`, except `DRAINING`, `CLOSING` and `REQUESTS_IN_FLIGHT`, which `cutover.codes` lists; the verdict is the worst level among them.

| Code | Meaning | Level |
|---|---|---|
| `VERSION_MISMATCH` | The cluster's extension and the proxy come from different Switchyard releases; `switchyardVersion` and `proxyVersion` name both. | `PROBLEM` |
| `NOT_READY` | The cluster does not answer on its capture endpoint while Switchyard needs it: it serves, a switch is draining, or Switchyard records. | `PROBLEM` |
| `DRAINING` | The switch to the other cluster drains; the cluster serves the logins that began on it until the drain ends. | `ATTENTION` |
| `CLOSING` | The drain ended and the switch waits to finish; see `cutover.codes` for what it waits for. | `ATTENTION` |
| `REQUESTS_IN_FLIGHT` | Requests to the cluster the switch leaves have not finished; the switch waits for them. | `ATTENTION` |
| `FAILED_BATCHES` | The cluster could not apply one or more batches since you last cleared them; `failedBatches` names the latest 100. | `PROBLEM` |
| `CAPTURE_DIFFERS` | The cluster reports another capture state than the desired one, for example because a node has not read the new state yet. | `ATTENTION` |
| `NODES_DIFFER` | A node of the cluster does not report the desired capture state, or has not reported; `cacheClusters` names the nodes. Shown only once a node of the cluster has reported. | `ATTENTION` |
| `SPLIT_VIEW` | The nodes of a cache cluster of the cluster report different views; `cacheClusters` lists the nodes of each view. Different views of different cache clusters are expected. | `ATTENTION` |
| `PENDING_BATCHES` | Batches are queued for the cluster. | `ATTENTION` |
| `OUTBOX_PENDING` | The cluster's outbox has pending entries that its nodes have not sent yet; `capture.outbox` has the count. It does not replace `OUTBOX_NOT_EMPTY`, which refuses a cutover. The proxy evaluates it from the last counts the cluster reported, also while the cluster does not answer or does not need Switchyard, and `capture.outboxState` tells whether they are current. | `ATTENTION` |
| `OUTBOX_DEAD_LETTERS` | The cluster's outbox has dead letters, entries that failed for good; requeue or remove them as for `OUTBOX_NOT_EMPTY`. Evaluated like `OUTBOX_PENDING`. | `PROBLEM` |

### Preflight checks

The [preflight check](operations.md#the-preflight-check) lists one entry per check; a check that finds nothing is one `OK` entry without a cluster, and a check that finds something is one entry per finding with the cluster, a `detail` that names what it found, and the next step.
Only `VERSION_MISMATCH`, `CLOCK_DIFFERS` and `NODE_NOT_RECORDING` are `ERROR` and refuse a wake or a cutover; every other finding is `WARN` and blocks nothing, except `OUTBOX`, which only informs.
The status page shows the code, the cluster and the next step, not the detail; for `WORKFLOW_ACROSS_SWITCH` it shows per cluster the number of workflows and of realms, and no names.

| Code | Meaning | Level |
|---|---|---|
| `VERSION_MISMATCH` | A node's extension, or the cluster's answers, come from another Switchyard release than the proxy; refuses a wake and a cutover. | `ERROR` |
| `NODE_NOT_RECORDING` | While Switchyard records, a member of a reported view does not report `RECORDING`, or has not reported; the cutover refuses it, see [Refusals](#refusals). | `ERROR` |
| `CLUSTER_NOT_READY` | A cluster does not answer on its capture endpoint, so the proxy could read no facts from it. | `WARN` |
| `KEY_ID_DIFFERS` | The nodes report different IDs of the encryption key, so one cluster could not decrypt what the other sends. | `WARN` |
| `CLUSTERS_SHARE_MEMBER` | `BLUE` and `GREEN` list the same node name in a reported view, so they may share a cache cluster; the cache cluster's name is not compared. | `WARN` |
| `CLOCK_DIFFERS` | The first report of a node clock differing from the proxy by more than 2 seconds plus half the report time warns; a second report at least 5 seconds later confirms it and refuses a wake and a cutover. On the direct route, the preflight reports the largest difference between live nodes with status `OK` when it is within half the smallest reported `direct-apply-window`, and refuses when it exceeds that limit or when a live node does not report that window. | `OK`, `WARN`, `ERROR` |
| `UNTESTED_VERSION` | A cluster runs a Keycloak minor release that no Switchyard test covers; a patch release of a tested minor passes. The tested minors are those of `.github/supported-versions.json` at the release. | `WARN` |
| `DISPATCH_TIMEOUT_TOO_SHORT` | A node's dispatch timeout does not exceed the proxy's forward timeout, so the extension could give up on a batch that the proxy still forwards. | `WARN` |
| `UNKNOWN_WRITES` | The proxy counted writes that no rule matches since it started; the `detail` names their keys and counts, and Switchyard refuses them while it records. | `WARN` |
| `CUSTOM_ENDPOINT` | A node runs a realm or admin realm resource provider that Keycloak does not ship and no rule of the rules file names as its provider segment; the `detail` names its path, and Switchyard refuses its writes while it records. | `WARN` |
| `SSF_POLL_STREAM` | A realm has an SSF stream that delivers by poll, so the security event tokens pending on the cluster that a switch drains from never reach the receiver; the `detail` names the realm and the receiver's client. | `WARN` |
| `CUSTOM_PROVIDER` | A node runs a provider of another vendor for an SPI that Switchyard wraps, which may write without Switchyard seeing it. | `WARN` |
| `WRAPPER_BYPASSED` | An option makes Keycloak use another provider than Switchyard's wrapper, so Switchyard does not see the writes. | `WARN` |
| `DATABASE_NOT_TESTED` | A cluster's database is not PostgreSQL, the only database that Switchyard's tests use. | `WARN` |
| `USER_MANAGED_ACCESS` | A realm has user-managed access on, whose permissions, shared resources and policies Switchyard does not capture yet. | `WARN` |
| `WORKFLOW_ACROSS_SWITCH` | A realm has a workflow with a delayed step, a schedule or scheduled steps, which can run on both clusters or lapse across the switch; the `detail` names the realm, the workflow and why. | `WARN` |
| `PREFLIGHT_UNREADABLE` | The proxy could not read the preflight facts of a ready cluster, for example because the extension answers with another secret or an older release. | `WARN` |
| `SPILL_SPACE_LOW` | The free space of the spill directory plus its spill files is below `switchyard.queue.max-size`, or the proxy cannot read it, so a full disk could fail writes of the spill before the queue reaches its limit; the check names no cluster. | `WARN` |
| `OUTBOX` | Informational, level `OK`: one entry per cluster whose Keycloak version is known, with a `detail` that says whether the cluster writes outbox entries (Keycloak 26.7 and later) or has no outbox table (Keycloak 26.6) and only logs a change that a node cannot send with its resync request; the status page does not show it. | `OK` |

### Advice

The status JSON lists these codes in `advice`, in the order of the steps, each with the `cluster` it concerns, the `command` to copy, the `blockedBy` entries, each a `code` (a [state code](#states) or a [refusal code](#refusals)) with the `cluster` it concerns and `notBefore`, a UTC time.
A step with an empty `blockedBy` and no `notBefore` in the future can be done now.
The status page shows the same steps in words; the commands use the variables `SWITCHYARD_SECRET` and `MANAGEMENT_URL` of the [operations guide](operations.md).

| Code | Meaning | Command |
|---|---|---|
| `RESYNC` | Batches for the cluster failed or were rejected; read `failedBatches` and the log, fix the cause and resync. | The status request. |
| `WAKE` | Wake Switchyard before an upgrade; blocked by `CAPTURE_CHANGE_WHILE_DRAINING` while a switch drains. | Set the capture state to `RECORDING`. |
| `PURGE_QUEUE` | The other cluster is not ready and batches are queued for it: if it will not return, purge its queue. | Purge the queue of that cluster. |
| `REMOVE_PROXY` | Removing the proxy is safe once Keycloak's login timeout, a realm setting that is 30 minutes by default, has passed since Switchyard went to sleep (`notBefore`); blocked by `PENDING_BATCHES` while batches are queued, purge them first. | None. |
| `CLONE_DATABASE` | Clone the database of the serving cluster (`cluster`) and start the other cluster on it, once all its nodes record, or without reported views, once one capture refresh interval has passed since the wake (`notBefore`); blocked by `CLUSTER_NOT_RECORDING` while that cluster does not record, `NODE_NOT_RECORDING` while a member of a reported view does not record or has not reported, and `SPLIT_VIEW` while its cache cluster is split. | None, it happens outside the proxy. |
| `SWITCH` | Switch the traffic to the other cluster (`cluster`); `blockedBy` has the refusals the cutover request would get now, `FAILED_BATCHES` while that cluster has failed batches that you have not cleared, and `SPLIT_VIEW` while a cache cluster of either cluster is split. | Request the mode of `cluster`. |
| `SLEEP` | A switch completed since the wake: when you no longer need the rollback, put Switchyard to sleep. | Set the capture state to `SLEEPING`. |
| `FINISH_SWITCH` | While the switch drains: end the drain now, when the logins started on the other cluster have finished, by requesting the mode of `cluster` with `"drain": "0s"`; `blockedBy` has the refusals of that request. Once the drain ended, there is no command: the proxy switches by itself, and `blockedBy` has `REQUESTS_IN_FLIGHT` for the cluster the switch leaves, `PENDING_BATCHES` for the target and `OUTBOX_NOT_EMPTY` for either cluster while they hold it. | Request the mode of `cluster` with `drain=0s`. |
| `RETURN` | While draining: return to the cluster the switch left (`cluster`); `blockedBy` has the refusals of that request. | Request the mode of `cluster`. |

## Metrics

The tables list each metric by the name of its `# TYPE` line in the Prometheus text format; a histogram or summary adds the series `_bucket` (histograms only), `_sum` and `_count` to that name, and a timer or summary also adds a gauge with the suffix `_max`, which the tables leave out.
Every metric of Switchyard is registered when the extension or the proxy starts, so a series with fixed tag values exists before the first event; only the counters named by a rule or a key appear with their first write.
No tag holds an ID, a request path or a secret.
The [operations guide](operations.md) says how to turn the metrics on and how to use them.
An end-to-end test checks that this page, a scrape of each component, the example dashboard and the example alert rules use the same names and types.

### The extension

Keycloak serves the extension's metrics on its management port, `:9000/metrics`, when it starts with `--metrics-enabled=true`; without it the extension counts nothing.
Each node counts for itself, so sum over the nodes of a cluster, except the gauges with the tag `scope` `cluster`, which every node reads from the same database table.

| Metric | Type | Unit | Tags | Meaning |
|---|---|---|---|---|
| `switchyard_build_info` | gauge | | `version` | Always `1`; `version` is the version of the extension. |
| `switchyard_capture_items_total` | counter | items | `type`, `state` | Items this node sends while `state` is `RECORDING`, or would send while it is `SLEEPING`, by the wire type of the item, such as `USER_UPSERT` or `SESSION_SYNC`. The count while asleep sizes the queue before Switchyard records. |
| `switchyard_capture_batch_bytes` | summary | bytes | | The JSON size of each batch this node sends to the proxy, which is what the proxy counts against its queue limit. |
| `switchyard_capture_send_seconds` | histogram | seconds | | The time of each captured batch's send on either route, whatever its outcome; the buckets are 25, 50, 100, 200, 300 and 1000 ms. |
| `switchyard_capture_send_failures_total` | counter | sends | `outcome` | Captured batches whose send on either route did not succeed: `timeout`, `failed` (another error) or `rejected` (the destination refused the batch). |
| `switchyard_direct_send_attempts_total` | counter | attempts | `origin`, `outcome` | Direct batch send attempts by this node, with `origin` `live`, `outbox_relay` or `resync`, and `outcome` `acknowledged`, `rejected`, `timeout` or `failure`. Retries count again; a timeout does not say whether the peer applied the batch. |
| `switchyard_guard_lock_wait_seconds` | summary | seconds | | The wait for the race guard's lock, until taken or given up. |
| `switchyard_apply_batches_total` | counter | batches | `outcome` | Batches the proxy delivered to this node: `applied` or `rejected`. |
| `switchyard_apply_skipped_events_total` | counter | events | `kind` | Stored events of a type this Keycloak does not know, which the apply skipped, by `kind` `user` or `admin`. |
| `switchyard_outbox_entries` | gauge | entries | `status`, `scope` | The entries of the cluster's outbox, by `status` `pending` or `dead_letter`, as the node read them at most ten seconds ago, always `0` on Keycloak 26.6, which has no outbox; `scope` is `cluster`, as every node reads the same table, so take one node's value or the maximum, not the sum. |
| `switchyard_outbox_oldest_age_seconds` | gauge | seconds | `scope` | The age of the oldest entry of the cluster's outbox, pending or dead letter, `0` without one; `scope` as above. |
| `switchyard_outbox_oldest_pending_age_seconds` | gauge | seconds | `scope` | The age of the oldest pending entry of the cluster's outbox, `0` without one, before the first count and on Keycloak 26.6; `scope` as above. |
| `switchyard_outbox_written_total` | counter | entries | | Entries this node wrote to the outbox. |
| `switchyard_outbox_sent_total` | counter | entries | | Entries this node sent from the outbox and the proxy acknowledged. |
| `switchyard_outbox_dead_lettered_total` | counter | entries | | Entries this node made dead letters. |
| `switchyard_outbox_removed_total` | counter | entries | | Entries an administrator removed through this node. |

Keycloak's own metrics, such as `http_server_requests_seconds` with `--http-metrics-histograms-enabled=true`, and the JVM's, are not Switchyard's and not listed here.

### The proxy

The proxy serves its metrics on its management port, `:9000/q/metrics`, and the port serves them to anyone who reaches it, as it serves the status page.
The `target` tag is `BLUE` or `GREEN`, the cluster that a queue or a delivery is for; the `source` tag is the cluster that is behind its spill and wrote the items or keys; the `cluster` tag is the cluster itself.

| Metric | Type | Unit | Tags | Meaning |
|---|---|---|---|---|
| `switchyard_build_info` | gauge | | `version` | Always `1`; `version` is the version of the proxy. |
| `switchyard_mode` | gauge | | `state` | `1` for the proxy's current mode, `0` for each other mode. |
| `switchyard_capture_desired` | gauge | | `state` | `1` for the capture state the proxy wants, `RECORDING` or `SLEEPING`; both are `0` while it is unknown. |
| `switchyard_cluster_ready` | gauge | | `cluster`, `state` | `1` for the readiness of the cluster, `ready` or `not_ready`, and `0` for the other. |
| `switchyard_cluster_capture` | gauge | | `cluster`, `state` | `1` for the capture state the cluster reports, `RECORDING`, `SLEEPING` or `UNKNOWN` while it is unreachable, and `0` for the others. |
| `switchyard_queue_batches` | gauge | batches | `target` | The batches in the target's queue, waiting or in delivery. |
| `switchyard_queue_bytes` | gauge | bytes | `target` | The bytes the queue takes, as it counts them against its limit: the JSON size of the batches in memory and the bytes of the spill files. |
| `switchyard_queue_oldest_age_seconds` | gauge | seconds | `target` | The age of the oldest queued batch, `0` when the queue is empty. |
| `switchyard_queue_limit_bytes` | gauge | bytes | `target` | The queue's limit in force, from `switchyard.queue.max-size`. |
| `switchyard_queue_received_total` | counter | batches | `target`, `outcome` | Batches the queue received: `accepted`, `rejected` because it was full, or `parked`, when the queue parked or dropped all items of a batch from a cluster behind its spill. |
| `switchyard_queue_memory_bytes` | gauge | bytes | `target` | The JSON size of the batches in the target's memory, which counts against `switchyard.queue.memory-size`. |
| `switchyard_queue_memory_limit_bytes` | gauge | bytes | `target` | The limit of the memory, `switchyard.queue.memory-size`. |
| `switchyard_spill_disk_bytes` | gauge | bytes | `target` | The bytes the target's spill segments take on disk. |
| `switchyard_spill_unread_bytes` | gauge | bytes | `target` | The bytes in the target's spill that the proxy has not yet read back. |
| `switchyard_spill_write_seconds` | summary | seconds | `target` | The time each write of a batch to the target's spill took, as a count, a sum and a maximum, without buckets. |
| `switchyard_spill_lost_batches_total` | counter | batches | `target` | Batches lost to a spill that could not be read. |
| `switchyard_parked_keys` | gauge | keys | `source` | The keys of snapshots that the cluster wrote while it was behind its spill and that its resync has not yet answered. |
| `switchyard_parked_keys_lost_total` | counter | keys | `source` | Keys that the proxy could not park, such as when the disk was full; their snapshots stay stale on the other cluster. |
| `switchyard_parked_resync_total` | counter | requests | `source`, `outcome` | Resync requests that the proxy sent to the cluster, for parked keys and, with the outbox flag, for the users and sessions of a batch it dropped: `accepted`, `retried` or `failed`. |
| `switchyard_behind_spill_items_total` | counter | items | `source`, `type`, `action` | Items that the cluster wrote while it was behind its spill, by item type and `action`: `parked`, `dropped`, `forwarded` or `echoed`; a type of a newer extension appears with its first item. |
| `switchyard_queue_dropped_items_total` | counter | items | `target` | Items dropped because a logout overtook them. |
| `switchyard_delivery_attempts_total` | counter | attempts | `target`, `outcome` | Delivery attempts: `delivered`, `retried` or `failed`; a batch given up counts as `failed`. |
| `switchyard_delivery_slot_seconds_total` | counter | seconds | `target` | The seconds that delivery slots were in use, summed over all slots. |
| `switchyard_delivery_concurrency` | gauge | slots | `target` | The configured number of concurrent deliveries, `switchyard.delivery.concurrency`. |
| `switchyard_replication_lag_seconds` | histogram | seconds | `target`, `draining` | The time from accepting a batch that found no batch waiting to its apply at the target, with `draining` `true` while a switch drains; the buckets are 25, 50, 100, 200, 500 and 1000 ms. |
| `switchyard_hold_requests_total` | counter | requests | `target`, `outcome` | Requests held for a batch to apply: `released` when it applied, `timeout` when the hold ended first. |
| `switchyard_writes_refused_total` | counter | writes | `rule` | Writes refused while Switchyard records, by the name of the rule that refused them, or by the key of an unknown write; the series appears with the first refusal. |
| `switchyard_writes_unknown_total` | counter | writes | `key` | Unknown writes forwarded while Switchyard sleeps, by key; the series appears with the first such write. |

The `key` of an unknown write is its method and its path up to the segment of the provider, with the realm's name replaced by `{realm}`, such as `PUT /admin/realms/{realm}/my-extension/…`, as the status JSON's `writes.unknown` names it; at most 1,000 keys are counted, the writes of further keys under `other`.
The proxy also serves the JVM and system metrics of Quarkus, such as `process_uptime_seconds`, and none of the HTTP server, HTTP client or Vert.x metrics.

## Log messages

These messages ask for an action.
The [operations guide](operations.md) explains the cases in more depth.

### The extension

| Message | Action |
|---|---|
| `Switchyard is not configured, so it captures nothing and rejects every apply request. …` | Set the option that the message names, see [Options of the extension](#options-of-the-extension), and restart the node. |
| `Keycloak uses the … provider '…' instead of 'switchyard', so Switchyard does not see its writes; …` | Remove the `--spi-…--provider` option that selects another provider for this SPI. |
| `No … provider to wrap` | Keycloak has no provider for this SPI to wrap; check that the node starts with a supported Keycloak version. |
| `The user provider method … is in none of Switchyard's lists, …` or `The federated storage method … is in none of Switchyard's lists, …` | This Keycloak version has a method that Switchyard does not know; check that the version is supported, and report it. |
| `Dispatch failed for batch … ; to resync, send …`, with `the proxy responded 409: …` naming both Switchyard releases when they differ | Only on Keycloak 26.6, which has no outbox: [resync](operations.md#failed-dispatches-and-resync) with the body the line names, from the cluster that logged it. |
| `Guard timed out for batch …, sending it unguarded; to resync, send …` | Only on Keycloak 26.6: resync as for a failed dispatch. |
| `Could not write batch … to the outbox: …; to resync, send …` | Fix the database's cause the line names, and resync with the body the line names, from the cluster that logged it. |
| `The outbox entry … of … in realm … is a dead letter: …` | Fix the cause the reason names, then requeue the entry, or remove it, see [Dead letters](operations.md#dead-letters). |
| `The outbox relay's round failed: …` | Check the database of the cluster; the relay tries again in its next round. |
| `Cannot read the outbox counts for the capture report: …` | Check the database of the cluster; until the count succeeds, the capture report answers `503` and the proxy takes the cluster as not ready. |
| `Cannot delete the outbox entries of the other cluster: …` | Check the database; the next node that starts tries again, and until then the inherited entries stay, harmless, as the relay never sends them and the counts leave them out. |
| `Switchyard on … deleted … outbox entries, as it sleeps now` or `Switchyard deleted … outbox entries of the other cluster, which this database inherited` | None; at `INFO`, the entries that sleeping or a clone made obsolete. |
| `An administrator requeued … outbox entries of realm …`, `An administrator removed … outbox entries of realm …` or `Resync in realm … into the outbox: … entries` | None; at `INFO`, this records the call. |
| `Capture failed in realm … for …` | Resync the users and sessions it names with a body you write yourself. |
| `Rejected batch … from … for realm … at item …: …` | The batch does not apply on this cluster; fix the cause, usually a structural change that broke the freeze or another encryption key, and resync. |
| `Could not record a user write`, `Could not record a write to federated storage`, `Could not record a single-use record`, `Could not record a revoked token`, `Could not capture the stored event …` | The change was not captured; resync the user, or ignore a lost single-use record, which is short-lived. |
| `Cannot read the capture record …` or `Replacing the capture record … that cannot be read` | Set the capture state again through the proxy. |
| `User … has verifiable credentials on the source's Keycloak …, which this Keycloak version does not store` | None; the user's verifiable credentials return after the next switch to a version that stores them. |
| `Skipped the stored … event … of the unknown type … from Keycloak …` | None; this Keycloak version does not know the event type. |
| `A request to the … endpoint from "…" failed authentication: …; further failures from this address are not logged for a minute` | Give the caller the same shared secret as this node; if the address is not your proxy, find out who calls. |
| `Switchyard cannot reach the verifiable credentials of this Keycloak version, …` | Check that the Keycloak version is supported. |
| `Switchyard ignores the unknown option …; did you mean …?` | Fix the option's name to the one the message suggests, or remove it. |
| `The option … was removed and Switchyard ignores it; …` | Replace the option as the message says. |

### The proxy

| Message | Action |
|---|---|
| `Cluster … rejected batch … (seqId …): …; to resync, send …` | Fix the cause the reason names, and resync with the body the line names. |
| `Gave up delivering batch … (seqId …) to cluster …: gave up after … of failing deliveries: …; to resync, send …` | The cluster stayed unreachable or failing for the maximum retry time; fix it. On Keycloak 26.7 and later, the proxy asks the source cluster to write the batch's users and sessions to its outbox, so resync only if it also logs that it gave up asking; on 26.6, resync with the body the line names. |
| `Gave up asking cluster … for outbox entries after … with …: realm …; to resync, send …` | Fix the cause, and resync with the body the line names on the cluster the line names. |
| `Delivery to cluster … failed with … (seqId …), retrying in … ms` | Check that the cluster is up and reachable; the proxy retries, and logs this at most once per cluster, status and minute. |
| `The queue for … is full (switchyard.queue.max-size) and rejects batches; …`, or `memory-size` for a queue that cannot spill | Make the cluster ready, or [purge](operations.md#purge-the-queue-of-a-cluster-that-will-not-return) the queue of a cluster that will not return; then resync the batches from the extension's log. |
| `The spill's disk for … is behind: too many batches wait for its writer, and the proxy rejects batches; …` | Check the disk of the spill directory and the room for the cache in the proxy's memory limit, see [Memory and disk](operations.md#memory-and-disk); then resync the batches from the extension's log. |
| `Gave up spilling batch … (seqId …) for cluster …: the write to the spill failed: …; to resync, send …` | Free space on the spill directory's disk, or fix the cause, and resync with the body the line names. |
| `The spill of cluster … cannot be read (…); its … unread batches are lost, and the cluster needs a new clone` | Clone the other cluster's database for that cluster again, then [purge](operations.md#purge-the-queue-of-a-cluster-that-will-not-return) its queue or put Switchyard to sleep; check the spill directory's disk. |
| `The key file of cluster … cannot be read (…); its … parked keys are lost, and the cluster needs a resync from the Keycloak log` | Resync the users and sessions that cluster changed while it was behind its spill, see [While a cluster is behind its spill](operations.md#while-a-cluster-is-behind-its-spill). |
| `The resync of parked keys of cluster … failed with …, retrying in … ms` | Check that the cluster is up and that it runs the same Switchyard release; the proxy retries. |
| `Gave up resyncing parked keys of cluster … after … with …: realm …; to resync, send …` | Fix the cause, and resync with the body the line names on the cluster the line names. |
| `USER_DELETE forwarded from cluster …, which is behind its spill, and it cannot be undone: batch …, realm …, user …` | Find the workflow or client that deleted the user on that cluster and stop it, see [While a cluster is behind its spill](operations.md#while-a-cluster-is-behind-its-spill). |
| `Shutdown discards the queue of …: … batches in memory, … of them in delivery, and … spilled batches, of … bytes, seqId …, the oldest queued at …, and … parked keys; …` | Clone the database of the other cluster again, or resync the users who changed since the oldest was queued, by their IDs, see [After a proxy restart](operations.md#after-a-proxy-restart). |
| `Deleted … spill files of a previous run from …, with … parked keys among them; …` | As for the shutdown line; the proxy deletes them at each start. |
| `The spill directory … has … bytes of free space, below switchyard.queue.max-size of … bytes; …` | Give the spill directory a larger volume, see [Memory and disk](operations.md#memory-and-disk). |
| `The proxy cannot use the spill directory …: …; the proxy refuses to start, …` | Give the proxy a directory it can write, or set `switchyard.queue.spill-directory` to an empty value to turn the spill off. |
| `The proxy shuts down while the clusters record; …` | Start the proxy again soon; resync what the clusters log as failed dispatches meanwhile. |
| `The state file … says that a cluster records; this is expected only after a restart of the single proxy instance, …` | None after a restart of the only proxy; otherwise stop the other proxy instance, which must not run while Switchyard records. |
| `The nodes of cluster … report the capture state …, but the state file of the proxy says …; …` | Check that no other proxy instance runs on the same clusters; the proxy pushes its own state. |
| `Cutover by … refused: … -> …: …; the previous mode stays`, `Capture change by … refused: … -> …: …; the previous state stays` or `Timeline clearing by … refused: …; the timeline stays` | Make the state directory writable and request the change again. |
| `Cutover by … refused: …`, `Capture change by … refused: …`, `Route change by … refused: …` or `Purge by … refused: …` | Do what the reason names, and request the change again. |
| `Batch from … refused: the extension of … runs Switchyard "…", the proxy …` | Run the same Switchyard release on every node as in the proxy, then resync the batch from the extension's log; the proxy logs this at most once per cluster and minute. |
| `Refused a write with … by the rule "…": … refused since the last line, reference …, caller={"azp":…,"sid":…,"verified":false}` | None for a refused edit that you expect; the proxy logs it at `INFO` at most once per rule and minute, with the [reference](#refused-writes) that the caller sees, and the `caller` is the unverified `azp` and `sid` of the request's bearer token, omitted when there is none. |
| `Refused an unknown write "…": … refused since the last line, reference …, caller={…}` | Add an open or frozen rule for the endpoint to the rules file; the proxy logs it at most once per key and minute. |
| `Refused … "…", reference …, caller={…}` | None; at `DEBUG`, one line per refused write with its method and path, to find the request that a caller quotes a reference for. |
| `Forwarded an unknown write "…" while Switchyard sleeps: … since the last line, caller={…}; add a rule for it to the rules file before waking Switchyard` | Add an open or frozen rule for the endpoint; the proxy logs it at most once per key and minute, and only when the cluster did not answer `404` or `405`. |
| `The proxy counts unknown writes of at most 1000 keys; the writes of further keys are counted under "other"` | Add rules for the unknown writes that the proxy warned about, and restart the proxy to count them anew. |
| `Rules file … reloaded by …, SHA-256 …: added [...], removed [...], changed [...]` | None; this records the rules, by name, that your reload added, removed and changed. |
| `Rules reload by … refused: …; the previous rules stay` or `Rules reload by … refused: switchyard.rules-file is not set` | Fix the rules file the reason names, or set the option, and reload again. |
| `Management request from … failed authentication` | Give the caller the proxy's shared secret; if you do not know the address, find out who calls. The proxy logs this at most once per address and minute. |
| `Cannot write the adopted capture state …, the proxy retries: …` | Make the state directory writable. |
| `Cannot record the delivery result of seqId …` | Report it; the proxy delivers the batch again. |
| `Batch … for … was answered before it was applied while the nodes switch between the routes, so a newer direct send can arrive before it; resync its users and sessions with this body: …` | Resync the users and sessions of the body on the cluster the line names, see [Failed dispatches and resync](operations.md#failed-dispatches-and-resync). |
| `Forced cutover by … to … with … pending batches; …, so to resync, send …` | Resync the users and sessions of the body, see [Force a cutover](operations.md#force-a-cutover). |
| `Cutover by …: … -> …` (a request that starts a switch adds `, the drain ends at …`), `Capture change by …: … -> …`, `Route change by …: … -> …`, `Timeline cleared by …: … entries, … dropped` or `Purge by …: target …, … batches dropped, seqId range …, … parked keys dropped, … failed batches cleared` or `Clearing of failed batches by …: target …, … failed batches cleared` | None; this records a change you requested and the address that asked for it. |
| `The nodes switch to the direct route: …`, `The nodes send directly`, `The nodes switch to the proxy route: …` or `The nodes send through the proxy` | None; at `INFO`, the steps of a switch between the routes, which deliver each batch before the proxy answers until the nodes report the new route. |
| `The proxy refuses to start with unknown options: …` | Fix each option to the name the message suggests, or replace a removed option as the message says, and start the proxy again. |
| An `ERROR` at startup about the state file | Make the state directory writable, or repair or remove an unreadable state file, and start the proxy again. |
