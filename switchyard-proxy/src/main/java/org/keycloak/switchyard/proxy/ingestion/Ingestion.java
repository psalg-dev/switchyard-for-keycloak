// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import io.opentelemetry.context.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.queue.Deliverer;
import org.keycloak.switchyard.proxy.queue.DeliveryWorker;
import org.keycloak.switchyard.proxy.queue.QueueMetrics;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.StateStore;

/** Accepts validated batches from either cluster in every cutover mode and answers once queued outside a cutover and delivers before it answers during one (R-ING-1, R-ING-5, R-DLV-8). */
@ApplicationScoped
public class Ingestion {

    private static final Logger LOG = Logger.getLogger(Ingestion.class);

    /** The target's queue is full, and the batch was not stored (R-DLV-10). */
    public static final class QueueFullException extends RuntimeException {
        QueueFullException(String message) {
            super(message, null, false, false);
        }
    }

    private final SwitchyardEventStore store;
    private final ReadinessMonitor readiness;
    private final Deliverer deliverer;
    private final DeliveryWorker worker;
    private final CutoverRun cutover;
    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final StateStore modes;
    private final Tracing tracing;
    private final QueueMetrics metrics;
    private final SpillDirectory spill;
    private final Object claimLock;
    /** The batches under synchronous delivery (R-DLV-8) per target: from the moment the batch is stored until its delivery attempt ends, as {@code backlog} needs only the count (D-290). */
    private final Map<ClusterName, AtomicInteger> synchronous = new EnumMap<>(ClusterName.class);
    private final Set<ClusterName> full = EnumSet.noneOf(ClusterName.class);

    @Inject
    public Ingestion(SwitchyardEventStore store, ReadinessMonitor readiness, Deliverer deliverer, DeliveryWorker worker, CutoverRun cutover,
            Vertx vertx, SwitchyardConfig config, StateStore modes, Tracing tracing,
            QueueMetrics metrics, SpillDirectory spill) {
        this.store = store;
        this.readiness = readiness;
        this.deliverer = deliverer;
        this.worker = worker;
        this.cutover = cutover;
        this.vertx = vertx;
        this.config = config;
        this.modes = modes;
        this.tracing = tracing;
        this.metrics = metrics;
        this.spill = spill;
        this.claimLock = deliverer.claimLock();
        for (ClusterName cluster : ClusterName.values()) {
            synchronous.put(cluster, new AtomicInteger());
        }
    }

    /** The unserved cluster of a stable mode, the only one that may spill (R-PRX-68, D-223). */
    private static boolean mayBeSpilled(Mode mode, ClusterName target) {
        return mode == Mode.BLUE && target == ClusterName.GREEN || mode == Mode.GREEN && target == ClusterName.BLUE;
    }

    private SwitchyardEventStore.Limits limits(Mode mode, ClusterName source) {
        ClusterName target = source.peer();
        return new SwitchyardEventStore.Limits(config.queue().memorySize().asLongValue(), config.queue().maxSize().asLongValue(),
                spill.enabled() && mayBeSpilled(mode, target), spill.enabled() && mayBeSpilled(mode, source));
    }

    /**
     * The batches queued for {@code target} that count as backlog in the advice: every pending batch and every in-flight batch not under synchronous delivery.
     * A pending batch always counts, also one whose synchronous attempt failed and is not yet out of the set.
     */
    public long backlog(ClusterName target) {
        synchronized (claimLock) {
            TargetStats stats = store.stats(target);
            int synchronousToward = synchronous.get(target).get();
            return Math.max(0, stats.pending() + stats.inFlight() - synchronousToward);
        }
    }

    /**
     * Stores the batch for the peer of its source cluster, which assigns its {@code seqId} (R-ING-2, A-8),
     * and answers at once in the modes {@code BLUE} and {@code GREEN}, leaving the delivery to the background worker (R-DLV-8).
     * While draining, in the closing step, in an entry step toward the batch's target and while the nodes switch between the routes (R-PRX-114), it delivers the batch and answers with its outcome,
     * or with {@code QUEUED} once the forward timeout expires.
     * The future completes with the outcome known at that time and never fails for delivery reasons;
     * it fails with {@link QueueFullException} when the target's queue is at its limit in force or its spill's writer is behind (R-DLV-10, R-PRX-86).
     * It completes with {@code null}, to be answered with {@code 204} and no {@code seqId}, for a batch of a cluster behind its spill whose items the store parked or
     * dropped all (R-PRX-84), while a batch with items left is answered with its {@code seqId} as any batch; the split itself happens in the store, under its lock (R-PRX-82).
     *
     * @param size the size of the batch's JSON, which counts towards the queue's limit
     */
    public Future<IngestResponse> ingest(SwitchyardBatch batch, long size) {
        return ingest(batch, size, Context.root());
    }

