// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.Time;
import org.keycloak.switchyard.common.DirectSendCounts.Origin;
import org.keycloak.switchyard.common.DirectSendCounts.Outcome;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.outbox.NoOutbox;

class SwitchyardMetricsTest {

    /** R-MET-19: Micrometer's global registry has no registries while Keycloak's metrics are off. */
    @Test
    void noOpWithoutARegistry() {
        CompositeMeterRegistry global = new CompositeMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(global);

        assertSame(SwitchyardMetrics.NONE, metrics);
        metrics.applied(204);
        metrics.skippedEvent("user");
        assertEquals(0, global.getMeters().size());
    }

    /** R-MET-19: every meter with its fixed tags is there before the first count. */
    @Test
    void metersFromTheStart() {
        MeterRegistry registry = new SimpleMeterRegistry();
        CompositeMeterRegistry global = new CompositeMeterRegistry();
        global.add(registry);

        assertNotSame(SwitchyardMetrics.NONE, SwitchyardMetrics.of(global));
        assertEquals(1, registry.get(SwitchyardMetrics.BUILD_INFO).tag("version", Switchyard.VERSION).gauge().value());
        for (String outcome : new String[] {"applied", "rejected"}) {
            assertEquals(0, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", outcome).counter().count());
        }
        for (String kind : new String[] {"user", "admin"}) {
            assertEquals(0, registry.get(SwitchyardMetrics.SKIPPED_EVENTS).tag("kind", kind).counter().count());
        }
        assertEquals(13 * 2, registry.find(SwitchyardMetrics.CAPTURE_ITEMS).counters().size(), "every item type in both capture states");
        assertEquals(0, registry.get(SwitchyardMetrics.CAPTURE_ITEMS).tag("type", "USER_SESSIONS").tag("state", "SLEEPING").counter().count());
        for (SwitchyardMetrics.Failure failure : SwitchyardMetrics.Failure.values()) {
            assertEquals(0, registry.get(SwitchyardMetrics.SEND_FAILURES).tag("outcome", failure.tag()).counter().count());
        }
        for (Origin origin : Origin.values()) {
            for (Outcome outcome : Outcome.values()) {
                assertEquals(0, registry.get(SwitchyardMetrics.DIRECT_SEND_ATTEMPTS).tag("origin", origin.tag()).tag("outcome", outcome.tag()).counter().count());
            }
        }
        assertEquals(0, registry.get(SwitchyardMetrics.BATCH_BYTES).summary().count());
        assertEquals(0, registry.get(SwitchyardMetrics.SEND).timer().count());
        // R-MET-5: the six fixed buckets
        assertEquals(List.of(0.025, 0.05, 0.1, 0.2, 0.3, 1.0), Arrays.stream(registry.get(SwitchyardMetrics.SEND).timer().takeSnapshot().histogramCounts())
                .map(bucket -> bucket.bucket(TimeUnit.SECONDS)).toList());
        assertEquals(0, registry.get(SwitchyardMetrics.LOCK_WAIT).timer().count());
    }

    /** R-MET-8: a 204 counts as applied, every other answer as rejected. */
    @Test
    void countsTheApplyOutcomes() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);

        metrics.applied(204);
        metrics.applied(422);
        metrics.applied(400);
        metrics.skippedEvent("admin");

        assertEquals(1, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", "applied").counter().count());
        assertEquals(2, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", "rejected").counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.SKIPPED_EVENTS).tag("kind", "admin").counter().count());
    }

    /** R-MET-27: every meter from the start, the gauges at 0 until the relay reads the counts, tagged as the cluster's. */
    @Test
    void outboxMeters() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);
        for (String name : List.of(SwitchyardMetrics.OUTBOX_WRITTEN, SwitchyardMetrics.OUTBOX_SENT, SwitchyardMetrics.OUTBOX_DEAD_LETTERED,
                SwitchyardMetrics.OUTBOX_REMOVED)) {
            assertEquals(0, registry.get(name).counter().count(), name);
        }
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_ENTRIES).tag("status", "pending").tag("scope", "cluster").gauge().value());
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_AGE).tag("scope", "cluster").timeGauge().value(TimeUnit.SECONDS));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).tag("scope", "cluster").timeGauge().value(TimeUnit.SECONDS));

        metrics.outboxSummary(new OutboxSummary(3, 1, Time.currentTimeMillis() - 60_000, Time.currentTimeMillis() - 30_000));
        assertEquals(3, registry.get(SwitchyardMetrics.OUTBOX_ENTRIES).tag("status", "pending").tag("scope", "cluster").gauge().value());
        assertEquals(1, registry.get(SwitchyardMetrics.OUTBOX_ENTRIES).tag("status", "dead_letter").tag("scope", "cluster").gauge().value());
        double age = registry.get(SwitchyardMetrics.OUTBOX_OLDEST_AGE).timeGauge().value(TimeUnit.SECONDS);
        assertEquals(60, age, 5);
        assertEquals(30, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).timeGauge().value(TimeUnit.SECONDS), 5);
        metrics.outboxSummary(new OutboxSummary(0, 1, Time.currentTimeMillis() - 60_000, null));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).timeGauge().value(TimeUnit.SECONDS));
        metrics.outboxSummary(NoOutbox.INSTANCE.summary(null));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_AGE).timeGauge().value(TimeUnit.SECONDS));
        assertEquals(0, registry.get(SwitchyardMetrics.OUTBOX_OLDEST_PENDING_AGE).timeGauge().value(TimeUnit.SECONDS));

        metrics.outboxWritten(4);
        metrics.outboxSent(3);
        metrics.outboxDeadLettered(1);
        metrics.outboxRemoved(2);
        assertEquals(4, registry.get(SwitchyardMetrics.OUTBOX_WRITTEN).counter().count());
        assertEquals(3, registry.get(SwitchyardMetrics.OUTBOX_SENT).counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.OUTBOX_DEAD_LETTERED).counter().count());
        assertEquals(2, registry.get(SwitchyardMetrics.OUTBOX_REMOVED).counter().count());
    }
}
