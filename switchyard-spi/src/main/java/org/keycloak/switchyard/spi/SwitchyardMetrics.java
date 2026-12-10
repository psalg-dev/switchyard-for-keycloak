// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.DirectSendCounts.Origin;
import org.keycloak.switchyard.common.DirectSendCounts.Outcome;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SwitchyardPayload;

/**
 * The extension's meters, created once for the fixed sets of their tags, so the hooks look up nothing by name;
 * without a registry, as while Keycloak's metrics are off, a no-op whose methods return at once (R-MET-19, D-215).
 */
public class SwitchyardMetrics {

    /** The no-op instance for a node with its metrics off. */
    public static final SwitchyardMetrics NONE = new SwitchyardMetrics();

    static final String APPLY_BATCHES = "switchyard.apply.batches";
    static final String SKIPPED_EVENTS = "switchyard.apply.skipped.events";
    static final String BUILD_INFO = "switchyard.build.info";
    static final String CAPTURE_ITEMS = "switchyard.capture.items";
    static final String BATCH_BYTES = "switchyard.capture.batch.bytes";
    static final String SEND = "switchyard.capture.send";
    static final String SEND_FAILURES = "switchyard.capture.send.failures";
    static final String DIRECT_SEND_ATTEMPTS = "switchyard.direct.send.attempts";
    static final String LOCK_WAIT = "switchyard.guard.lock.wait";
    static final String OUTBOX_ENTRIES = "switchyard.outbox.entries";
    static final String OUTBOX_OLDEST_AGE = "switchyard.outbox.oldest.age";
    static final String OUTBOX_OLDEST_PENDING_AGE = "switchyard.outbox.oldest.pending.age";
    static final String OUTBOX_WRITTEN = "switchyard.outbox.written";
    static final String OUTBOX_SENT = "switchyard.outbox.sent";
    static final String OUTBOX_DEAD_LETTERED = "switchyard.outbox.dead.lettered";
    static final String OUTBOX_REMOVED = "switchyard.outbox.removed";

    /** The wire type of each item class, as the batch names it. */
    static final Map<Class<?>, String> TYPES = Arrays.stream(SwitchyardPayload.class.getAnnotation(JsonSubTypes.class).value())
            .collect(Collectors.toUnmodifiableMap(JsonSubTypes.Type::value, JsonSubTypes.Type::name));

    /** The outcome of a send that did not succeed (R-MET-6). */
    public enum Failure {
        TIMEOUT, FAILED, REJECTED;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private SwitchyardMetrics() {
    }

    /**
     * The meters in the registry, or {@link #NONE} if it is a composite without registries, as Micrometer's global
     * registry is while Keycloak's metrics are off; Keycloak adds its registry before the factories' {@code postInit}.
     */
    public static SwitchyardMetrics of(MeterRegistry registry) {
        if (registry instanceof CompositeMeterRegistry composite && composite.getRegistries().isEmpty()) {
            return NONE;
        }
        return new Active(registry);
    }

    /** Counts the answer to a batch: {@code 204} as {@code applied}, every other status as {@code rejected} (R-MET-8). */
    public void applied(int status) {
    }

    /** Counts a stored event of an unknown type, {@code user} or {@code admin} (R-APL-21). */
    public void skippedEvent(String kind) {
    }

    /** Whether the meters count; the hooks skip the work for a count while they do not (R-MET-19). */
    public boolean enabled() {
        return false;
    }

    /** Counts the items of a batch per wire type in the capture state (R-MET-3). */
    public void items(List<SwitchyardPayload> items, CaptureState state) {
    }

    /** Counts {@code count} items of the wire type in the capture state (R-MET-3). */
    public void items(String type, CaptureState state, int count) {
    }

    /** The JSON size of a batch sent (R-MET-4). */
    public void batchBytes(int bytes) {
    }

    /** The duration of a captured batch's send, whatever its route or outcome (R-MET-5). */
    public void send(long nanos) {
    }