    /**
     * As {@link #ingest(SwitchyardBatch, long)}, recording the span {@code switchyard ingest} under {@code parent} while tracing is enabled (R-TRC-2).
     * The span ends when the response is known.
     */
    public Future<IngestResponse> ingest(SwitchyardBatch batch, long size, Context parent) {
        Context traced = tracing.startIngest(batch, parent);
        ClusterName target = batch.sourceCluster().peer();
        long seqId;
        Optional<QueuedBatch> claimed = Optional.empty();
        Mode mode = modes.current().mode();
        boolean draining = mode.draining();
        boolean beforeAnswer = draining || cutover.entering() == target || cutover.switchingRoutes();
        SwitchyardEventStore.Limits limits = limits(mode, batch.sourceCluster());
        synchronized (claimLock) {
            SwitchyardEventStore.Stored stored = store.store(batch, size, limits, draining, traced);
            if (stored.parked()) {
                metrics.receivedParked(target);
                tracing.endIngest(traced, "parked");
                return Future.succeededFuture();
            }
            if (!stored.accepted()) {
                String reason;
                if (stored.rejection() == SwitchyardEventStore.Rejection.WRITER_BEHIND) {
                    reason = "the spill's disk for " + target + " is behind: too many batches wait for its writer";
                } else {
                    reason = "the queue for " + target + " is full (switchyard.queue." + (limits.maySpill() ? "max-size" : "memory-size") + ")";
                }
                if (full.add(target)) {
                    LOG.warnf("%s, and the proxy rejects batches; the SPI logs each with its resync body", reason);
                }
                metrics.received(target, false);
                tracing.endIngest(traced, "rejected");
                return Future.failedFuture(new QueueFullException(reason));
            }
            if (full.remove(target)) {
                LOG.infof("The queue for %s accepts batches again", target);
            }
            metrics.received(target, true);
            seqId = stored.seqId();
            tracing.setSeqId(traced, seqId);
            if (beforeAnswer) {
                synchronous.get(target).incrementAndGet();
            }
            if (beforeAnswer && readiness.isReady(target) && deliverer.acquireSlots(target, 1) == 1) {
                claimed = store.claim(target, seqId);
                if (claimed.isEmpty()) {
                    deliverer.releaseSlots(target, 1);
                }
            }
            if (beforeAnswer && claimed.isEmpty()) {
                synchronous.get(target).decrementAndGet();
            }
        }
        if (claimed.isEmpty()) {
            if (!beforeAnswer) {
                worker.wake(target);
            }
            // toward a cluster that is not ready, a direct send fails as well, so it cannot overtake the batch
            if (beforeAnswer && readiness.isReady(target)) {
                cutover.warnAnsweredQueued(seqId, target, batch.items());
            }
            tracing.endIngest(traced, "queued");
            return Future.succeededFuture(new IngestResponse(seqId, DeliveryOutcome.QUEUED));
        }
        Promise<IngestResponse> promise = Promise.promise();
        long timer = vertx.setTimer(Math.max(1, config.forwardTimeout().toMillis()),
                id -> {
                    if (promise.tryComplete(new IngestResponse(seqId, DeliveryOutcome.QUEUED))) {
                        cutover.warnAnsweredQueued(seqId, target, batch.items());
                        tracing.endIngest(traced, "queued");
                    }
                });
        deliverer.send(target, claimed.get()).onSuccess(outcome -> {
            synchronous.get(target).decrementAndGet();
            vertx.cancelTimer(timer);
            if (promise.tryComplete(new IngestResponse(seqId, outcome))) {
                tracing.endIngest(traced, outcome.name().toLowerCase(Locale.ROOT));
            }
        });
        return promise.future();
    }
}
