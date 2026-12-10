// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.HttpClients;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;

/**
 * Sends one claimed batch to the target's apply endpoint and records the result in the store (R-DLV-3 … R-DLV-5).
 * Both the {@link DeliveryWorker} and the synchronous path of {@code Ingestion} use it, and they share the per-target concurrency limit (C-8).
 */
@ApplicationScoped
public class Deliverer {

    private static final Logger LOG = Logger.getLogger(Deliverer.class);
    private static final long APPLY_MARGIN_MILLIS = 5_000;

    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final SwitchyardEventStore store;
    private final ObjectMapper mapper;
    private final ClusterVersions versions;
    private final Tracing tracing;
    private final QueueMetrics metrics;
    private final ParkedKeyResync resync;
    private final WebClient client;
    private final Map<ClusterName, AtomicInteger> slots = new EnumMap<>(ClusterName.class);
    private final RateLimitedLog failureLog = new RateLimitedLog(LOG);
    private final Object claimLock = new Object();
    private final List<Consumer<ClusterName>> finishedListeners = new CopyOnWriteArrayList<>();

    @Inject
    public Deliverer(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store, ObjectMapper mapper, ClusterVersions versions, Tracing tracing,
            QueueMetrics metrics, ParkedKeyResync resync) {
        this.vertx = vertx;
        this.config = config;
        this.store = store;
        this.mapper = mapper;
        this.versions = versions;
        this.tracing = tracing;
        this.metrics = metrics;
        this.resync = resync;
        var clientOptions = new WebClientOptions();
        this.client = WebClient.wrap(HttpClients.create(vertx, clientOptions,
                new PoolOptions().setHttp1MaxSize(config.delivery().concurrency()),
                config.connection().maxLifetime(), config.delivery().requestTimeout()), clientOptions);
        for (ClusterName name : ClusterName.values()) {
            slots.put(name, new AtomicInteger());
        }
        store.onWriteFailed(this::writeFailed);
    }

    @PreDestroy
    public void close() {
        client.close();
    }

    /**
     * Held while claiming batches, so that the worker cannot claim a batch between the moment ingestion stores it and claims it for synchronous delivery.
     * Nothing under it blocks.
     */
    public Object claimLock() {
        return claimLock;
    }

    /** Takes up to {@code max} of the target's free delivery slots and returns how many it took. */
    public int acquireSlots(ClusterName target, int max) {
        AtomicInteger used = slots.get(target);
        int limit = config.delivery().concurrency();
        while (true) {
            int current = used.get();
            int taken = Math.min(max, limit - current);
            if (taken <= 0) {
                return 0;
            }
            if (used.compareAndSet(current, current + taken)) {
                return taken;
            }
        }
    }

    public void releaseSlots(ClusterName target, int count) {
        if (count > 0) {
            slots.get(target).addAndGet(-count);
        }
    }

    /** Runs the listener after every finished attempt, whatever its outcome. */
    void onFinished(Consumer<ClusterName> listener) {
        finishedListeners.add(listener);
    }

    /**
     * Sends a batch the caller holds the claim and one delivery slot for; the slot is released when the attempt ends.
     * The future completes after the store is updated with {@code APPLIED}, {@code FAILED}, or {@code QUEUED} for a retry, and never fails.
     */
    public Future<DeliveryOutcome> send(ClusterName target, QueuedBatch queued) {
        long started = System.nanoTime();
        Span span = tracing.startDeliver(target, queued);
        Future<HttpResponse<Buffer>> response;
        try {
            var request = client.postAbs(applyUrl(target, queued))
                    .putHeader("Authorization", "Bearer " + config.secret())
                    .putHeader("Content-Type", "application/json")
                    .putHeader(WireHeaders.APPLY_BY, String.valueOf(applyBy(System.currentTimeMillis(), config.delivery().requestTimeout())))
                    .timeout(config.delivery().requestTimeout().toMillis());
            tracing.headers(span).forEach(request::putHeader);
            response = request.sendBuffer(Buffer.buffer(mapper.writeValueAsBytes(queued.batch())));
        } catch (Exception e) {
            response = Future.failedFuture(e);
        }
        return response.transform(result -> Future.succeededFuture(finish(target, queued, span, started, result.succeeded() ? result.result() : null,
                result.cause())));
    }

    /**
     * The time after which the target must not apply the batch: before the proxy gives up on the request, by five seconds for the clocks and the
     * commit, or by half a request timeout shorter than ten seconds (R-DLV-18, D-265).
     */
    static long applyBy(long now, Duration requestTimeout) {
        long timeout = requestTimeout.toMillis();
        return now + timeout - Math.min(APPLY_MARGIN_MILLIS, timeout / 2);
    }

    private String applyUrl(ClusterName target, QueuedBatch queued) {
        String realm = URLEncoder.encode(queued.batch().realm(), StandardCharsets.UTF_8).replace("+", "%20");
        return config.clusters().of(target).url().toString().replaceAll("/+$", "") + "/realms/" + realm + "/switchyard/apply";
    }