    /** A send that did not succeed (R-MET-6). */
    public void sendFailed(Failure failure) {
    }

    /** A direct-send attempt by its origin and outcome (R-MET-32). */
    public void directSend(Origin origin, Outcome outcome) {
    }

    /** The wait for the race guard's lock, until taken or given up (R-MET-7). */
    public void lockWait(long nanos) {
    }

    /** The counts of the cluster's outbox as the node read them last; the gauges show {@code 0} before and on Keycloak 26.6 (R-MET-27). */
    public void outboxSummary(OutboxSummary summary) {
    }

    /** Entries written to the outbox (R-MET-27). */
    public void outboxWritten(int count) {
    }

    /** Entries that the relay sent and the proxy acknowledged (R-MET-27). */
    public void outboxSent(int count) {
    }

    /** Entries that became dead letters (R-MET-27). */
    public void outboxDeadLettered(int count) {
    }

    /** Entries that an administrator removed (R-MET-27). */
    public void outboxRemoved(int count) {
    }

    private static final class Active extends SwitchyardMetrics {

        private final Counter applied;
        private final Counter rejected;
        private final Map<String, Counter> skipped;
        private final Map<String, Map<CaptureState, Counter>> items = new HashMap<>();
        private final DistributionSummary batchBytes;
        private final Timer send;
        private final Map<Failure, Counter> failures = new EnumMap<>(Failure.class);
        private final Map<Origin, Map<Outcome, Counter>> directSends = new EnumMap<>(Origin.class);
        private final Timer lockWait;
        private final AtomicReference<OutboxSummary> outbox = new AtomicReference<>(OutboxSummary.EMPTY);
        private final Counter outboxWritten;
        private final Counter outboxSent;
        private final Counter outboxDeadLettered;
        private final Counter outboxRemoved;

        Active(MeterRegistry registry) {
            Gauge.builder(BUILD_INFO, () -> 1).tag("version", Switchyard.VERSION)
                    .description("The version of the Switchyard extension").register(registry);
            applied = applyBatches(registry, "applied");
            rejected = applyBatches(registry, "rejected");
            skipped = Map.of("user", skippedEvents(registry, "user"), "admin", skippedEvents(registry, "admin"));
            for (String type : TYPES.values()) {
                Map<CaptureState, Counter> perState = new EnumMap<>(CaptureState.class);
                for (CaptureState state : CaptureState.values()) {
                    perState.put(state, Counter.builder(CAPTURE_ITEMS).tag("type", type).tag("state", state.name())
                            .description("Items this node sends while recording, or would send while asleep").register(registry));
                }
                items.put(type, perState);
            }
            batchBytes = DistributionSummary.builder(BATCH_BYTES).baseUnit("bytes")
                    .description("The JSON size of the batches this node sends").register(registry);
            send = Timer.builder(SEND)
                    .serviceLevelObjectives(Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(200),
                            Duration.ofMillis(300), Duration.ofSeconds(1))
                    .description("The time of a captured batch's send on either route").register(registry);
            for (Failure failure : Failure.values()) {
                failures.put(failure, Counter.builder(SEND_FAILURES).tag("outcome", failure.tag())
                        .description("Sends of captured batches on either route that did not succeed").register(registry));
            }
            for (Origin origin : Origin.values()) {
                Map<Outcome, Counter> outcomes = new EnumMap<>(Outcome.class);
                for (Outcome outcome : Outcome.values()) {
                    outcomes.put(outcome, Counter.builder(DIRECT_SEND_ATTEMPTS).tag("origin", origin.tag()).tag("outcome", outcome.tag())
                            .description("Direct batch send attempts by this node").register(registry));
                }
                directSends.put(origin, outcomes);
            }
            lockWait = Timer.builder(LOCK_WAIT).description("The wait for the race guard's lock").register(registry);
            outboxWritten = outboxCounter(registry, OUTBOX_WRITTEN, "Entries this node wrote to its cluster's outbox");
            outboxSent = outboxCounter(registry, OUTBOX_SENT, "Outbox entries this node sent and the proxy acknowledged");
            outboxDeadLettered = outboxCounter(registry, OUTBOX_DEAD_LETTERED, "Outbox entries this node made dead letters");
            outboxRemoved = outboxCounter(registry, OUTBOX_REMOVED, "Outbox entries an administrator removed on this node");
            // R-MET-27: every node reads the same table, so the tag scope=cluster tells dashboards not to sum the nodes' values
            Gauge.builder(OUTBOX_ENTRIES, outbox, current -> current.get().pending()).tag("status", "pending").tag("scope", "cluster")
                    .description("Entries of the cluster's outbox, by status").register(registry);
            Gauge.builder(OUTBOX_ENTRIES, outbox, current -> current.get().deadLetters()).tag("status", "dead_letter").tag("scope", "cluster")
                    .description("Entries of the cluster's outbox, by status").register(registry);
            TimeGauge.builder(OUTBOX_OLDEST_AGE, outbox, TimeUnit.MILLISECONDS, current -> {
                Long oldest = current.get().oldestCreatedAt();
                return oldest == null ? 0 : Math.max(0, Time.currentTimeMillis() - oldest);
            }).tag("scope", "cluster").description("The age of the oldest entry of the cluster's outbox, 0 without one").register(registry);
            TimeGauge.builder(OUTBOX_OLDEST_PENDING_AGE, outbox, TimeUnit.MILLISECONDS, current -> {
                Long oldest = current.get().oldestPendingCreatedAt();
                return oldest == null ? 0 : Math.max(0, Time.currentTimeMillis() - oldest);
            }).tag("scope", "cluster").description("The age of the oldest pending entry of the cluster's outbox, 0 without one").register(registry);
        }

