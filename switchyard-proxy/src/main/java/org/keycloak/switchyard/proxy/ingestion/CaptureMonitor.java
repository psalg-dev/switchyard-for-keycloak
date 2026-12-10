// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Reads each cluster's capture report on the readiness tick and sends the desired capture state to a cluster that reports another one
 * or does not answer, with the delivery's backoff between attempts (R-CAP-8, R-CAP-9, D-78).
 * It reports each answer to the {@link ReadinessMonitor} (R-DLV-11).
 * While the desired state is unknown, it pushes nothing and adopts the state from the reports (R-PRX-29).
 * It tells the state store when the first round of reports is done, which a proxy without a state file waits for (R-PRX-100, D-294).
 */
@ApplicationScoped
@Startup
public class CaptureMonitor {

    private static final Logger LOG = Logger.getLogger(CaptureMonitor.class);
    private static final String PATH = "/realms/master/switchyard/capture";

    private static final class Cluster {
        volatile ObservedCapture observed = new ObservedCapture(null, false, "it has not answered on its capture endpoint yet");
        // System.nanoTime() may be negative, so a due push is not marked by a zero deadline
        boolean backingOff;
        long nextPushAt;
        int failures;
        // whether the cluster has stored the proxy's own state since the proxy started
        boolean pushed;
        // whether the first read has answered or failed and the adoption it led to has run
        volatile boolean firstReportDone;
        // the last queued exchange, so a write never overlaps an older one and the newest write is the one that stays
        Future<Void> tail = Future.succeededFuture();
    }

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final StateStore states;
    private final ReadinessMonitor readiness;
    private final ObjectMapper mapper;
    private final ClusterVersions versions;
    private final WebClient client;
    private final Map<ClusterName, Cluster> clusters = new EnumMap<>(ClusterName.class);
    private final RateLimitedLog divergence = new RateLimitedLog(LOG);
    private volatile boolean closed;
    private final AtomicBoolean roundToldToStore = new AtomicBoolean();

    @Inject
    OperatorRules operatorRules;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    NodeReports nodeReports;