    private DeliveryOutcome finish(ClusterName target, QueuedBatch queued, Span span, long started, HttpResponse<Buffer> response, Throwable cause) {
        long seqId = queued.seqId();
        DeliveryOutcome outcome;
        String spanOutcome = "retry";
        try {
            if (response != null && (response.statusCode() == 204 || response.statusCode() == 422)) {
                versions.record(target, response::getHeader);
            }
            if (response != null && response.statusCode() == 204) {
                store.complete(seqId, DeliveryOutcome.APPLIED, null);
                // the deliver span is current while the lag is recorded, so the lag's histogram carries its trace as an exemplar (D-230)
                try (Scope ignored = span.makeCurrent()) {
                    metrics.replicated(target, queued);
                }
                outcome = DeliveryOutcome.APPLIED;
                spanOutcome = "applied";
            } else if (response != null && response.statusCode() == 422) {
                String reason = rejectionReason(response);
                LOG.warnf("Cluster %s rejected batch %s (seqId %d): %s; to resync, send %s", target, queued.batch().batchId(), seqId, reason,
                        resyncBody(queued));
                store.complete(seqId, DeliveryOutcome.FAILED, reason);
                outcome = DeliveryOutcome.FAILED;
                spanOutcome = "failed";
            } else {
                String error = response != null ? "HTTP " + response.statusCode() : String.valueOf(cause);
                Duration backoff = backoff(queued.failedAttempts() + 1);
                String kind = response != null ? String.valueOf(response.statusCode()) : errorKind(cause);
                if (!failureLog.warn(target + " " + kind, "Delivery to cluster %s failed with %s (seqId %d), retrying in %d ms", target, kind, seqId, backoff.toMillis())) {
                    LOG.debugf("Delivery of seqId %d to %s failed, retrying in %s: %s", seqId, target, backoff, error);
                }
                store.release(seqId, backoff, error);
                vertx.setTimer(backoff.toMillis() + 5, id -> notifyFinished(target));
                outcome = DeliveryOutcome.QUEUED;
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "Cannot record the delivery result of seqId %d", seqId);
            outcome = DeliveryOutcome.QUEUED;
        } finally {
            tracing.endDeliver(span, spanOutcome);
            metrics.slotUsed(target, System.nanoTime() - started);
            releaseSlots(target, 1);
        }
        metrics.attempt(target, outcome);
        notifyFinished(target);
        return outcome;
    }

    /** Gives up the target's batches that failed for longer than the maximum retry time, and logs each with its resync body (R-DLV-5). */
    void expire(ClusterName target, boolean ready) {
        for (FailedBatch batch : store.expire(target, ready, config.delivery().maxRetryTime())) {
            metrics.attempt(target, DeliveryOutcome.FAILED);
            LOG.warnf("Gave up delivering batch %s (seqId %d) to cluster %s: %s; to resync, send %s",
                    batch.batchId(), batch.seqId(), target, batch.reason(), resyncJson(batch));
            toOutbox(batch);
        }
    }

    /** R-PRX-79: a batch whose write to the target's spill failed is counted as failed, as a batch given up is, and logged with its resync body and sent to the outbox. */
    private void writeFailed(ClusterName target, FailedBatch batch) {
        metrics.attempt(target, DeliveryOutcome.FAILED);
        LOG.warnf("Gave up spilling batch %s (seqId %d) for cluster %s: %s; to resync, send %s",
                batch.batchId(), batch.seqId(), target, batch.reason(), resyncJson(batch));
        toOutbox(batch);
    }

    /** R-DLV-20: the source's extension writes outbox entries for the dropped batch's users and sessions, which heals the batch from the source's current state. */
    private void toOutbox(FailedBatch batch) {
        if (batch.sourceCluster() != null && batch.resync() != null) {
            resync.requestOutbox(batch.sourceCluster(), batch.realm(), batch.resync());
        }
    }

    private String resyncJson(FailedBatch batch) {
        try {
            return mapper.writeValueAsString(batch.resync());
        } catch (Exception e) {
            return "{}";
        }
    }

    private Duration backoff(int attempt) {
        Duration max = config.delivery().maxBackoff();
        Duration delay = config.delivery().initialBackoff();
        for (int i = 1; i < attempt && delay.compareTo(max) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(max) > 0 ? max : delay;
    }

    private static String errorKind(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof java.util.concurrent.TimeoutException || t instanceof java.net.http.HttpTimeoutException
                    || t.getClass().getSimpleName().contains("Timeout")) {
                return "timeout";
            }
            if (t instanceof java.net.ConnectException || (t.getMessage() != null && t.getMessage().contains("Connection refused"))) {
                return "connection refused";
            }
        }
        return cause == null ? "unknown error" : cause.getClass().getSimpleName();
    }

    private String resyncBody(QueuedBatch queued) {
        try {
            return mapper.writeValueAsString(BatchSummary.of(queued.batch().batchId(), queued.batch().realm(), queued.batch().items()).resync());
        } catch (Exception e) {
            return "{}";
        }
    }

    private String rejectionReason(HttpResponse<Buffer> response) {
        try {
            JsonNode body = mapper.readTree(response.bodyAsBuffer().getBytes());
            String reason = body.path("reason").asText("not applicable");
            return body.hasNonNull("item") ? "item " + body.get("item").asInt() + ": " + reason : reason;
        } catch (Exception e) {
            return "not applicable";
        }
    }

    private void notifyFinished(ClusterName target) {
        finishedListeners.forEach(listener -> listener.accept(target));
    }
}