        private static Counter outboxCounter(MeterRegistry registry, String name, String description) {
            return Counter.builder(name).description(description).register(registry);
        }

        private static Counter applyBatches(MeterRegistry registry, String outcome) {
            return Counter.builder(APPLY_BATCHES).tag("outcome", outcome)
                    .description("Batches the proxy delivered to this node, by outcome").register(registry);
        }

        private static Counter skippedEvents(MeterRegistry registry, String kind) {
            return Counter.builder(SKIPPED_EVENTS).tag("kind", kind)
                    .description("Stored events of a type this Keycloak does not know, which the apply skipped").register(registry);
        }

        @Override
        public void applied(int status) {
            (status == 204 ? applied : rejected).increment();
        }

        @Override
        public void skippedEvent(String kind) {
            skipped.get(kind).increment();
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public void items(List<SwitchyardPayload> batch, CaptureState state) {
            batch.stream().collect(Collectors.groupingBy(item -> TYPES.get(item.getClass()), Collectors.counting()))
                    .forEach((type, count) -> items(type, state, count.intValue()));
        }

        @Override
        public void items(String type, CaptureState state, int count) {
            items.get(type).get(state).increment(count);
        }

        @Override
        public void batchBytes(int bytes) {
            batchBytes.record(bytes);
        }

        @Override
        public void send(long nanos) {
            send.record(Duration.ofNanos(nanos));
        }

        @Override
        public void sendFailed(Failure failure) {
            failures.get(failure).increment();
        }

        @Override
        public void directSend(Origin origin, Outcome outcome) {
            directSends.get(origin).get(outcome).increment();
        }

        @Override
        public void lockWait(long nanos) {
            lockWait.record(Duration.ofNanos(nanos));
        }

        @Override
        public void outboxSummary(OutboxSummary summary) {
            outbox.set(summary);
        }

        @Override
        public void outboxWritten(int count) {
            outboxWritten.increment(count);
        }

        @Override
        public void outboxSent(int count) {
            outboxSent.increment(count);
        }

        @Override
        public void outboxDeadLettered(int count) {
            outboxDeadLettered.increment(count);
        }

        @Override
        public void outboxRemoved(int count) {
            outboxRemoved.increment(count);
        }
    }
}
