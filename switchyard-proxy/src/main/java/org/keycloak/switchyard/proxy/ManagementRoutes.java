// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.configuration.DurationConverter;
import io.quarkus.vertx.http.ManagementInterface;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.freeze.WriteGate;
import org.keycloak.switchyard.proxy.freeze.WriteStats;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.Ingestion;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.ingestion.RouteCheck;
import org.keycloak.switchyard.proxy.ingestion.RouteHandover;
import org.keycloak.switchyard.proxy.queue.ParkedKeyResync;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.CutoverCheck;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.routing.RequestHold;
import org.keycloak.switchyard.proxy.routing.Routing;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/** Registers the routes under {@code /q/switchyard/} on the management interface only (C-11). */
@ApplicationScoped
public class ManagementRoutes {

    private static final long ENTRY_POLL_MILLIS = 50;
    private static final Logger LOG = Logger.getLogger(ManagementRoutes.class);
    private static final long MAX_BODY_BYTES = 16L * 1024 * 1024;
    private static final long MAX_PURGE_BODY_BYTES = 1024;
    private static final long MAX_NODE_REPORT_BYTES = 64L * 1024;
    private static final String RECEIVE_STARTED = "switchyard.receiveStarted";
    private static final String HOMEPAGE = "https://github.com/ahus1/switchyard-for-keycloak";
    private static final String LOGO_PATH = "/switchyard.svg";
    private static final String FAVICON_PATH = "/favicon.svg";
    private static final Buffer LOGO = readImage("switchyard.svg");
    private static final Buffer FAVICON = readImage("switchyard-favicon.svg");

    @Inject
    BearerAuth auth;

    @Inject
    Ingestion ingestion;

    @Inject
    Tracing tracing;

    @Inject
    ObjectMapper mapper;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    CaptureMonitor captures;

    @Inject
    RequestHold hold;

    @Inject
    NodeReports nodeReports;

    @Inject
    ClusterVersions versions;

    @Inject
    SwitchyardConfig config;

    @Inject
    Preflight preflight;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    Vertx vertx;

    @Inject
    OperatorRules operatorRules;

    @Inject
    WriteStats writeStats;

    @Inject
    WriteGate writeGate;

    @Inject
    ParkedKeyResync parkedKeyResync;