    @Inject
    public CaptureMonitor(Vertx vertx, SwitchyardConfig config, StateStore states, ReadinessMonitor readiness, ObjectMapper mapper,
            ClusterVersions versions) {
        this.vertx = vertx;
        this.config = config;
        this.states = states;
        this.readiness = readiness;
        this.mapper = mapper;
        this.versions = versions;
        var clientOptions = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, clientOptions, new PoolOptions(),
                config.connection().maxLifetime(), config.readiness().timeout()), clientOptions);
        for (ClusterName name : ClusterName.values()) {
            clusters.put(name, new Cluster());
        }
    }

    @PostConstruct
    public void start() {
        if (cutoverRun != null) {
            cutoverRun.observeCaptureRefresh(this::refreshReportsForCutover);
            cutoverRun.observeCapturePush(this::pushAll);
            if (nodeReports != null) {
                cutoverRun.observeRouteReports(route -> RouteHandover.unmet(route, true, this::observed, nodeReports::reports).routes());
            }
        }
        for (ClusterName name : insecureClusters(config)) {
            LOG.warnf(
                    "The URL of cluster %s (switchyard.clusters.%s.url) uses http, so the shared secret crosses the network in clear text; use https outside a test environment",
                    name, name.name().toLowerCase(Locale.ROOT));
        }
        for (ClusterName name : ClusterName.values()) {
            tick(name);
        }
    }

    public static List<ClusterName> insecureClusters(SwitchyardConfig config) {
        return Arrays.stream(ClusterName.values())
                .filter(name -> "http".equalsIgnoreCase(config.clusters().of(name).url().getScheme()))
                .toList();
    }

    @PreDestroy
    public void close() {
        closed = true;
        client.close();
    }

    public ObservedCapture observed(ClusterName cluster) {
        return clusters.get(cluster).observed;
    }

    /** Reads both capture reports within the readiness timeout, retaining the last observations when a call fails. */
    public void refreshReportsForCutover() {
        try {
            Future.all(Arrays.stream(ClusterName.values()).map(name -> exchange(name, null)).toList())
                    .toCompletionStage().toCompletableFuture()
                    .get(config.readiness().timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warnf("Interrupted while refreshing capture reports for a cutover; using the last observed reports");
        } catch (ExecutionException | TimeoutException e) {
            LOG.warnf("Cannot refresh capture reports for a cutover; using the last observed reports: %s", e.toString());
        }
    }

    /**
     * Whether every cluster has answered or failed its first capture report and the proxy has adopted what it learned, so a proxy
     * that started without a state file knows whether any cluster records (R-PRX-100, D-270).
     */
    private boolean firstRoundDone() {
        return clusters.values().stream().allMatch(cluster -> cluster.firstReportDone);
    }

    private void firstReportDone(ClusterName name) {
        clusters.get(name).firstReportDone = true;
        if (firstRoundDone() && roundToldToStore.compareAndSet(false, true)) {
            // the store's lock may wait for a write of the state file, so it is not taken on the event loop
            vertx.executeBlocking(() -> {
                states.captureRoundDone();
                return null;
            }, false);
        }
    }

    /** Sends the desired capture state to both clusters at once and completes when both have answered or failed; it never fails. */
    public Future<Void> pushAll() {
        return Future.all(Arrays.stream(ClusterName.values()).map(name -> {
            Cluster cluster = clusters.get(name);
            synchronized (cluster) {
                cluster.backingOff = false;
            }
            return exchange(name, states.current().capture());
        }).toList()).<Void>mapEmpty();
    }

    private void tick(ClusterName name) {
        if (closed) {
            return;
        }
        CaptureState desired = states.current().capture();
        boolean push = desired != null && due(name, desired);
        if (push) {
            warnDivergence(name, desired);
        }
        exchange(name, push ? desired : null).onComplete(result -> {
            if (desired == null) {
                adopt().onComplete(done -> firstReportDone(name));
            } else {
                firstReportDone(name);
            }
            if (!closed) {
                vertx.setTimer(Math.max(1, config.readiness().interval().toMillis()), id -> tick(name));
            }
        });
    }

    /** Warns, before the proxy has stored its own state on the cluster, that the nodes report another state than the state file says. */
    private void warnDivergence(ClusterName name, CaptureState desired) {
        Cluster cluster = clusters.get(name);
        CaptureReport report = cluster.observed.report();
        boolean pushed;
        synchronized (cluster) {
            pushed = cluster.pushed;
        }
        if (!pushed && report != null && report.record().state() != desired) {
            divergence.warn(name + " " + report.record().state(),
                    "The nodes of cluster %s report the capture state %s, but the state file of the proxy says %s; the proxy pushes its own state, "
                            + "and another proxy instance that shares the clusters may have changed it",
                    name, report.record().state(), desired);
        }
    }

    private CaptureRoute routeInUse() {
        StateStore.State state = states.current();
        return cutoverRun == null ? state.route() : cutoverRun.routeInUse(state);
    }

    private boolean due(ClusterName name, CaptureState desired) {
        Cluster cluster = clusters.get(name);
        ObservedCapture observed = cluster.observed;
        boolean differs = !observed.reachable() || observed.report() == null || observed.report().record().state() != desired
                || desired == CaptureState.RECORDING && observed.report().record().route() != routeInUse();
        synchronized (cluster) {
            return differs && (!cluster.backingOff || System.nanoTime() - cluster.nextPushAt >= 0);
        }
    }

    /**
     * Reads the report, or posts {@code push} and reads the report from the answer; completes without failing.
     * The exchanges with one cluster run one after the other, and each takes the route in use when it starts, so an older write that
     * is on its way cannot apply the chosen route after the handover wrote {@code proxy} (R-PRX-111).
     */
    private Future<Void> exchange(ClusterName name, CaptureState push) {
        Cluster cluster = clusters.get(name);
        synchronized (cluster) {
            Future<Void> queued = cluster.tail.transform(previous -> send(name, push));
            cluster.tail = queued;
            return queued;
        }
    }

    private Future<Void> send(ClusterName name, CaptureState push) {
        Cluster cluster = clusters.get(name);
        String url = config.clusters().of(name).url().toString().replaceAll("/+$", "") + PATH;
        HttpRequest<Buffer> request = push == null ? client.getAbs(url) : client.postAbs(url);
        request.putHeader("Authorization", "Bearer " + config.secret()).timeout(config.readiness().timeout().toMillis());
        Future<io.vertx.ext.web.client.HttpResponse<Buffer>> response = push == null ? request.send()
                : request.putHeader("Content-Type", "application/json")
                        .sendBuffer(Buffer.buffer("{\"state\":\"" + push + "\",\"route\":\"" + routeInUse().wireValue() + "\"}"));
        return response.transform(result -> {
            CaptureReport report = null;
            String error = null;
            String problem = null;
            if (result.failed()) {
                error = result.cause().toString();
                problem = "it does not answer at " + url + " (" + result.cause().getMessage() + "); check that it runs and that the proxy reaches its URL";
            } else if (result.result().statusCode() != 200) {
                int status = result.result().statusCode();
                error = "HTTP " + status;
                problem = "its capture endpoint " + url + " answers HTTP " + status + "; " + switch (status) {
                    case 401 -> "the extension on the cluster has another secret than the proxy";
                    case 404 -> "the cluster runs without the Switchyard extension, or the URL does not lead to Keycloak";
                    default -> "Keycloak is starting, or the load balancer in front of it has no ready node";
                };
            } else {
                try {
                    report = mapper.readValue(result.result().bodyAsBuffer().getBytes(), CaptureReport.class);
                    if (report.record() == null || report.record().state() == null) {
                        report = null;
                        error = "report without a state";
                    }
                } catch (Exception e) {
                    error = "unreadable report: " + e;
                }
                if (report == null) {
                    problem = "its capture endpoint " + url + " answers with an " + (error.startsWith("unreadable") ? "unreadable report" : error)
                            + "; the extension's version may not match the proxy's";
                }
            }
            ObservedCapture before = cluster.observed;
            boolean answered = report != null;
            if (answered) {
                versions.record(name, result.result()::getHeader);
            }
            readiness.update(name, answered);
            cluster.observed = new ObservedCapture(answered ? report : before.report(), answered, problem);
            if (answered != before.reachable()) {
                LOG.infof("Cluster %s %s", name, answered ? "answers on its capture endpoint" : "does not answer on its capture endpoint: " + error);
            } else if (!answered) {
                LOG.debugf("Cannot read the capture state of %s: %s", name, error);
            }
            if (push != null) {
                synchronized (cluster) {
                    if (answered && report.record().state() == push) {
                        cluster.pushed = true;
                    }
                    cluster.failures = answered && report.record().state() == push ? 0 : cluster.failures + 1;
                    cluster.backingOff = cluster.failures > 0;
                    if (cluster.backingOff) {
                        cluster.nextPushAt = System.nanoTime() + backoff(cluster.failures).toNanos();
                    }
                }
            }
            return Future.succeededFuture();
        });
    }

    private Duration backoff(int attempt) {
        Duration max = config.delivery().maxBackoff();
        Duration delay = config.delivery().initialBackoff();
        for (int i = 1; i < attempt && delay.compareTo(max) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(max) > 0 ? max : delay;
    }

    /**
     * Adopts RECORDING as soon as a cluster reports it, and SLEEPING once every cluster has answered and none records, so a cluster
     * that records and starts later is never put to sleep by an early answer of the other one (R-PRX-29).
     */
    private Future<Void> adopt() {
        boolean all = true;
        boolean recording = false;
        for (ClusterName name : ClusterName.values()) {
            CaptureReport report = clusters.get(name).observed.report();
            all &= report != null;
            recording |= report != null && report.record().state() == CaptureState.RECORDING;
        }
        if (!recording && !all) {
            return Future.succeededFuture();
        }
        CaptureState adopted = recording ? CaptureState.RECORDING : CaptureState.SLEEPING;
        return vertx.executeBlocking(() -> {
            try {
                if (states.adoptCapture(adopted, "adoption", operatorRules == null ? null : operatorRules.hash().orElse(null))) {
                    LOG.infof("Adopted the capture state %s from the reports of the clusters", adopted);
                }
            } catch (StateStore.StateWriteException e) {
                LOG.warnf("Cannot write the adopted capture state %s, the proxy retries: %s", adopted, e.getMessage());
            }
            return null;
        }, false).<Void>mapEmpty().otherwiseEmpty();
    }
}
