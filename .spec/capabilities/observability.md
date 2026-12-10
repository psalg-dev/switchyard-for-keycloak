# Observability

Status: living; second pilot of the living specs (`D-278`).

This is the current contract of what operators can measure and trace in Switchyard: the metrics of the extension and the proxy, their dashboard and example alerts, and the traces of a batch.
It collects the requirements of [004](../specs/004-operating/spec.md) (tracing), [011](../specs/011-metrics/spec.md) (metrics), [018](../specs/018-queue-spill/spec.md) (the spill's metrics and trace) [019](../specs/019-queue-complexity/spec.md) (the hold's span) and [026](../specs/026-durable-replication/spec.md) (the outbox's metrics and trace, and the direct sends), as they hold now.
The 011 spec is frozen history; the other three keep requirements of other capabilities and stay as they are, with a note that names what moved.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-TRC-8`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Operators measure how much Switchyard sends and how far each target lags behind, on the metrics endpoints they already scrape, so they can size the queue before they wake Switchyard and see during an upgrade whether replication keeps up (`D-125`, `D-209`).
They follow one batch from the change on one cluster to its apply on the other in a trace, with the proxy's hold of a request next to it.
While nothing is switched on, none of this costs measurable time.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who sizes the queue before the first wake, and the [on-call SRE](../personas.md#on-call-sre), who watches an upgrade.

## Scope

In scope: Micrometer metrics of the extension on Keycloak's metrics endpoint and of the proxy on its management interface, their names and tags, the dashboard and the example alerts, the spans of the extension and the proxy, and the operations guide's section on them.

Out of scope:

- The counters on the status page and in the status JSON, which need no metrics stack ([009](../specs/009-hardening/spec.md)).
- Prometheus and dashboards in the Compose and Kubernetes examples, which show mainly the TLS setup.
- The log lines, which belong to the proxy's and the extension's behaviour (`R-LOG-*`).

## Requirements

### Names and tags

- **R-MET-1** THE extension and the proxy SHALL name their metrics as Keycloak names its own, as Micrometer meters with the prefix `switchyard.`, which Prometheus shows as `switchyard_`, such as `switchyard_capture_items_total`.
- **R-MET-2** THE metrics SHALL carry only tags with a small, fixed set of values, such as the target cluster, the item type, the capture state, the outcome and whether a switch drains, and no tag for the realm; a tag value that names a value of Switchyard keeps its spelling, such as `GREEN`, `RECORDING` or `USER_UPSERT`, and other values are lower case.
  Why: a realm tag waits until someone shows the need, as a deployment can have many realms and each would multiply the series of every metric.

### Extension

- **R-MET-3** THE extension SHALL count the items each node sends, per type and capture state, such as `switchyard_capture_items_total{type="USER_UPSERT",state="RECORDING"}`; WHILE asleep, it SHALL count the items it would send without reading snapshots or encrypting, with the merge of a transaction's items by user, session and key, so it counts what recording would send (`D-125`).
  Why: while asleep, each capture hook knows its item type before it reads anything, and the merge needs only the keys.
  The sizes are known only while recording, since they need the snapshot and its JSON; the operations guide turns the counts into bytes with its sizes per type.
  While asleep, the capture context records only keys and counts at the commit, enlisted in the transaction as while recording (`D-216`): the commit is the one point that knows the items are final, and the recording's maps keep one merge for both states.
  Rejected: counting at each entry point, which counts an item the merge would fold twice; reading snapshots while asleep, which costs every write for months between upgrades.
- **R-MET-4** WHILE recording, THE extension SHALL measure the JSON size of the batches it sends as a sum and a count, such as `switchyard_capture_batch_bytes_sum` and `_count`, without buckets (`D-125`); the `_max` series that Micrometer adds stays unused.
  Why: the queue's size is the sum of the batches, and the sum's rate gives the bytes per second that sizing needs; one large batch does not change the sizing, so a maximum tells nothing.
- **R-MET-5** THE extension SHALL measure how long each send to the proxy takes, as a histogram with six fixed buckets around the default dispatch timeout, `300ms`: 25, 50, 100, 200, 300 and 1,000 milliseconds, which are not configurable and do not follow the option.
  Why: the buckets show how close the sends come to the timeout, which caps them, and whether a raised timeout would help; Micrometer's automatic buckets add about 70 series per histogram.
  A raised timeout still shows in the last bucket and the `+Inf` count; the buckets move with the timeouts only if operators show the need.
- **R-MET-6** WHEN a send does not succeed, THE extension SHALL count it in one counter with the tag `outcome` of `timeout`, `failed` or `rejected`, which is the failure counter of `R-SPI-12` and the number that its `DEBUG` line shows.
- **R-MET-7** THE extension SHALL measure the wait for the race guard's lock (`CA-12`) as a sum and a count without buckets; the `_max` series that Micrometer adds stays unused.
  Why: the mean wait shows whether the lock adds to the delay, the timeout caps the wait, and a second histogram would add series for a question the send time's buckets already answer.
- **R-MET-8** THE extension SHALL count the batches it applies in one counter with the tag `outcome` of `applied` or `rejected`, next to the existing `switchyard_apply_skipped_events_total`.
- **R-MET-19** WHEN Keycloak's metrics are off, THE extension SHALL work as before and take no measurable time for its metrics; WHILE they are on, it SHALL create its meters once for the fixed sets of their tags, so the capture hooks look up nothing by name.
  Why: the extension's meters live in one holder created once at start, a no-op when Keycloak has no registry, with fields per tag value (`D-215`); the capture code reaches it as it reaches the capture state.
  Rejected: `Metrics.counter(name, tags)` at each event, which looks up the meter on every call; checking the registry on every event.
  Revisit: when Keycloak gives providers a registry of their own.
- **R-SPI-12** (restated, 011 and 026) IF the dispatch fails, times out or is rejected, THEN THE SPI SHALL let the end-user request complete normally and count it in the counter of `R-MET-6` (`C-5`); it SHALL write outbox entries for it (`R-SPI-72`), and log one `WARN` line with batch ID, realm and item identifiers (no credential material) and the resync body only on Keycloak 26.6 or when the outbox entry cannot be written (`R-SPI-84`).
  The requirement belongs to the capture capability; this line records its link to the metric.
- **R-MET-27** THE extension SHALL publish the number of pending entries and dead letters of its cluster and the age of the oldest, read from the database and labelled as cluster-wide so that the nodes' values are not summed, and counters of entries written, sent, dead-lettered and removed by an administrator.
- **R-MET-29** THE extension SHALL report the age of the oldest pending outbox entry of its cluster as a cluster-wide gauge, separately from the age of the oldest entry of either status (`R-MET-27`).
  THE gauge SHALL be zero when there is no pending entry, before the first count and on Keycloak 26.6.
- **R-MET-32** THE extension SHALL expose the direct batch send attempts of `R-SPI-95` as per-node counters with origin and outcome tags.
  THE Grafana dashboard SHALL show their rates per source cluster, summing the rates across nodes, and SHALL distinguish acknowledgements, refusals, timeouts and other failures.

### Proxy

- **R-MET-9** THE proxy SHALL expose its metrics at `/q/metrics` on its management port, `9000` by default, next to the status page and the health endpoints, without the shared secret, and with the proxy's TLS settings for the port.
  Why: as the status page (`D-84`) and the health endpoints (`R-PRX-49`), the port stays on the internal network, the metrics hold no secret (`R-MET-20`), and Prometheus sends no bearer token; Prometheus trusts the port's certificate as it trusts Keycloak's.
- **R-MET-10** THE proxy SHALL report per target, for the whole queue, the number of pending batches, their JSON size in bytes as the queue counts it against its limit, the age of the oldest one and the target's limit in force (`R-DLV-10`); and SHALL count the batches it receives in one counter with the tag `outcome` of `accepted`, `rejected`, because the queue is full, or `parked`, for a batch whose items it parked or dropped all (`R-PRX-84`), so the batches received still add up, its delivery attempts in one counter with the tag `outcome` of `delivered`, `retried` or `failed`, where a batch given up after the maximum retry time (`R-DLV-5`) counts as `failed`, and the items it drops because a logout overtook them.
  (As restated by 018; the original 011 text had the limit `switchyard.queue.max-size` and no `parked` outcome.)
  Why: the size and the limit are both in bytes, so a dashboard draws the queued bytes against the limit, as gauges that need no state beyond the queue's own count; they cover the whole queue, so the spill (`R-MET-23`) adds only the metrics of the file.
  One counter with an outcome tag serves the log and the metric (`R-MET-6`, `R-MET-8`, `R-MET-10`, `R-MET-13`).
  The proxy's gauges read the state the proxy keeps for the status JSON, and new counters cover only what has no count yet (`D-218`), so the status page and the metrics cannot disagree and the store's seam (`C-12`) gains no Micrometer type.
  Rejected: counters inside the store, which every store would need to implement.
- **R-MET-11** THE proxy SHALL measure per target the replication lag, the time from accepting a batch to its apply at the target, with a tag whether a switch drains, only for batches that found no batch of that target waiting for delivery when the proxy accepted them; a batch waits when `R-PRX-92` says so, which is when one can be claimed now or is in backoff, and a batch behind one in delivery for the same user or session (`D-25`) does not count as waiting (`D-263`).
  THE proxy SHALL report it as a histogram with six fixed buckets around the default forward timeout, `200ms`: 25, 50, 100, 200, 500 and 1,000 milliseconds, which are not configurable and do not follow the option.
  Why: with no queue, the lag shows how fresh the other cluster is, the main signal once the proxy answers the extension when a batch is queued (`D-67`); while a switch drains, the proxy applies before it answers, so the lag adds to Keycloak's requests and the forward timeout caps it.
  A batch behind a backlog measures only the backlog, which the queued batches and the age of the oldest one already show, and would push the percentiles to hours.
  It is a histogram, as an alert asks how many batches took longer than a threshold, and percentiles need buckets; fixed buckets act as objectives that alerts can name.
  It starts when the proxy accepts the batch, not at the source's commit, so it needs no timestamp of the source and does not depend on the clocks agreeing.
  The store marks a batch fresh when it accepts it and the batch carries the mark and the time of acceptance to the deliverer, which records the lag (`D-217`), as only the store knows at that moment which batches wait, under the lock it holds already.
  Rejected: a lag from the source's commit; a lag for every batch; asking the store at delivery, when the waiting batches have changed.
  Revisit: when a persistent store (018) is used, whether the mark survives a restart.
  The check "a batch waits" is O(1), as the ready set holds a batch or a batch is in backoff (`D-263`); the earlier definition also counted a batch held back through another key, which the lag's purpose does not need.
- **R-MET-12** THE proxy SHALL count per target the seconds that delivery slots are in use, summed over all slots and added when a delivery ends, such as `switchyard_delivery_slot_seconds_total{target="GREEN"}`, and report the configured concurrency, `switchyard.delivery.concurrency`, as a gauge.
  Why: its rate is the average number of deliveries in flight, and delivery is saturated when it reaches the concurrency, 8 by default; a scrape every 15 or 30 seconds would sample a gauge of the deliveries in flight and miss the short peaks.
  The forward timeout bounds a delivery, so a scrape sees the time in use with at most a short delay; the wait for a free slot is not exposed, as the queued batches and the age of the oldest one already show it.
- **R-MET-13** THE proxy SHALL count the requests it holds per target in one counter with the tag `outcome` of `released` or `timeout` (`R-PRX-19`).
- **R-MET-14** THE proxy SHALL report its mode, the desired capture state, and each cluster's readiness and capture state as gauges that are `1` for the current value of the tag `state` and `0` for the others.
  Why: the gauges let an alert tell an expected state from an unexpected one; there is no alert on the mode differing from the expected one, as the proxy cannot know what the operator expects.
- **R-MET-15** WHEN the proxy refuses a write during the freeze ([015](../specs/015-security-gaps/spec.md)), it SHALL count it in one counter tagged with the name of the rule that refused it, or the key of an unknown write (`R-LOG-4`).
- **R-MET-16** WHEN the proxy forwards an unknown write while Switchyard sleeps (`R-PRX-57`), it SHALL count it tagged with its key, within the bound of the status JSON, 1,000 keys and `other` (`R-LOG-4`); the counters of `R-MET-15` and `R-MET-16` SHALL have no tag for the status code or the reference.
  Why: the freeze's counters carry the rule or the key, which determines the status code and the reference, so these would add series and no information; a caller's reference leads to its rule or key in the log line of that run (`R-LOG-8`), and the reference changes at each start (`D-207`, withdrawn).
  A key names its method and provider segment with placeholders, never a realm, and the bound keeps writes to made-up paths from adding series without limit.
- **R-MET-17** THE proxy SHALL expose the JVM's metrics, such as heap, garbage collection, threads and uptime, and SHALL NOT expose metrics per HTTP path of the public traffic, unless their path tag is bounded to a fixed set.
  Why: the JVM's metrics come with Quarkus' Micrometer extension at no cost, so operators check the heap against the queue's maximum per target, and an alert on the uptime tells that a restart lost the queue (`L-4`) without a metric of its own; its HTTP server metrics would tag every distinct path, which carries realm names and IDs, and multiply the series as a realm tag would.
- **R-MET-18** THE extension and the proxy SHALL each report a gauge `switchyard_build_info` of value `1` with the tag `version`.
  Why: it shows which version each node and the proxy run, such as an extension that differs between the nodes of one cluster during a rolling restart.
- **R-MET-20** THE proxy's metrics SHALL contain no secret, no token, no user or session ID and no path of a request (`R-LOG-6`).

### The spill's metrics

- **R-MET-23** THE proxy SHALL report per target as gauges the JSON bytes of the batches in memory, the disk the segments take and the bytes in them not yet read back, and `switchyard.queue.memory-size` as the limit of the memory, time each write to a spill file as a sum, a count and a maximum, and count the batches it loses to an unreadable record (`R-PRX-80`), besides the metrics above, which already count the whole queue, memory and segments.
  Why so few: the bytes in memory against their limit size the heap, which the queue's bytes, memory and disk together, do not show; a disk above zero says that the target spills; the write time shows a slow disk before the batches waiting for the writer reach their bound (`R-PRX-86`); the disk against the unread bytes shows how far the reader lags; a failed write counts as a failed batch in `R-MET-10`'s counter, with its `WARN` line (`R-PRX-79`); and the lost batches are the one count that the status shows and an alert needs.
- **R-MET-24** THE proxy SHALL count the items of a cluster behind its spill in one counter with the tags of the source cluster, the item type and the `action` of `parked`, `dropped`, `forwarded` or `echoed`; SHALL report per source cluster the parked keys as a gauge; and SHALL count the resyncs it asks for with the `outcome` of `accepted`, `retried` or `failed`, and the keys it loses (`R-PRX-85`).

### Dashboard and alerts

- **R-MET-21** THE distribution SHALL ship one combined dashboard for the extension, the proxy and the effect on Keycloak's requests, as Grafana JSON in a folder of its own, with the data source and the target as variables.
  Its top row SHALL show the mode, each cluster's readiness, the age of the oldest queued batch and the queued bytes against the queue's limit; the rows below SHALL show the extension's capture and sends, the proxy's delivery and replication lag, and the freeze.
  It SHALL show Keycloak's request latency of the login and token endpoints as a heatmap with the mode next to it (`R-PRX-12`), which needs Keycloak's `--http-metrics-histograms-enabled=true`, and the panel SHALL say so where the histogram is missing.
  Why: an upgrade is one story across the extension, the proxy and the requests, and a single dashboard needs no switching during it.
  Grafana's format, as Keycloak's documentation ships its dashboards as Grafana JSON, so operators add Switchyard's next to Keycloak's, and Perses imports them with `percli migrate`, while Grafana cannot show a Perses dashboard.
  JSON files and not dashboards as code with an SDK: a few dashboards need no build step, and the sandbox and the tests read the same files.
  It assumes one proxy, so the mode and the queue need no selector for a proxy; a selector waits until a deployment runs more than one.
- **R-MET-22** THE distribution SHALL ship example alerts as a Prometheus rules file, with thresholds as starting points that the operator tunes:
  - page: the oldest queued batch older than 60 seconds for 5 minutes; the queued bytes above 80% of the queue's limit for 5 minutes; any rejected batch; failed deliveries; any batch lost to an unreadable line (`R-MET-26`);
  - warn: more than 1% of the extension's sends timing out for 10 minutes; rejected applies; the mode draining for 15 minutes; delivery slots saturated, with a queue that grows, for 10 minutes; a cluster not ready while the mode needs it;
  - info: a restart of the proxy, from the JVM's uptime, which loses the queue (`L-4`); more than one version within a cluster for 30 minutes; refused writes during the freeze, per rule.
  Why: the sandbox loads the rules file and exercises its alerts, so the operator copies alerts that run; the thresholds are first guesses that operators' feedback refines (`R-DOC-47`).
- **R-MET-25** THE dashboard of `R-MET-21` SHALL show, for the selected target, the bytes in memory against their limit, the spill's disk against its unread bytes, the mean and maximum write time, an estimate of the time until the spill is read back, from the unread bytes and the rate at which they fall, the lost batches, the items of a cluster behind its spill by type and action, the parked keys and the resyncs by outcome, and its top row SHALL show whether the target spills; the test of `R-TST-5` covers the new queries as the others.
  Why the estimate: the on-call SRE sees when a cutover can start.
- **R-MET-26** THE rules file of `R-MET-22` SHALL page on a lost batch, on a failed resync and on a lost key, and warn on items of a cluster behind its spill, which point to a workflow or a client calling that cluster directly, and on a forwarded `USER_DELETE` among them, and warn when the maximum write time shows a disk that stalls; the alert on a queue near its limit already covers a target that cannot spill, as its limit in force is `switchyard.queue.memory-size` (`R-MET-10`).
  The limit in force is `switchyard.queue.max-size` for the unserved cluster while the spill is on; and `switchyard.queue.memory-size` for the serving cluster, for both targets while draining, as neither spills then, and for both when the spill is off (`R-PRX-75`).
  Why: a bound of `switchyard.queue.max-size` in memory would let the default `2G` reach the heap; the serving cluster's queue rejects batches at the former `64M`, as it does today.
- **R-MET-28** THE Grafana dashboard SHALL show the pending outbox entries and dead letters for each cluster, separately, using the maximum of the cluster-wide gauges reported by its nodes, not their sum.
  IF no gauge is available for a cluster, THEN THE dashboard SHALL show no data rather than zero.
  THE dashboard SHALL explain that the maximum can lag changes and that a zero also appears before a node's first count and on Keycloak 26.6, which has no outbox.
  Why: nodes count the same outbox at different times, and a maximum does not hide a reported dead letter in a fractional average (user input).
- **R-MET-30** THE Grafana dashboard SHALL show for each cluster the age of its oldest outbox entry, pending or dead letter, and the rates of entries written, sent, dead-lettered and removed, summing the per-node counter rates for each cluster.
  THE dashboard SHALL use the maximum of the cluster-wide age gauges across nodes and SHALL show no data, not zero, when a gauge or counter is unavailable.
  THE dashboard SHALL identify its proxy queue and proxy replication-lag panels as measurements of replication through the proxy, not of the direct route.
- **R-MET-31** THE example alert rules SHALL warn when a cluster's oldest pending outbox entry is older than 60 seconds for 5 minutes, and SHALL alert when a cluster has a dead letter.
  THE rules SHALL use the maximum of each cluster-wide gauge across its nodes, and SHALL NOT turn a missing gauge into zero.
  The thresholds are starting points for the operator to tune, as for the other example alerts (`R-MET-22`).

### Tracing

- **R-TRC-1** WHILE Keycloak's tracing is enabled on a node, THE SPI SHALL record a span for the capture and dispatch of each batch, as a child of the span of the Keycloak request that committed the change, and send its context in the W3C `traceparent` header with the ingestion request.
- **R-TRC-2** WHILE the proxy's tracing is enabled, THE PROXY SHALL record a span for the ingestion of each batch as a child of the received context, keep the context with the queued batch, record a span for each delivery attempt as a child of it, and send the delivery's context in `traceparent` to the apply endpoint.
- **R-TRC-3** WHILE Keycloak's tracing is enabled on a node, THE SPI SHALL record a span for the apply of each batch as a child of the received context.
- **R-TRC-4** THE SYSTEM SHALL give these spans the batch ID, the `seqId` where known, the realm, the source and target cluster, the source version, the item types with their counts, whether the batch was guarded, and the outcome, and no user ID, session ID, single-use key or credential material.
- **R-TRC-5** (replaced by `R-TRC-8`) WHILE the proxy's tracing is enabled, WHEN the proxy holds a public request (`R-PRX-19`), THE PROXY SHALL record the hold in the request's span with its duration and outcome.
- **R-TRC-6** WHILE tracing is disabled, THE SYSTEM SHALL record no spans and send no `traceparent` it did not receive.
- **R-TRC-7** WHILE the proxy's tracing is enabled, WHEN the proxy spills a batch, THE proxy SHALL keep the batch's trace context, its `traceparent` and `tracestate`, in the batch's record, and record each delivery attempt of the batch read back as a child of it, as it does for a batch in memory (`R-TRC-2`).
  Why: a batch read back from the spill is delivered as a child of its ingest span, from the context its record keeps inside the encrypted part, so its trace reads as that of a batch in memory, from the change on one cluster to its apply on the other, even if it lasts hours (`D-232`).
  Rejected: a link from a trace of its own, which splits the path in two; the root context, which lost it.
- **R-TRC-8** WHILE the proxy's tracing is enabled, WHEN the proxy holds a public request, THE proxy SHALL record the hold as a child span `switchyard hold` of the request's server span, from the start of the hold to its release, with the target, the number of ordering keys and the outcome `released`, `timeout` or `overflow` as attributes, so a trace shows where a request waited and how the wait ended.
  A hold that ends in `timeout` or `overflow` SHALL set the span's status to `ERROR` with the outcome as its description, while the request goes on to the cluster; OpenTelemetry knows no warning status, and only `ERROR` makes the trace stand out in a search (user input).
- **R-TRC-9** WHEN the extension writes an outbox entry, THE entry SHALL record the trace context of the request, and THE outbox relay's send span SHALL link to the traces of the entries it sends, up to a cap.
  Why: a change that reaches the other cluster late stays connected to the request that caused it.

### Around the metrics: sandbox, tests and documentation

- **R-SBX-24** THE sandbox SHALL run Prometheus, from `quay.io/prometheus/prometheus`, scraping Keycloak's nodes and the proxy and loading the rules file of `R-MET-22`, and Grafana, from `mirror.gcr.io/grafana/grafana`, which loads the distribution's dashboards by provisioning (`D-137`), each on a fixed host port that the sandbox prints with its URL next to the other components', `8089` for Prometheus and `8090` for Grafana with the default public URL; the nodes of the sandbox and of the end-to-end tests SHALL start with `--http-metrics-histograms-enabled=true`.
  Prometheus scrapes `kc-blue:9000/metrics`, `kc-green:9000/metrics` and `switchyard-proxy:9000/q/metrics` (`A-75`); the extra nodes of the tests, `kc-blue-2` and `kc-green-2`, are not scraped.
- **R-SBX-25** THE sandbox's test without interaction (`R-SBX-9`) SHALL smoke-test Prometheus and Grafana only: both answer as ready, and Grafana lists the distribution's dashboards; the end-to-end tests SHALL NOT start them, though they share the sandbox's environment (`R-SBX-1`).
  Why: Prometheus and Grafana serve operators exploring Switchyard, not its correctness, unlike Jaeger, which the tests start as well; an integration test of panels and scrapes would cost CI time for little.
- **R-TST-5** THE tests SHALL check that every query of the dashboards and every expression of the rules file names only metrics that the extension or the proxy exposes, or one of the few of Keycloak and the JVM that a list in the test names.
- **R-TST-6** THE tests SHALL check that the reference's list of metrics (`R-DOC-46`) and the metrics that the extension and the proxy expose match.
  Why for both: they run in one end-to-end class on the shared environment, against a scrape, as only a running Keycloak shows what its registry exports under Switchyard's names (`D-220`).
  Rejected: unit tests of the names in each module, which would not show Keycloak's or Quarkus' naming; starting Prometheus in the tests.
- **R-DOC-45** THE operations guide SHALL say in one or two sentences, with a query, how to sum the nodes of a cluster, as each node's metrics endpoint reports only its own.
- **R-DOC-46** THE reference SHALL list every metric of the extension and the proxy with its type, unit, tags and meaning.
- **R-DOC-47** THE feedback page SHALL ask operators which variables, panels and alert thresholds they would change after an upgrade.
- **R-DOC-48** THE operations guide SHALL say how to turn the metrics on in Keycloak (`--metrics-enabled=true`, and `--http-metrics-histograms-enabled=true` for the dashboard's latency) and in the proxy, which interface and port serve them, and show a Prometheus scrape configuration for the nodes of both clusters and the proxy, the one the sandbox uses.
- **R-DOC-49** THE operations guide SHALL say how to derive the queue limit from the capture metrics before the first wake, with its sizes per item type, and say what each alert of the rules file means and what to do, quoting the file instead of keeping a second copy.
- **R-DOC-50** THE threat model SHALL say that the metrics give the alert threshold for a flooded queue that its residual lacks today.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-76` The SPI traces through Keycloak's `TracingProvider` and the OpenTelemetry API Keycloak ships: a `switchyard dispatch` span under the request's span, with its context injected into the ingestion request, and a `switchyard apply` span under the span Keycloak continued from the delivery.
  Why: Keycloak's options and sampler then apply, and the SPI needs no tracing option.
  Rejected: the OpenTelemetry SDK in the SPI.
  Revisit: if Keycloak changes `TracingProvider`.
- `D-79` The proxy traces with `quarkus-opentelemetry`, off by default with `quarkus.otel.sdk.disabled=true`, configured with Quarkus's own `quarkus.otel.*` properties: an ingest span under the received `traceparent`, the context kept with the queued batch, a deliver span per attempt that injects its context, and the hold as a child span (`R-TRC-8`).
  Why: the extension brings exporter, sampler and server spans; `switchyard.*` holds only what Quarkus does not know.
  Rejected: the SDK by hand; `switchyard.tracing.*` options mapped to Quarkus's.
  Revisit: for a polished product version, which wraps the Quarkus properties operators need (future enhancement, not scheduled), or when Quarkus renames them.
- `D-82` The shared environment and the sandbox run Jaeger, Keycloak images are built with `--tracing-enabled=true` and a span queue of 16,384 instead of 2,048, and the proxy traces; `TracingIT` reads one login's trace from Jaeger's query API.
  Why: the default build checks tracing, and the sandbox shows the latency Switchyard adds; a burst of tests filled the default queue, and Keycloak dropped the spans of `TracingIT`'s login.
  Rejected: `TracingIT` with its own environment in the `extended` profile.
  Revisit: if Jaeger slows the environment's start noticeably.
- `D-219` The dashboard, the rules file and the sandbox's Prometheus and Grafana configuration live in `examples/metrics/`, which the ZIP carries.
  Why: the sandbox, the tests and the ZIP read the same files, and operators find them next to the other examples.
  Rejected: resources in a module's JAR, which the sandbox would have to extract; a top-level folder of its own, which needs another rule in the staging of the ZIP.

## Assumptions

- **A-37** Keycloak's `TracingProvider` (`server-spi-private`) gives the SPI the span of the current request when tracing is enabled, and a no-op span otherwise, in 26.6.4 and 26.8.2, with the same methods in 26.7.5; the SPI's `Tracing` reads it per Keycloak session (`D-76`).
- **A-74** Keycloak's `http_server_requests_seconds` histogram and its `uri` tag are the same across the supported minors, and the tag usually has no realm ID.
- **A-75** The sandbox's Keycloak nodes start with `--metrics-enabled=true` and expose the management port `9000` on the network of the environment, with the aliases `kc-blue` and `kc-green`, as does the proxy with `switchyard-proxy`, all over plain HTTP; `--http-metrics-histograms-enabled` is a start option, not a build option.

## Verification

| Requirements | Verified by |
|---|---|
| `R-MET-1`, `R-MET-2`, `R-MET-18`, `R-TST-6` | `MetricsIT` (names, types, tags) |
| `R-MET-3`, `R-MET-4`, `R-MET-5`, `R-MET-6`, `R-SPI-12` | `SwitchyardMetricsTest`, `CaptureContextTest` (per type, merge, asleep), `DispatcherTest` (outcomes), `ApplyIT` (counts on a node's scrape) |
| `R-MET-7` | `GuardTest` or `RaceGuardIT`, whichever holds the lock already |
| `R-MET-8` | `ApplyIT` |
| `R-MET-9`, `R-MET-17`, `R-MET-20` | `ManagementMetricsTest` (proxy, Quarkus test: path on the management port, no secret, no HTTP metrics), `MetricsIT` |
| `R-MET-10`, `R-MET-11`, `R-MET-12` | `InMemoryEventStoreTest` (fresh mark), `DelivererTest`, `QueueMetricsTest` |
| `R-MET-13`, `R-MET-14`, `R-MET-15`, `R-MET-16` | `StateMetricsTest`, `IngestionMetricsTest`, `RequestHoldTest`, `WriteGateTest` |
| `R-MET-19` | `SwitchyardMetricsTest` (no-op without a registry) |
| `R-MET-21`, `R-MET-22`, `R-TST-5` | `MetricsIT`, review in the sandbox |
| `R-SBX-24`, `R-SBX-25` | `SandboxIT` |
| `R-DOC-45` … `R-DOC-50` | review, markdownlint, lychee, `CheckIds` |
| `R-TRC-1` … `R-TRC-6` | `TracingIT` (a login's trace from Jaeger) |
| `R-MET-23` … `R-MET-26`, `R-TRC-7`, `R-TRC-8` | see the verification of [018](../specs/018-queue-spill/plan.md) and [019](../specs/019-queue-complexity/plan.md) |
| `R-MET-27`, `R-MET-29` | `SwitchyardMetricsTest`, `JpaOutboxTest`, `MetricsIT` |
| `R-MET-28`, `R-MET-30` … `R-MET-32` | `MetricsIT`, the Prometheus rule and query fixtures |
| `R-TRC-9` | `OutboxIT` |

## History

- [004](../specs/004-operating/spec.md) added the tracing (`R-TRC-1` to `R-TRC-6`), with `D-76`, `D-79` and `D-82`.
- [011](../specs/011-metrics/spec.md), [plan](../specs/011-metrics/plan.md) and [tasks](../specs/011-metrics/tasks.md) added the metrics, the dashboard and the alerts (`R-MET-1` to `R-MET-22`), with `D-125`, `D-209` and `D-215` to `D-220`; the 011 spec is frozen.
- [018](../specs/018-queue-spill/spec.md) added the spill's metrics, panels and alerts (`R-MET-23` to `R-MET-26`) and the spill's trace (`R-TRC-7`, `D-232`), and restated `R-MET-10`.
- [019](../specs/019-queue-complexity/spec.md) replaced the hold's attributes with the hold's span (`R-TRC-8`, replacing `R-TRC-5`) and restated `R-MET-11` (`D-263`).
- [026](../specs/026-durable-replication/spec.md) added the outbox's metrics, dashboard row and alerts, the direct sends' counters and the outbox's span links (`R-MET-27` to `R-MET-32`, `R-TRC-9`), and restated `R-SPI-12`.