    private final RateLimitedLog authFailures = new RateLimitedLog(LOG);
    private final RateLimitedLog versionRefusals = new RateLimitedLog(LOG);

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    void register(@Observes ManagementInterface management) {
        var router = management.router();
        router.route("/q/switchyard/*").handler(this::authenticate);
        router.post("/q/switchyard/events")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_BODY_BYTES))
                .handler(this::ingest);
        router.post("/q/switchyard/nodes").order(-1).handler(ctx -> {
            ctx.put(RECEIVE_STARTED, System.nanoTime());
            ctx.next();
        });
        router.post("/q/switchyard/nodes")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_NODE_REPORT_BYTES))
                .handler(this::nodeReport);
        router.get("/q/switchyard/status").handler(this::status);
        router.get("/").handler(this::statusPage);
        router.get(LOGO_PATH).handler(ctx -> image(ctx, LOGO));
        router.get(FAVICON_PATH).handler(ctx -> image(ctx, FAVICON));
        router.post("/q/switchyard/cutover")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::cutover, false);
        router.post("/q/switchyard/capture")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::capture, false);
        router.post("/q/switchyard/route")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::route, false);
        router.post("/q/switchyard/preflight").blockingHandler(this::runPreflight, false);
        router.post("/q/switchyard/timeline/clear").blockingHandler(this::clearTimeline, false);
        router.post("/q/switchyard/rules/reload").blockingHandler(this::reloadRules, false);
        router.post("/q/switchyard/queue/purge")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::purge, false);
        router.post("/q/switchyard/queue/failed/clear")
                .handler(BodyHandler.create(false).setBodyLimit(MAX_PURGE_BODY_BYTES))
                .blockingHandler(this::clearFailed, false);
    }

    private void authenticate(RoutingContext ctx) {
        if (auth.matches(ctx.request().getHeader(HttpHeaders.AUTHORIZATION))) {
            ctx.next();
        } else {
            String caller = caller(ctx);
            authFailures.warn(caller, "Management request from %s failed authentication", caller);
            ctx.response().setStatusCode(401).putHeader("WWW-Authenticate", "Bearer").end();
        }
    }

    private static String caller(RoutingContext ctx) {
        var address = ctx.request().remoteAddress();
        return address == null ? "unknown" : address.hostAddress() != null ? address.hostAddress() : address.host();
    }

    private void nodeReport(RoutingContext ctx) {
        NodeReport report;
        try {
            report = mapper.readValue(ctx.body().buffer().getBytes(), NodeReport.class);
        } catch (IOException | RuntimeException e) {
            reject(ctx, "malformed node report");
            return;
        }
        if (report == null || report.cluster() == null || report.nodeName() == null || report.nodeName().isBlank()
                || report.captureState() == null || report.refreshIntervalMillis() <= 0) {
            reject(ctx, "a node report needs a cluster, a node name, a capture state and a positive refresh interval");
            return;
        }
        if (report.departing()) {
            if (report.directSends() == null || report.directSends().incarnation() == null) {
                reject(ctx, "a departure needs a process incarnation");
                return;
            }
            nodeReports.depart(report);
            ctx.response().setStatusCode(204).end();
            return;
        }
        Long started = ctx.get(RECEIVE_STARTED);
        nodeReports.put(report, started == null ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        ctx.response().setStatusCode(204).end();
    }

    private void ingest(RoutingContext ctx) {
        SwitchyardBatch batch;
        try {
            batch = mapper.readValue(ctx.body().buffer().getBytes(), SwitchyardBatch.class);
        } catch (IOException | RuntimeException e) {
            reject(ctx, "malformed envelope");
            return;
        }
        String problem = validate(batch);
        if (problem != null) {
            reject(ctx, problem);
            return;
        }
        if (batch.userIds() == null) {
            // R-WIRE-1: an absent list means none
            batch = new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), batch.sourceCluster(), batch.sourceVersion(), batch.keyId(),
                    batch.realm(), batch.createdAt(), List.of(), batch.sessionIds(), batch.singleUseKeys(), batch.items(), batch.resync(),
                    batch.unguarded());
        }
        if (Boolean.TRUE.equals(batch.resync())) {
            Mode mode = modes.current().mode();
            if (!mode.name().equals(batch.sourceCluster().name()) && !parkedKeyResync.running(batch.sourceCluster())) {
                refuse(ctx, 409, StatusCode.RESYNC_WRONG_MODE, "a resync batch from " + batch.sourceCluster() + " is accepted only in mode " + batch.sourceCluster() + ", the mode is " + mode,
                        "resync again once the mode is " + batch.sourceCluster() + ", and not while draining; read the status for the mode");
                return;
            }
        }
        versions.record(batch.sourceCluster(), ctx.request()::getHeader);
        String extensionVersion = ctx.request().getHeader(WireHeaders.SWITCHYARD_VERSION);
        if (extensionVersion != null && !extensionVersion.isBlank() && !extensionVersion.equals(proxyVersion)) {
            String reason = "the extension of " + batch.sourceCluster() + " runs Switchyard " + extensionVersion + ", the proxy " + proxyVersion;
            versionRefusals.warn(batch.sourceCluster().name(), "Batch from %s refused: the extension of %s runs Switchyard %s, the proxy %s", batch.sourceCluster(),
                    batch.sourceCluster(), LogValues.quote(extensionVersion, 64), proxyVersion);
            refuse(ctx, 409, StatusCode.VERSION_MISMATCH, reason, "run the Switchyard release of the proxy on every node of " + batch.sourceCluster()
                    + ", then resync from the Keycloak log");
            return;
        }
        ingestion.ingest(batch, ctx.body().length(), tracing.extract(ctx.request()::getHeader)).onSuccess(response -> {
            if (response == null) {
                ctx.response().setStatusCode(204).end();
                return;
            }
            try {
                ctx.response().setStatusCode(202)
                        .putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(mapper.writeValueAsString(response));
            } catch (JsonProcessingException e) {
                ctx.fail(e);
            }
        }).onFailure(e -> {
            if (e instanceof Ingestion.QueueFullException) {
                refuse(ctx, 503, StatusCode.QUEUE_FULL, e.getMessage(), "make the cluster ready or purge its queue, then resync from the Keycloak log");
            } else {
                ctx.fail(e);
            }
        });
    }

    private void status(RoutingContext ctx) {
        var state = modes.current();
        var targets = new EnumMap<ClusterName, StatusResponse.Target>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            TargetStats stats = store.stats(cluster);
            var failures = store.failed(cluster).stream()
                    .map(f -> new StatusResponse.Failure(f.seqId(), f.batchId(), f.realm(), f.sourceCluster(), f.reason(), f.resync()))
                    .toList();
            Verdict verdict = verdict(cluster);
            targets.put(cluster, new StatusResponse.Target(versions.keycloak(cluster), versions.switchyard(cluster), readiness.isReady(cluster),
                    verdict.verdictName(), verdict.codes(), stats.pending(), stats.delivered(),
                    stats.failed(), stats.rejected(), stats.droppedItems(), stats.echoedLogouts(),
                    hold.held(cluster), hold.timeouts(cluster), hold.overflows(cluster),
                    stats.oldestPendingSeqId().isPresent() ? stats.oldestPendingSeqId().getAsLong() : null,
                    stats.oldestPendingAcceptedAt().orElse(null), stats.inFlight(), stats.lastError(), failures, stats.failedOmitted(), captureStatus(cluster),
                    nodeReports.reports(cluster).stream()
                            .map(e -> new StatusResponse.Node(e.report().nodeName(), e.report().captureState(), e.report().route(), e.report().peerConfigured(),
                                    e.report().peerReachable(),
                                    e.report().cacheCluster(),
                                    e.report().view(), e.report().sharedDatabase(), e.receivedAt(), e.silent()))
                            .toList(),
                    nodeReports.summary(cluster),
                    new StatusResponse.Spill(stats.spilling(), stats.spilledBatches(), stats.spilledBytes(), stats.diskBytes(), stats.memoryBytes(), stats.behindSpill(),
                            stats.parkedKeys(), parkedKeyResync.running(cluster), stats.lostKeys(), stats.lostBatches(), stats.spillLost()),
                    directSends(cluster)));
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new StatusResponse(StatusResponse.SCHEMA_VERSION, proxyVersion, state.mode(), state.route(), state.capture(),
                            state.captureChangedAt(), cutoverRun.view(state, Instant.now()), cutoverRun.forcedCutover(), state.timeline(), targets, advice(state, Instant.now()), preflight.last(), writes())));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    private StatusResponse.DirectSends directSends(ClusterName cluster) {
        var totals = nodeReports.directTotals(cluster);
        return new StatusResponse.DirectSends(totals.complete(), totals.incomplete(), totals.counts());
    }

    private StatusResponse.Writes writes() {
        StatusResponse.Rules rules = operatorRules.rules().map(r -> new StatusResponse.Rules(operatorRules.path().orElse(null), r.sha256(), operatorRules.loadedAt(),
                r.rules().stream().map(rule -> new StatusResponse.RuleView(rule.name(), rule.methods(), rule.pattern(), rule.category(),
                        rule.response() == null || rule.response().isEmpty() ? null
                                : new StatusResponse.ResponseView(rule.response().status(), rule.response().message(), rule.response().mediaType(), rule.response().body())))
                        .toList())).orElse(null);
        return new StatusResponse.Writes(writeStats.refused(), writeStats.since(), writeStats.unknown(), rules);
    }

    private List<Advice.Step> advice(StateStore.State state, Instant now) {
        var clusters = new EnumMap<ClusterName, Advice.ClusterInput>(ClusterName.class);
        var blocking = preflight.blockingChecks();
        var mismatched = blocking.stream().filter(c -> c.code() == StatusCode.VERSION_MISMATCH).map(Preflight.Check::cluster).collect(Collectors.toSet());
        var clockOff = blocking.stream().filter(c -> c.code() == StatusCode.CLOCK_DIFFERS).map(Preflight.Check::cluster).collect(Collectors.toSet());
        for (ClusterName cluster : ClusterName.values()) {
            clusters.put(cluster, new Advice.ClusterInput(readiness.isReady(cluster), captures.observed(cluster), store.stats(cluster), ingestion.backlog(cluster),
                    nodeReports.summary(cluster), mismatched.contains(cluster), cutoverRun.inFlight(cluster), parkedKeyResync.running(cluster), clockOff.contains(cluster)));
        }
        return Advice.of(state, clusters, now);
    }

    /** The unauthenticated status page (R-STA-2, R-STA-3, D-84): a fixed template, every value escaped, no version, error or control. */
    private void statusPage(RoutingContext ctx) {
        if (config.status().requireSecret() && !auth.matches(ctx.request().getHeader(HttpHeaders.AUTHORIZATION))) {
            minimalPage(ctx);
            return;
        }
        var current = modes.current();
        boolean refreshOff = "off".equals(ctx.request().getParam("refresh"));
        var page = new StringBuilder("""
                <!DOCTYPE html>
                <html lang="en"><head><meta charset="utf-8"><meta name="color-scheme" content="light dark"><link rel="icon" type="image/svg+xml" href="/favicon.svg"><title>Switchyard</title>
                """);
        if (!refreshOff) {
            page.append("<meta http-equiv=\"refresh\" content=\"").append(current.mode().draining() ? 2 : 10).append("\">\n");
        }
        page.append("""
                <style>:root{--bg:#fff;--fg:#1f2328;--link:#0969da;--pre:transparent;--ok:#1a7f37;--attention:#9a6700;--problem:#cf222e}@media (prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--link:#58a6ff;--pre:#161b22;--ok:#3fb950;--attention:#d29922;--problem:#ff7b72}}html{color-scheme:light dark;background:var(--bg)}body{background:var(--bg);color:var(--fg);font-family:sans-serif;margin:2em}a{color:var(--link)}pre{background:var(--pre);white-space:pre-wrap;word-wrap:break-word;overflow-wrap:anywhere}th,td{text-align:left;padding:.2em 1em .2em 0}.logo{float:right;margin:0 0 1em 2em}.OK{color:var(--ok)}.Attention{color:var(--attention)}.Problem{color:var(--problem)}</style></head>
                <body>
                """);
        page.append("<a class=\"logo\" href=\"").append(HOMEPAGE).append("\"><img src=\"").append(LOGO_PATH)
                .append("\" alt=\"Switchyard\" width=\"480\" height=\"158\"></a>\n<h1>Switchyard</h1>\n");
        page.append("<p>Read at ").append(Instant.now().truncatedTo(ChronoUnit.SECONDS)).append(" - ")
                .append(refreshOff ? "<a href=\"/\">Turn refresh on</a>" : "<a href=\"/?refresh=off\">Turn refresh off</a>")
                .append("</p>\n");
        page.append("<p>Mode: <strong>").append(escape(current.mode().name())).append("</strong></p>\n");
        var cutover = cutoverRun.view(current, Instant.now());
        if (cutover != null) {
            page.append("<p>Switch from ").append(cutover.from()).append(" to ").append(cutover.to()).append(": ");
            if (cutover.millisLeft() != null) {
                page.append("draining, ").append(Math.max(0, cutover.millisLeft() / 1000)).append(" s left");
            } else if ("CLOSING".equals(cutover.step())) {
                page.append("closing, waiting for ").append(cutover.requestsInFlight()).append(" requests in flight to ").append(cutover.from())
                        .append(" and ").append(cutover.pendingBatches()).append(" batches queued for ").append(cutover.to());
            } else {
                page.append("draining, no deadline");
            }
            page.append("</p>\n");
        }
        page.append("<p>Desired capture state: <strong>").append(escape(current.capture() == null ? "unknown" : current.capture().name()))
                .append("</strong></p>\n");
        var rows = new StringBuilder();
        var counters = new StringBuilder();
        var spillRows = new StringBuilder();
        var spillNotes = new StringBuilder();
        var replication = new EnumMap<ClusterName, ReplicationSection.Cluster>(ClusterName.class);
        Verdict overall = new Verdict(Level.OK);
        for (ClusterName cluster : ClusterName.values()) {
            ObservedCapture observed = captures.observed(cluster);
            String reported = observed.report() == null ? "unknown"
                    : observed.reachable() ? observed.report().record().state().name() : "unreachable";
            TargetStats stats = store.stats(cluster);
            long pending = stats.pending();
            Verdict verdict = verdict(cluster);
            replication.put(cluster, new ReplicationSection.Cluster(nodeReports.reports(cluster), nodeReports.summary(cluster),
                    OutboxStatus.of(observed, versions.keycloak(cluster)), nodeReports.directTotals(cluster)));
            counters.append("<tr><td>").append(escape(cluster.name()))
                    .append("</td><td>").append(stats.delivered())
                    .append("</td><td>").append(stats.inFlight())
                    .append("</td><td>").append(stats.failed())
                    .append("</td><td>").append(stats.rejected())
                    .append("</td><td>").append(stats.droppedItems())
                    .append("</td><td>").append(hold.held(cluster))
                    .append("</td><td>").append(hold.timeouts(cluster))
                    .append("</td><td>").append(stats.oldestPendingAcceptedAt()
                            .map(at -> Math.max(0, Duration.between(at, Instant.now()).toSeconds()) + " s").orElse("none"))
                    .append("</td></tr>\n");
            boolean resyncing = parkedKeyResync.running(cluster);
            spillRows.append("<tr><td>").append(escape(cluster.name()))
                    .append("</td><td>").append(stats.spilling() ? "yes" : "no")
                    .append("</td><td>").append(stats.spilledBatches())
                    .append("</td><td>").append(stats.spilledBytes())
                    .append("</td><td>").append(stats.diskBytes())
                    .append("</td><td>").append(stats.behindSpill() ? "yes" : "no")
                    .append("</td><td>").append(stats.parkedKeys())
                    .append("</td><td>").append(resyncing ? "yes" : "no")
                    .append("</td><td>").append(stats.lostBatches())
                    .append("</td></tr>\n");
            if (stats.spillLost()) {
                spillNotes.append("<p><strong class=\"Problem\">").append(escape(cluster.name())).append("</strong> lost its spilled batches: clone the database of the other cluster again, then purge its queue or put Switchyard to sleep.</p>\n");
            }
            if (verdict.level().compareTo(overall.level()) > 0) {
                overall = verdict;
            }
            rows.append("<tr><td>").append(escape(cluster.name()))
                    .append("</td><td>").append(escape(config.clusters().of(cluster).url().toString()))
                    .append("</td><td>").append(readiness.isReady(cluster) ? "yes" : "no")
                    .append("</td><td>").append(escape(reported))
                    .append("</td><td>").append(pending)
                    .append("</td><td>").append(nodesCell(nodeReports.summary(cluster)))
                    .append("</td><td>").append(verdict.html())
                    .append("</td></tr>\n");
        }
        page.append("<p>Overall: ").append(new Verdict(overall.level()).html()).append("</p>\n");
        Instant now = Instant.now();
        page.append("<h2>Advice</h2>\n<ul>\n");
        for (Advice.Step step : advice(current, now)) {
            page.append("<li>").append(escape(Advice.sentence(step, cluster -> store.stats(cluster).pending(), now)));
            if (step.command() != null) {
                page.append("<pre>").append(escape(step.command())).append("</pre>");
            }
            page.append("</li>\n");
        }
        page.append("</ul>\n");
        preflightSection(page);
        page.append("<table><tr><th>Cluster</th><th>URL</th><th>Ready</th><th>Capture state</th><th>Pending batches</th><th>Nodes</th><th>Verdict</th></tr>\n");
        page.append(rows);
        page.append("</table>\n");
        page.append(ReplicationSection.html(current.route(), replication, System.currentTimeMillis()));
        page.append("<table><tr><th>Cluster</th><th>Delivered</th><th>In flight</th><th>Failed</th><th>Rejected</th><th>Dropped items</th>"
                + "<th>Held requests</th><th>Hold timeouts</th><th>Oldest pending batch, accepted</th></tr>\n");
        page.append(counters);
        page.append("</table>\n");
        page.append("<table><tr><th>Cluster</th><th>Spills</th><th>Spilled batches</th><th>Spilled bytes</th><th>Bytes on disk</th><th>Behind its spill</th><th>Parked keys</th>"
                + "<th>Resync of keys running</th><th>Lost batches</th></tr>\n");
        page.append(spillRows);
        page.append("</table>\n");
        page.append(spillNotes);
        long refusedWrites = writeStats.refused().values().stream().mapToLong(Long::longValue).sum();
        long unknownWrites = writeStats.unknown().values().stream().mapToLong(Long::longValue).sum();
        page.append("<p>Writes to the admin API and the realm endpoints: ").append(refusedWrites).append(" refused since Switchyard last woke, ")
                .append(unknownWrites).append(" unknown since the proxy started; the paths and the rules are in the status JSON.</p>\n");
        page.append("<p>Details are in the authenticated status JSON at <code>/q/switchyard/status</code>.</p>\n");
        page.append("<p><a href=\"").append(HOMEPAGE).append("\">Switchyard on GitHub</a></p>\n</body></html>\n");
        sendPage(ctx, page.toString());
    }

    /** The result of the last preflight check with its next steps, never a node, realm, workflow or version (R-STA-11, R-STA-13); the page runs no check. */
    private void preflightSection(StringBuilder page) {
        Preflight.Result result = preflight.last();
        page.append("<h2>Preflight check</h2>\n");
        if (result == null) {
            page.append("<p>No preflight check ran since the proxy started. Run one:</p>\n<pre>").append(escape(Advice.PREFLIGHT_COMMAND)).append("</pre>\n");
            return;
        }
        var items = new ArrayList<String>();
        var workflows = new EnumMap<ClusterName, Set<String>>(ClusterName.class);
        var workflowCounts = new EnumMap<ClusterName, Integer>(ClusterName.class);
        var workflowChecks = new EnumMap<ClusterName, Preflight.Check>(ClusterName.class);
        for (Preflight.Check check : result.checks()) {
            if (check.status() == Preflight.Status.OK) {
                continue;
            }
            if (check.code() == StatusCode.WORKFLOW_ACROSS_SWITCH && check.cluster() != null) {
                workflows.computeIfAbsent(check.cluster(), c -> new HashSet<>()).add(String.valueOf(check.realm()));
                workflowCounts.merge(check.cluster(), 1, Integer::sum);
                workflowChecks.putIfAbsent(check.cluster(), check);
                continue;
            }
            items.add("<li><strong class=\"" + (check.status() == Preflight.Status.ERROR ? "Problem" : "Attention") + "\">" + check.status()
                    + "</strong> " + escape(check.code().name()) + (check.cluster() == null ? "" : " (" + escape(check.cluster().name()) + ")")
                    + ": " + escape(check.next()) + "</li>\n");
        }
        workflowChecks.forEach((cluster, check) -> {
            int count = workflowCounts.get(cluster);
            int realms = workflows.get(cluster).size();
            items.add("<li><strong class=\"Attention\">" + check.status() + "</strong> " + escape(check.code().name()) + " (" + escape(cluster.name()) + "): "
                    + count + (count == 1 ? " workflow in " : " workflows in ") + realms + (realms == 1 ? " realm" : " realms") + "; " + escape(check.next())
                    + ". The names are in the authenticated status JSON.</li>\n");
        });
        long problems = items.size();
        page.append("<p>Last run at ").append(result.at().truncatedTo(ChronoUnit.SECONDS)).append(": ").append(problems == 0 ? "all checks passed" : problems + (problems == 1 ? " check needs" : " checks need") + " attention")
                .append(".</p>\n");
        if (problems > 0) {
            page.append("<ul>\n");
            items.forEach(page::append);
            page.append("</ul>\n");
        }
    }

    /** What a request without the secret sees while the page requires it (R-STA-12): the name, the logo and that the proxy runs. */
    private void minimalPage(RoutingContext ctx) {
        sendPage(ctx, """
                <!DOCTYPE html>
                <html lang="en"><head><meta charset="utf-8"><meta name="color-scheme" content="light dark"><link rel="icon" type="image/svg+xml" href="/favicon.svg"><title>Switchyard</title>
                <style>:root{--bg:#fff;--fg:#1f2328;--link:#0969da;--pre:transparent;--ok:#1a7f37;--attention:#9a6700;--problem:#cf222e}@media (prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--link:#58a6ff;--pre:#161b22;--ok:#3fb950;--attention:#d29922;--problem:#ff7b72}}html{color-scheme:light dark;background:var(--bg)}body{background:var(--bg);color:var(--fg);font-family:sans-serif;margin:2em}a{color:var(--link)}pre{background:var(--pre)}</style></head>
                <body>
                <img src="%s" alt="Switchyard" width="480" height="158">
                <h1>Switchyard</h1>
                <p>The proxy runs.</p>
                </body></html>
                """.formatted(LOGO_PATH));
    }

    private static void sendPage(RoutingContext ctx, String html) {
        ctx.response()
                .putHeader(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
                // the page shows the state as it is now, so no browser or intermediary serves an old copy
                .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
                .putHeader("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'")
                .putHeader("X-Content-Type-Options", "nosniff")
                .end(html);
    }

    /** What the page says of the nodes of a cluster: counts only, never a node name (R-CAP-16). */
    private static String nodesCell(List<CacheClusterSummary> summaries) {
        if (summaries.isEmpty()) {
            return "none reported";
        }
        var parts = new ArrayList<String>();
        for (CacheClusterSummary s : summaries) {
            String label = summaries.size() > 1 && s.name() != null ? escape(s.name()) + ": " : "";
            if (!s.reporting()) {
                parts.add(label + "not reporting");
            } else {
                parts.add(label + s.recording() + " of " + s.members() + " record" + (s.split() ? ", split" : ""));
            }
        }
        return String.join("<br>", parts);
    }

    enum Level { OK, Attention, Problem }

    /** The verdict of one cluster: the worst level, the code of each condition behind it, and the words of the first for the page. */
    record Verdict(Level level, List<StatusCode> codes, String reason) {
        Verdict(Level level) {
            this(level, List.of(), "");
        }

        String html() {
            return "<strong class=\"" + level + "\">" + level + "</strong>" + (reason.isEmpty() ? "" : ": " + escape(reason));
        }

        String verdictName() {
            return level.name().toUpperCase(Locale.ROOT);
        }
    }

    /**
     * Whether a cluster is fine, in words that need no secret (R-STA-8): no cause, ID or count of anything but batches;
     * the status JSON and the proxy's log name the details.
     * The page and the status JSON share it (R-STA-15); the JSON names every condition by its code, the page the first in words.
     */
    private Verdict verdict(ClusterName cluster) {
        var current = modes.current();
        ObservedCapture observed = captures.observed(cluster);
        long pending = store.stats(cluster).pending();
        var codes = new ArrayList<StatusCode>();
        var reasons = new ArrayList<String>();
        Level level = Level.OK;
        String extension = versions.switchyard(cluster);
        if (extension != null && !extension.equals(proxyVersion)) {
            codes.add(StatusCode.VERSION_MISMATCH);
            reasons.add("its extension and the proxy come from different Switchyard releases; the status JSON names both");
            level = Level.Problem;
        }
        boolean needed = current.capture() == CaptureState.RECORDING || current.mode().draining() || current.mode().name().equals(cluster.name());
        // evaluated before any readiness return, so a dead letter or an entry never disappears behind another condition
        OutboxStatus outbox = OutboxStatus.of(observed, versions.keycloak(cluster));
        if (!readiness.isReady(cluster)) {
            if (!needed) {
                level = outboxConditions(outbox, codes, reasons, level);
                return codes.isEmpty() ? new Verdict(Level.OK, List.of(), "not ready, not needed while Switchyard sleeps")
                        : new Verdict(level, codes, reasons.get(0));
            }
            if (codes.isEmpty()) {
                reasons.add("not ready; the status JSON and the proxy's log name the cause");
            }
            codes.add(StatusCode.NOT_READY);
            outboxConditions(outbox, codes, reasons, Level.Problem);
            return new Verdict(Level.Problem, codes, reasons.get(0));
        }
        long failed = store.stats(cluster).failedOpen();
        if (failed > 0) {
            codes.add(StatusCode.FAILED_BATCHES);
            reasons.add(failed + (failed == 1 ? " batch" : " batches") + " could not be applied; the status JSON names them");
            level = Level.Problem;
        }
        CaptureState reported = observed.report() == null ? null : observed.report().record().state();
        if (current.capture() != null && reported != null && reported != current.capture()) {
            codes.add(StatusCode.CAPTURE_DIFFERS);
            reasons.add("capture state " + reported + ", desired " + current.capture());
            level = level == Level.OK ? Level.Attention : level;
        }
        var summaries = nodeReports.summary(cluster);
        if (current.capture() != null && !summaries.isEmpty()) {
            CaptureState desired = current.capture();
            boolean differ = summaries.stream().anyMatch(s -> !s.notReporting().isEmpty())
                    || nodeReports.reports(cluster).stream().anyMatch(e -> !e.silent() && e.report().captureState() != desired);
            if (differ) {
                codes.add(StatusCode.NODES_DIFFER);
                reasons.add("not all nodes report the capture state " + desired);
                level = level == Level.OK ? Level.Attention : level;
            }
        }
        if (summaries.stream().anyMatch(CacheClusterSummary::split)) {
            codes.add(StatusCode.SPLIT_VIEW);
            reasons.add("the nodes of a cache cluster report different views");
            level = level == Level.OK ? Level.Attention : level;
        }
        if (pending > 0) {
            codes.add(StatusCode.PENDING_BATCHES);
            reasons.add(pending + (pending == 1 ? " batch" : " batches") + " pending");
            level = level == Level.OK ? Level.Attention : level;
        }
        level = outboxConditions(outbox, codes, reasons, level);
        return new Verdict(level, codes, reasons.isEmpty() ? "" : reasons.get(0));
    }

    /** Adds the dead letters, a problem, and the pending entries, a reason for attention, of the last counts that the cluster reported (R-STA-8); it returns the worse level. */
    private static Level outboxConditions(OutboxStatus outbox, List<StatusCode> codes, List<String> reasons, Level level) {
        if (outbox.deadLetters()) {
            long count = outbox.counts().deadLetters();
            codes.add(StatusCode.OUTBOX_DEAD_LETTERS);
            reasons.add(count + (count == 1 ? " dead letter" : " dead letters") + " in the outbox");
            level = Level.Problem;
        }
        if (outbox.pending()) {
            long count = outbox.counts().pending();
            codes.add(StatusCode.OUTBOX_PENDING);
            reasons.add(count + (count == 1 ? " entry" : " entries") + " pending in the outbox");
            level = level == Level.OK ? Level.Attention : level;
        }
        return level;
    }

    /** The logo and the favicon of the status page, cached for a day, so a refresh of the page does not fetch them again (R-STA-5, R-STA-27). */
    private static void image(RoutingContext ctx, Buffer image) {
        ctx.response()
                .putHeader(HttpHeaders.CONTENT_TYPE, "image/svg+xml")
                .putHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=86400, immutable")
                .putHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
                .putHeader("X-Content-Type-Options", "nosniff")
                .end(image);
    }

    private static Buffer readImage(String name) {
        try (InputStream in = ManagementRoutes.class.getResourceAsStream("/META-INF/switchyard/" + name)) {
            if (in == null) {
                throw new IllegalStateException("The status page's image " + name + " is missing from the proxy's JAR");
            }
            return Buffer.buffer(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String notReady(ClusterName cluster) {
        String problem = captures.observed(cluster).problem();
        return "cluster " + cluster + " is not ready" + (problem == null ? "" : ": " + problem);
    }

    static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    /** The values of a cutover request, from its JSON body or, deprecated until 1.0, from its query parameters (R-PRX-87 … R-PRX-89). */
    record CutoverRequest(Mode mode, Duration drain, boolean force) {
    }

    private static final Set<String> CUTOVER_FIELDS = Set.of("mode", "drain", "force");

    /** @param warn log the deprecation of the query parameters; false when a request that waited in the entry step reads them again */
    private CutoverRequest cutoverRequest(RoutingContext ctx, String caller, boolean warn) {
        var query = CUTOVER_FIELDS.stream().filter(name -> ctx.request().getParam(name) != null).sorted().toList();
        boolean hasBody = ctx.body() != null && ctx.body().length() > 0;
        if (hasBody && !query.isEmpty()) {
            throw new IllegalArgumentException("give the cutover either as a JSON body or, deprecated, as query parameters, not both; the query has " + query);
        }
        if (hasBody) {
            JsonNode body;
            try {
                body = mapper.readTree(ctx.body().buffer().getBytes());
            } catch (IOException e) {
                throw new IllegalArgumentException("the body is not JSON, give an object such as {\"mode\":\"GREEN\"}");
            }
            if (body == null || !body.isObject()) {
                throw new IllegalArgumentException("the body is not a JSON object, give an object such as {\"mode\":\"GREEN\"}");
            }
            for (var names = body.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                if (!CUTOVER_FIELDS.contains(name)) {
                    throw new IllegalArgumentException("unknown field \"" + name + "\", give mode, drain and force");
                }
            }
            JsonNode mode = body.path("mode");
            JsonNode drain = body.path("drain");
            JsonNode force = body.path("force");
            if (!mode.isMissingNode() && !mode.isTextual()) {
                throw new IllegalArgumentException("mode must be a string such as \"GREEN\"");
            }
            if (!drain.isMissingNode() && !drain.isTextual()) {
                throw new IllegalArgumentException("drain must be a string such as \"300s\" or \"0s\"");
            }
            if (!force.isMissingNode() && !force.isBoolean()) {
                throw new IllegalArgumentException("force must be true or false");
            }
            return new CutoverRequest(mode(mode.isMissingNode() ? null : mode.asText()), drain(drain.isMissingNode() ? null : drain.asText()),
                    force.asBoolean(false));
        }
        String forceParam = ctx.request().getParam("force");
        if (forceParam != null && !forceParam.equals("true") && !forceParam.equals("false")) {
            throw new IllegalArgumentException("invalid force, give true or false");
        }
        var request = new CutoverRequest(mode(ctx.request().getParam("mode")), drain(ctx.request().getParam("drain")), "true".equals(forceParam));
        if (warn) {
            LOG.warnf("Cutover by %s uses the query parameters of /q/switchyard/cutover, which are deprecated and removed in 1.0; send the JSON body %s instead",
                    caller, cutoverBody(request.mode(), ctx.request().getParam("drain"), request.force()));
        }
        return request;
    }

    private static Mode mode(String value) {
        try {
            return Mode.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("missing or unknown mode");
        }
    }

    private Duration drain(String value) {
        try {
            Duration drain = value == null ? config.drain().time() : DurationConverter.parseDuration(value);
            if (drain == null || drain.isNegative()) {
                throw new IllegalArgumentException("negative or empty");
            }
            return drain;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid drain time, give a duration such as 300s or 0s");
        }
    }

    static String cutoverBody(Mode mode, String drain, boolean force) {
        return "{\"mode\":\"" + mode.name() + "\"" + (drain == null ? "" : ",\"drain\":\"" + drain + "\"") + (force ? ",\"force\":true" : "") + "}";
    }

    private void cutover(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            changeMode(ctx, null);
        }
    }

    /** @param entered the mode the request saw when it entered the entry step, or {@code null} for a request that did not wait; a request that waited applies only to that mode, checks the refusals again and skips the entry step */
    private void changeMode(RoutingContext ctx, Mode entered) {
        Instant requestedAt = cutoverRun.now();
        String caller = caller(ctx);
        CutoverRequest request;
        try {
            request = cutoverRequest(ctx, caller, entered == null);
        } catch (IllegalArgumentException e) {
            reject(ctx, e.getMessage());
            return;
        }
        Mode next = request.mode();
        if (next.draining()) {
            reject(ctx, "the mode " + next + " cannot be requested, request " + Routing.defaultCluster(next) + " instead");
            return;
        }
        Duration drain = request.drain();
        boolean force = request.force();
        Mode current = modes.current().mode();
        boolean starts = !current.draining();
        Refusal refusal = new Refusal(ctx, "Cutover", caller, current + " -> " + next);
        if (entered == null && cutoverRun.entering() != null) {
            refusal.conflict(StatusCode.ENTRY_STEP_RUNNING, "the entry step of another cutover request toward " + cutoverRun.entering() + " is running",
                    "wait for that request to finish, read the status, then request again");
            return;
        }
        if (entered == null && cutoverRun.routeChangeWaiting()) {
            refusal.conflict(StatusCode.ROUTE_CHANGE_RUNNING, ROUTE_CHANGE_WAITS, WAIT_THEN_REQUEST);
            return;
        }
        if (entered != null && entered != current) {
            refusal.conflict(StatusCode.MODE_CHANGED_CONCURRENTLY, "the mode changed concurrently, now " + current, "read the status and request again");
            return;
        }
        boolean checksCutover = starts && CutoverCheck.ALLOWED.getOrDefault(current, Set.of()).contains(next);
        if (checksCutover) {
            cutoverRun.refreshCaptureReports();
        }
        Preflight.Result preflightResult = checksCutover ? preflight.run() : null;
        var refusals = CutoverCheck.refusals(current, next, readiness::isReady, captures::observed, nodeReports::summary,
                c -> CutoverCheck.backlogSpilled(store.stats(c), parkedKeyResync.running(c)));
        if (preflightResult != null && refuseBlockingChecks(refusal, preflightResult)) {
            return;
        }
        // a drain from the direct route first hands the nodes over to the proxy, which the entry step waits for (R-PRX-111)
        boolean handover = checksCutover && entered == null && modes.current().route() == CaptureRoute.DIRECT
                && refusals.stream().allMatch(b -> b.code() == StatusCode.ROUTE_NOT_PROXY || b.code() == StatusCode.OUTBOX_NOT_EMPTY);
        if (!handover && !refusals.isEmpty()) {
            var first = refusals.get(0);
            ClusterName cluster = first.cluster();
            switch (first.code()) {
                case TRANSITION_NOT_ALLOWED -> refusal.conflict(StatusCode.TRANSITION_NOT_ALLOWED, "transition " + current + " -> " + next + " is not allowed",
                        "request one of the allowed modes: " + CutoverCheck.ALLOWED.getOrDefault(current, Set.of()).stream().map(Mode::name).sorted().toList());
                case CLUSTER_NOT_READY -> refusal.conflict(StatusCode.CLUSTER_NOT_READY, notReady(cluster),
                        "start cluster " + cluster + " and wait until it is ready, then request again");
                case CLUSTER_NOT_RECORDING -> refusal.conflict(StatusCode.CLUSTER_NOT_RECORDING, "cluster " + cluster + " reports the capture state "
                        + captures.observed(cluster).report().record().state() + ", not RECORDING",
                        "wake Switchyard on cluster " + cluster + " and wait one capture refresh interval, then request again");
                case BACKLOG_SPILLED -> {
                    TargetStats spilled = store.stats(cluster);
                    refusal.conflict(StatusCode.BACKLOG_SPILLED, "cluster " + cluster + " has " + spilled.spilledBatches() + " spilled batches and " + spilled.parkedKeys()
                            + " parked keys" + (parkedKeyResync.running(cluster) ? ", and a resync of them is in progress" : ""),
                            "wait until the status shows no spill, no parked keys and no resync running for " + cluster + ", then request again");
                }
                case OUTBOX_NOT_EMPTY -> {
                    OutboxSummary outbox = captures.observed(cluster).outbox();
                    refusal.conflict(StatusCode.OUTBOX_NOT_EMPTY, "the outbox of cluster " + cluster + " has " + outbox.pending() + " pending "
                            + (outbox.pending() == 1 ? "entry" : "entries") + " and " + outbox.deadLetters() + " dead " + (outbox.deadLetters() == 1 ? "letter" : "letters"),
                            "wait until the pending entries are sent; list them with GET /admin/realms/<realm>/switchyard/outbox on cluster " + cluster
                            + ", and requeue a dead letter with POST /admin/realms/<realm>/switchyard/outbox/requeue?id=<id> or remove it with DELETE /admin/realms/<realm>/switchyard/outbox?id=<id>"
                            + " (all=true takes all), then request again");
                }
                case ROUTE_NOT_PROXY -> refusal.conflict(StatusCode.ROUTE_NOT_PROXY, "the capture record of cluster " + cluster + " names the route "
                        + captures.observed(cluster).report().record().route().wireValue() + ", not proxy",
                        "wait one capture refresh interval, or choose the route proxy with POST /q/switchyard/route, then request again");
                case NODE_NOT_RECORDING -> refusal.conflict(StatusCode.NODE_NOT_RECORDING, "cluster " + cluster
                        + " has nodes that do not record or do not report: "
                        + String.join(", ", nodeReports.summary(cluster).stream().flatMap(s -> s.nodesNotRecording().stream()).sorted().distinct().toList()),
                        "wake Switchyard on cluster " + cluster + ", start or fix those nodes, wait until they report RECORDING, then request again");
                default -> throw new IllegalStateException("unexpected refusal " + first.code());
            }
            return;
        }
        if (starts && entered == null && (handover || !force) && enterEntryStep(ctx, refusal, caller, current, next, requestedAt, handover, !force)) {
            return;
        }
        Mode result;
        Instant deadline = null;
        boolean drains = starts || Routing.defaultCluster(current).name().equals(next.name());
        List<QueuedBatch> forcedBatches = force && drains ? cutoverRun.pendingBatches(Routing.defaultCluster(next)) : null;
        Long forcedPending = forcedBatches == null ? null : (long) forcedBatches.size();
        try {
            boolean done;
            if (starts) {
                result = Mode.valueOf("DRAINING_TO_" + next.name());
                deadline = cutoverRun.deadlineIn(drain);
                done = modes.compareAndSet(current, result, "cutover", caller, cutoverRun.counters(), deadline, forcedPending);
            } else if (Routing.defaultCluster(current).name().equals(next.name())) {
                result = current;
                deadline = cutoverRun.deadlineIn(drain);
                done = modes.moveDrainDeadline(current, deadline, "cutover", caller, forcedPending);
            } else {
                result = next;
                done = modes.compareAndSet(current, next, "cutover", caller, cutoverRun.counters());
            }
            if (!done) {
                refusal.conflict(StatusCode.MODE_CHANGED_CONCURRENTLY, "the mode changed concurrently, now " + modes.current().mode(), "read the status and request again");
                return;
            }
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("Cutover by %s refused: %s -> %s: %s; the previous mode stays", caller, current, next, e.getMessage());
            refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            return;
        }
        if (forcedBatches != null) {
            cutoverRun.recordForced(caller, Routing.defaultCluster(next), forcedBatches);
        } else if (drains) {
            cutoverRun.clearForced();
        }
        if (starts) {
            LOG.infof("Cutover by %s: %s -> %s, the drain ends at %s", caller, current, result, deadline);
        } else if (deadline != null) {
            LOG.infof("Cutover by %s: the drain %s now ends at %s", caller, current, deadline);
        } else {
            LOG.infof("Cutover by %s: %s -> %s", caller, current, result);
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("mode", result);
        if (deadline != null) {
            body.put("drainDeadline", deadline);
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    /**
     * The entry step of a request that starts a cutover (R-DLV-12, R-DLV-13): refuses at once when a batch queued toward the target is too old,
     * and otherwise waits without blocking until the batches queued now are applied or failed, then applies the request again.
     * Returns whether the request is answered or waits; call it under {@link CutoverRun#stateChange()}.
     */
    private boolean enterEntryStep(RoutingContext ctx, Refusal refusal, String caller, Mode current, Mode next, Instant requestedAt,
            boolean handover, boolean waitForQueue) {
        ClusterName target = Routing.defaultCluster(next);
        var wait = new EntryWait(waitForQueue ? queuedToward(target) : Set.of(), handover);
        if (!handover && wait.queued.isEmpty()) {
            return false;
        }
        if (!wait.queued.isEmpty() && cutoverRun.hasTooOldBatch(target, requestedAt)) {
            refuseEntry(refusal, caller, next, StatusCode.BACKLOG_TOO_OLD, wait.queued.size(), "a batch queued for " + target
                    + " was accepted more than " + CutoverRun.ENTRY_LIMIT.toSeconds() + " seconds ago, " + wait.queued.size() + " batches are pending",
                    "read the status for the failed batches and the health of " + target + ", wait until its queue shrinks, then request again, or force the cutover with \"force\": true");
            return true;
        }
        cutoverRun.beginEntry(target);
        if (handover) {
            captures.pushAll();
        }
        long deadline = System.nanoTime() + cutoverRun.entryLimit().toNanos();
        vertx.setPeriodic(ENTRY_POLL_MILLIS, timer -> {
            boolean gone = ctx.response().closed();
            if (!gone && wait.handover) {
                wait.unmet = RouteHandover.unmet(captures::observed, nodeReports::reports);
                if (wait.unmet.isEmpty()) {
                    wait.handover = false;
                    wait.queued = waitForQueue ? queuedToward(target) : Set.of();
                }
            }
            boolean handingOver = !gone && wait.handover;
            RouteHandover.Unmet unmet = wait.unmet;
            Set<Long> queued = wait.queued;
            long remaining = gone || handingOver ? 0 : cutoverRun.stillOpen(target, queued);
            if ((remaining > 0 || handingOver) && System.nanoTime() < deadline) {
                return;
            }
            vertx.cancelTimer(timer);
            vertx.<Void>executeBlocking(() -> {
                synchronized (cutoverRun.stateChange()) {
                    if (gone) {
                        cutoverRun.endEntry();
                        LOG.warnf("Cutover by %s to %s abandoned: the caller closed the connection during the entry step", caller, next);
                    } else if (handingOver) {
                        cutoverRun.endEntry();
                        boolean nodes = !unmet.routes().isEmpty();
                        refuseEntry(refusal, caller, next, nodes ? StatusCode.ROUTE_NOT_PROXY : StatusCode.OUTBOX_NOT_EMPTY, queuedToward(target).size(),
                                "the route was not confirmed on every capture record and live node, or the outboxes did not empty within "
                                        + cutoverRun.entryLimit().toSeconds() + " seconds: " + unmet.describe(),
                                nodes ? "check that both capture endpoints and their nodes are reachable, wait until each live node reports the route proxy, then request again"
                                        : "wait until the pending entries are sent, requeue or remove the dead letters of the outbox, then request again");
                    } else if (remaining > 0) {
                        cutoverRun.endEntry();
                        refuseEntry(refusal, caller, next, StatusCode.BACKLOG, remaining, remaining + " of the " + queued.size()
                                + " batches queued for " + target + " at the request were not applied within " + cutoverRun.entryLimit().toSeconds() + " seconds",
                                "read the status for the queue and the failed batches of " + target + ", wait until its queue shrinks, then request again, or force the cutover with \"force\": true");
                    } else {
                        try {
                            changeMode(ctx, current);
                        } finally {
                            cutoverRun.endEntry();
                        }
                    }
                }
                return null;
            }, false).onFailure(e -> {
                LOG.warnf(e, "Cutover by %s to %s failed after the entry step", caller, next);
                if (!ctx.response().ended()) {
                    ctx.fail(e);
                }
            });
        });
        return true;
    }

    private Set<Long> queuedToward(ClusterName target) {
        return cutoverRun.pendingBatches(target).stream().map(QueuedBatch::seqId).collect(Collectors.toSet());
    }

    /** What the polling of an entry step waits for: the handover to the proxy route first, then the batches queued when it ended. */
    private static final class EntryWait {
        volatile Set<Long> queued;
        volatile boolean handover;
        volatile RouteHandover.Unmet unmet = new RouteHandover.Unmet(List.of(), List.of());

        EntryWait(Set<Long> queued, boolean handover) {
            this.queued = queued;
            this.handover = handover;
        }
    }

    private void refuseEntry(Refusal refusal, String caller, Mode next, StatusCode code, long pending, String reason,
            String nextStep) {
        try {
            modes.recordRefusal(next, caller, pending);
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("The timeline cannot record the refusal of the cutover by %s: %s", caller, e.getMessage());
        }
        refusal.conflict(code, reason, nextStep);
    }

    /** Refuses a wake or the start of a cutover while an extension runs another Switchyard version than the proxy (R-STA-10) or a node's clock differs from the proxy's (R-PRE-17); the other checks block nothing (DV-2, D-276). */
    private static boolean refuseBlockingChecks(Refusal refusal, Preflight.Result result) {
        for (StatusCode code : List.of(StatusCode.VERSION_MISMATCH, StatusCode.CLOCK_DIFFERS)) {
            var errors = result.errors(code);
            if (!errors.isEmpty()) {
                refusal.conflict(code, errors.stream().map(Preflight.Check::detail).collect(Collectors.joining("; ")), errors.get(0).next());
                return true;
            }
        }
        return false;
    }

    private void runPreflight(RoutingContext ctx) {
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(mapper.writeValueAsString(preflight.run()));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    private StatusResponse.Capture captureStatus(ClusterName cluster) {
        ObservedCapture observed = captures.observed(cluster);
        CaptureReport report = observed.report();
        OutboxStatus status = OutboxStatus.of(observed, versions.keycloak(cluster));
        OutboxSummary outbox = status.counts();
        var counts = outbox == null ? null : new StatusResponse.Outbox(outbox.pending(), outbox.deadLetters(),
                outbox.oldestCreatedAt() == null ? null : Math.max(0, System.currentTimeMillis() - outbox.oldestCreatedAt()));
        if (report == null || !observed.reachable()) {
            return new StatusResponse.Capture(false, null, null, null, null, counts, status.state());
        }
        return new StatusResponse.Capture(observed.reachable(), report.record().state(), report.stored(), report.ageMillis(),
                report.refreshIntervalMillis(), counts, status.state());
    }

    private void capture(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            changeCapture(ctx);
        }
    }

    private void changeCapture(RoutingContext ctx) {
        String caller = caller(ctx);
        CaptureState next;
        try {
            next = CaptureState.valueOf(mapper.readTree(ctx.body().buffer().getBytes()).path("state").asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown state");
            return;
        }
        Mode mode = modes.current().mode();
        CaptureState previous = modes.current().capture();
        Refusal refusal = new Refusal(ctx, "Capture change", caller, previous + " -> " + next);
        if (mode == Mode.DRAINING_TO_GREEN || mode == Mode.DRAINING_TO_BLUE) {
            refusal.conflict(StatusCode.CAPTURE_CHANGE_WHILE_DRAINING, "the capture state cannot be changed while the mode is " + mode,
                    "wait until draining ends, then request again");
            return;
        }
        if (next == CaptureState.RECORDING && refuseBlockingChecks(refusal, preflight.run())) {
            return;
        }
        try {
            modes.setCapture(next, "capture", caller, operatorRules.hash().orElse(null));
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("Capture change by %s refused: %s -> %s: %s; the previous state stays", caller, previous, next, e.getMessage());
            refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            return;
        }
        LOG.infof("Capture change by %s: %s -> %s", caller, previous, next);
        if (next == CaptureState.SLEEPING) {
            for (ClusterName cluster : ClusterName.values()) {
                store.clearLostSpill(cluster);
            }
        }
        try {
            captures.pushAll().toCompletionStage().toCompletableFuture().get(config.readiness().timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.debugf("Waiting for the capture endpoints failed: %s", e.toString());
        }
        var targets = new EnumMap<ClusterName, StatusResponse.Capture>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            targets.put(cluster, captureStatus(cluster));
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new CaptureResponse(next, targets)));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    record CaptureResponse(CaptureState capture, Map<ClusterName, StatusResponse.Capture> targets) {
    }

    private void route(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            changeRoute(ctx);
        }
    }

    private static final String ROUTE_CHANGE_WAITS = "a choice of the route direct waits for the queues and the nodes";
    private static final String WAIT_THEN_REQUEST = "wait for that request to finish, read the status, then request again";

    private void changeRoute(RoutingContext ctx) {
        String caller = caller(ctx);
        CaptureRoute next;
        try {
            JsonNode route = mapper.readTree(ctx.body().buffer().getBytes()).get("route");
            if (route == null || !route.isTextual()) {
                throw new IllegalArgumentException("no route");
            }
            next = CaptureRoute.fromWireValue(route.asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown route, use proxy or direct");
            return;
        }
        CaptureRoute previous = modes.current().route();
        if (cutoverRun.routeChangeWaiting()) {
            new Refusal(ctx, "Route change", caller, previous + " -> " + next).conflict(StatusCode.ROUTE_CHANGE_RUNNING, ROUTE_CHANGE_WAITS, WAIT_THEN_REQUEST);
            return;
        }
        if (next == CaptureRoute.DIRECT) {
            var unmet = RouteCheck.directRefusals(readiness::isReady, nodeReports::reports, nodeReports::summary);
            if (!unmet.isEmpty()) {
                LOG.warnf("Route change by %s refused: %s -> %s: %s", caller, previous, next,
                        unmet.stream().map(RouteCheck.Unmet::describe).collect(Collectors.joining("; ")));
                var nodes = new JsonArray();
                unmet.forEach(u -> nodes.add(u.describe()));
                ctx.response().setStatusCode(409).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(new JsonObject().put("code", StatusCode.ROUTE_NOT_READY.name())
                                .put("reason", "the direct route needs both clusters ready and every node reaching the other cluster")
                                .put("nodes", nodes)
                                .put("next", "check that the extension's peer-url of each cluster leads to the other cluster, wait for the next node reports, and request again")
                                .encode());
                return;
            }
        }
        if (next != previous) {
            try {
                modes.setRoute(next);
            } catch (StateStore.StateWriteException e) {
                LOG.warnf("Route change by %s refused: %s -> %s: %s; the previous route stays", caller, previous, next, e.getMessage());
                refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
                return;
            }
            cutoverRun.advanceRouteSwitch();
            // the nodes switch to direct once the queues are empty; a drain or an entry step takes effect after it (R-PRX-114)
            if (next == CaptureRoute.DIRECT && cutoverRun.entering() == null && !modes.current().mode().draining()) {
                waitForDirect(ctx, caller, previous);
                return;
            }
            LOG.infof("Route change by %s: %s -> %s", caller, previous, next);
        }
        answerRoute(ctx, next);
    }

    private void answerRoute(RoutingContext ctx, CaptureRoute next) {
        pushAndWait();
        var targets = new EnumMap<ClusterName, StatusResponse.Capture>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            targets.put(cluster, captureStatus(cluster));
        }
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new RouteResponse(next, targets)));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    private void pushAndWait() {
        try {
            captures.pushAll().toCompletionStage().toCompletableFuture().get(config.readiness().timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.debugf("Waiting for the capture endpoints failed: %s", e.toString());
        }
    }

    /**
     * Waits without blocking until the nodes are confirmed on {@code direct}, then answers; at the bound of the entry step, or when the caller
     * closed the connection, it writes {@code proxy} back and refuses with the queues or the nodes it waited for (R-PRX-114).
     * Call it under {@link CutoverRun#stateChange()}.
     */
    private void waitForDirect(RoutingContext ctx, String caller, CaptureRoute previous) {
        cutoverRun.beginRouteChange();
        long deadline = System.nanoTime() + cutoverRun.entryLimit().toNanos();
        vertx.setPeriodic(ENTRY_POLL_MILLIS, timer -> {
            boolean gone = ctx.response().closed();
            cutoverRun.advanceRouteSwitch();
            if (cutoverRun.routeSwitch() != CutoverRun.RouteSwitch.DIRECT && !gone && System.nanoTime() < deadline) {
                return;
            }
            vertx.cancelTimer(timer);
            vertx.<Void>executeBlocking(() -> {
                synchronized (cutoverRun.stateChange()) {
                    try {
                        finishDirectChoice(ctx, caller, previous, gone);
                    } finally {
                        cutoverRun.endRouteChange();
                    }
                }
                return null;
            }, false).onFailure(e -> {
                LOG.warnf(e, "Route change by %s: %s -> DIRECT failed", caller, previous);
                cutoverRun.endRouteChange();
                if (!ctx.response().ended()) {
                    ctx.fail(e);
                }
            });
        });
    }

    private void finishDirectChoice(RoutingContext ctx, String caller, CaptureRoute previous, boolean gone) {
        cutoverRun.advanceRouteSwitch();
        CutoverRun.RouteSwitch phase = cutoverRun.routeSwitch();
        if (phase == CutoverRun.RouteSwitch.DIRECT) {
            LOG.infof("Route change by %s: %s -> DIRECT", caller, previous);
            if (!gone) {
                answerRoute(ctx, CaptureRoute.DIRECT);
            }
            return;
        }
        StatusCode code;
        String reason;
        String nextStep;
        if (phase == CutoverRun.RouteSwitch.EMPTYING) {
            long seconds = cutoverRun.entryLimit().toSeconds();
            var queues = new ArrayList<String>();
            cutoverRun.queues().forEach((cluster, stats) -> {
                if (stats.pending() + stats.inFlight() > 0) {
                    queues.add(cluster + " has " + stats.pending() + " pending and " + stats.inFlight() + " in-flight batches");
                }
            });
            code = StatusCode.QUEUE_NOT_EMPTY;
            reason = "the queues did not empty within " + seconds + " seconds: " + String.join(", ", queues);
            nextStep = "read the status for the queues and the failed batches of both clusters, wait until both queues are empty, then request again";
        } else {
            code = StatusCode.ROUTE_NOT_CONFIRMED;
            reason = "the nodes did not report the route direct within " + cutoverRun.entryLimit().toSeconds() + " seconds: "
                    + String.join("; ", cutoverRun.routeReportsUnmet(CaptureRoute.DIRECT));
            nextStep = "check that both capture endpoints and their nodes are reachable and that each node reports, then request again";
        }
        try {
            modes.setRoute(previous);
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("Route change by %s: %s -> DIRECT cannot write the route %s back: %s", caller, previous, previous, e.getMessage());
            if (!gone) {
                refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
            }
            return;
        }
        cutoverRun.advanceRouteSwitch();
        pushAndWait();
        if (gone) {
            LOG.warnf("Route change by %s abandoned: %s -> DIRECT: the caller closed the connection; the previous route stays", caller, previous);
            return;
        }
        LOG.warnf("Route change by %s refused: %s -> DIRECT: %s; the previous route stays", caller, previous, reason);
        refuse(ctx, 409, code, reason, nextStep);
    }

    record RouteResponse(CaptureRoute route, Map<ClusterName, StatusResponse.Capture> targets) {
    }

    private void clearTimeline(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            String caller = caller(ctx);
            Timeline before = modes.current().timeline();
            try {
                modes.clearTimeline(caller);
            } catch (StateStore.StateWriteException e) {
                LOG.warnf("Timeline clearing by %s refused: %s; the timeline stays", caller, e.getMessage());
                refuse(ctx, 503, StatusCode.STATE_FILE_NOT_WRITABLE, e.getMessage(), "make the state directory writable and request again");
                return;
            }
            LOG.infof("Timeline cleared by %s: %d entries, %d dropped", caller, before.entries().size(), before.dropped());
            try {
                ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                        .end(mapper.writeValueAsString(modes.current().timeline()));
            } catch (JsonProcessingException e) {
                ctx.fail(e);
            }
        }
    }

    private void reloadRules(RoutingContext ctx) {
        String caller = caller(ctx);
        OperatorRules.Reload reload;
        try {
            reload = operatorRules.reload();
        } catch (OperatorRules.NotSetException e) {
            LOG.warnf("Rules reload by %s refused: %s", caller, e.getMessage());
            refuse(ctx, 409, StatusCode.RULES_FILE_NOT_SET, "the option switchyard.rules-file is not set, so the proxy has no rules file to read",
                    "set the option to the rules file and restart the proxy once, then reload after each edit of the file");
            return;
        } catch (RuntimeException e) {
            LOG.warnf("Rules reload by %s refused: %s; the previous rules stay", caller, e.getMessage());
            refuse(ctx, 400, StatusCode.RULES_INVALID, e.getMessage(), "fix the rules file and reload again; the rules in use stay until then");
            return;
        }
        writeGate.resetLogs();
        try {
            synchronized (cutoverRun.stateChange()) {
                modes.recordRules(reload.sha256(), caller);
            }
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("Cannot record the rules file %s in the timeline: %s", reload.file(), e.getMessage());
        }
        LOG.infof("Rules file %s reloaded by %s, SHA-256 %s: added %s, removed %s, changed %s", reload.file(), caller, reload.sha256(),
                quoted(reload.added()), quoted(reload.removed()), quoted(reload.changed()));
        ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json").end(new JsonObject().put("sha256", reload.sha256())
                .put("added", new JsonArray(reload.added())).put("removed", new JsonArray(reload.removed()))
                .put("changed", new JsonArray(reload.changed())).encode());
    }

    private static String quoted(List<String> names) {
        return names.stream().map(name -> LogValues.quote(name, 200)).collect(Collectors.joining(",", "[", "]"));
    }

    private void clearFailed(RoutingContext ctx) {
        String caller = caller(ctx);
        ClusterName target;
        try {
            target = ClusterName.valueOf(mapper.readTree(ctx.body().buffer().getBytes()).path("target").asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown target");
            return;
        }
        long cleared = store.clearFailed(target);
        LOG.infof("Clearing of failed batches by %s: target %s, %d failed batches cleared", caller, target, cleared);
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new ClearFailedResponse(target, cleared)));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    private void purge(RoutingContext ctx) {
        synchronized (cutoverRun.stateChange()) {
            purgeTarget(ctx);
        }
    }

    private void purgeTarget(RoutingContext ctx) {
        String caller = caller(ctx);
        ClusterName target;
        try {
            target = ClusterName.valueOf(mapper.readTree(ctx.body().buffer().getBytes()).path("target").asText());
        } catch (IOException | RuntimeException e) {
            reject(ctx, "missing or unknown target");
            return;
        }
        Mode mode = modes.current().mode();
        Refusal refusal = new Refusal(ctx, "Purge", caller, "target " + target);
        if (mode == Mode.DRAINING_TO_GREEN || mode == Mode.DRAINING_TO_BLUE) {
            refusal.conflict(StatusCode.PURGE_WHILE_DRAINING, "the queue cannot be purged while the mode is " + mode, "wait until draining ends, then request again");
            return;
        }
        if (Routing.defaultCluster(mode) == target) {
            refusal.conflict(StatusCode.PURGE_ROUTED_TARGET, "the queue of " + target + " cannot be purged while the mode " + mode + " routes to it",
                    "switch to a mode that does not route to " + target + ", then request again");
            return;
        }
        if (readiness.isReady(target)) {
            refusal.conflict(StatusCode.PURGE_READY_TARGET, "cluster " + target + " is ready",
                    "stop cluster " + target + " and wait until it is no longer ready, then request again");
            return;
        }
        SwitchyardEventStore.Purged purged = store.purge(target);
        LOG.infof("Purge by %s: target %s, %d batches dropped, seqId range %s, %d parked keys dropped, %d failed batches cleared", caller, target, purged.count(),
                purged.count() == 0 ? "none" : purged.fromSeqId() + " to " + purged.toSeqId(), purged.parkedKeys(), purged.failedBatches());
        try {
            ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                    .end(mapper.writeValueAsString(new PurgeResponse(target, purged.count(), purged.fromSeqId(), purged.toSeqId(), purged.parkedKeys(), purged.failedBatches())));
        } catch (JsonProcessingException e) {
            ctx.fail(e);
        }
    }

    record PurgeResponse(ClusterName target, long purged, Long fromSeqId, Long toSeqId, long parkedKeys, long failedBatches) {
    }

    record ClearFailedResponse(ClusterName target, long cleared) {
    }

    /** Answers 409 and logs the refusal with the caller and what it asked for, at WARN. */
    private record Refusal(RoutingContext ctx, String action, String caller, String change) {
        void conflict(StatusCode code, String reason, String next) {
            LOG.warnf("%s by %s refused: %s: %s", action, caller, change, reason);
            refuse(ctx, 409, code, reason, next);
        }
    }

    /** Answers a refusal with its code, the reason and the next step (R-STA-14, R-STA-15). */
    private static void refuse(RoutingContext ctx, int status, StatusCode code, String reason, String next) {
        if (code.kind() == StatusCode.Kind.ADVICE || code.kind() == StatusCode.Kind.CHECK) {
            throw new IllegalArgumentException(code + " is not a refusal code");
        }
        ctx.response().setStatusCode(status).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .end(new JsonObject().put("code", code.name()).put("reason", reason).put("next", next).encode());
    }

    private static String validate(SwitchyardBatch batch) {
        if (batch == null) {
            return "empty envelope";
        }
        if (batch.schemaVersion() != SwitchyardBatch.SCHEMA_VERSION) {
            return "unsupported schemaVersion " + batch.schemaVersion();
        }
        if (batch.batchId() == null) {
            return "missing batchId";
        }
        if (batch.sourceCluster() == null) {
            return "missing sourceCluster";
        }
        if (batch.sourceVersion() == null || batch.sourceVersion().isBlank()) {
            return "missing sourceVersion";
        }
        if (batch.keyId() == null || batch.keyId().isBlank()) {
            return "missing keyId";
        }
        if (batch.realm() == null || batch.realm().isBlank()) {
            return "missing realm";
        }
        if (batch.userIds() != null && batch.userIds().contains(null)) {
            return "null in userIds";
        }
        if (batch.sessionIds() != null && batch.sessionIds().contains(null)) {
            return "null in sessionIds";
        }
        if (batch.singleUseKeys() != null && batch.singleUseKeys().contains(null)) {
            return "null in singleUseKeys";
        }
        if (batch.items() == null || batch.items().contains(null)) {
            return "missing items";
        }
        if (batch.items().stream().anyMatch(i -> i.type() == null || i.type().isBlank())) {
            return "missing item type";
        }
        return null;
    }

    private static void reject(RoutingContext ctx, String reason) {
        LOG.debugf("Rejected ingestion request: %s", reason);
        ctx.response().setStatusCode(400).putHeader(HttpHeaders.CONTENT_TYPE, "text/plain").end(reason);
    }
}
