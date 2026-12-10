// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.DirectSendCounts.Origin;
import org.keycloak.switchyard.common.DirectSendCounts.Outcome;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;

/** The node reports and their endpoint (R-CAP-12, R-CAP-15, D-171). */
@QuarkusTest
class NodeReportsTest {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static NodeReport report(ClusterName cluster, String node, long sentAt, CaptureState state) {
        return new NodeReport(cluster, node, state, 1000L, "kc", new NodeReport.View("v1", List.of(node)), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), sentAt);
    }

    private final MutableClock clock = new MutableClock();
    private final NodeReports unit = new NodeReports(clock);

    @Test
    void storesAndReplacesPerNode() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.SLEEPING));
        unit.put(report(ClusterName.BLUE, "n2", 10, CaptureState.SLEEPING));
        clock.now = clock.now.plusSeconds(1);
        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));

        var entries = unit.reports(ClusterName.BLUE);
        assertEquals(2, entries.size());
        assertEquals(CaptureState.RECORDING, entries.get(0).report().captureState());
        assertEquals(clock.now, entries.get(0).receivedAt());
        assertEquals(10, entries.get(0).previousReport().sentAt());
        assertEquals(clock.now.minusSeconds(1), entries.get(0).previousReport().receivedAt());
        assertEquals(CaptureState.SLEEPING, entries.get(1).report().captureState());
    }

    @Test
    void ignoresAnOlderReport() {
        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.SLEEPING));

        assertEquals(CaptureState.RECORDING, unit.reports(ClusterName.BLUE).get(0).report().captureState());
    }

    @Test
    void separatesClusters() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.RECORDING));
        unit.put(report(ClusterName.GREEN, "n1", 10, CaptureState.SLEEPING));

        assertEquals(1, unit.reports(ClusterName.BLUE).size());
        assertEquals(CaptureState.SLEEPING, unit.reports(ClusterName.GREEN).get(0).report().captureState());
    }

    @Test
    void nodeIsSilentAfterTwoRefreshIntervals() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.RECORDING));

        clock.now = clock.now.plus(2000, ChronoUnit.MILLIS);
        assertFalse(unit.reports(ClusterName.BLUE).get(0).silent());
        clock.now = clock.now.plus(1, ChronoUnit.MILLIS);
        assertTrue(unit.reports(ClusterName.BLUE).get(0).silent());

        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));
        assertFalse(unit.reports(ClusterName.BLUE).get(0).silent());
    }

    private static NodeReport viewed(String node, String cache, String viewId, List<String> members, CaptureState state, List<NodeReport.CacheCluster> shared) {
        return new NodeReport(ClusterName.BLUE, node, state, 1000L, cache, new NodeReport.View(viewId, members), shared,
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1);
    }

    @Test
    void summaryCountsRecordingOtherStateAndNotReportingMembers() {
        var members = List.of("n1", "n2", "n3");
        unit.put(viewed("n1", "kc", "v1", members, CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v1", members, CaptureState.SLEEPING, List.of()));

        var summary = unit.summary(ClusterName.BLUE).get(0);
        assertEquals("kc", summary.name());
        assertEquals(3, summary.members());
        assertEquals(1, summary.recording());
        assertEquals(List.of("n3"), summary.notReporting());
        assertEquals(List.of("n2"), summary.otherState());
        assertTrue(summary.reporting());
        assertFalse(summary.split());
        assertEquals(List.of(new CacheClusterSummary.View("v1", members, List.of("n1", "n2"))), summary.views());
        assertTrue(unit.summary(ClusterName.GREEN).isEmpty());
    }

    @Test
    void summaryShowsDifferentViewsOfOneCacheClusterAsSplit() {
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v2", List.of("n2"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("m1", "other", "w1", List.of("m1"), CaptureState.RECORDING, List.of()));

        var summaries = unit.summary(ClusterName.BLUE);
        assertEquals(List.of("kc", "other"), summaries.stream().map(CacheClusterSummary::name).toList());
        assertTrue(summaries.get(0).split());
        assertEquals(2, summaries.get(0).views().size());
        assertFalse(summaries.get(1).split());
    }

    @Test
    void aNodeOutsideEveryLiveViewIsEvictedButAMemberStaysAsNotReporting() {
        unit.put(viewed("n1", "kc", "v1", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v1", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("gone", "kc", "v1", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("left", "kc", "v1", List.of("n1", "n2", "left"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n2", "kc", "v2", List.of("n1", "n2", "gone"), CaptureState.RECORDING, List.of()));

        var summary = unit.summary(ClusterName.BLUE).get(0);
        assertEquals(List.of("gone"), summary.notReporting());
        assertEquals(List.of("gone", "n1", "n2"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
    }

    @Test
    void aSilentCacheClusterStaysUnlessTheDatabaseNoLongerListsIt() {
        var shared = List.of(new NodeReport.CacheCluster("kc", List.of("n1")), new NodeReport.CacheCluster("old", List.of("o1")));
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, shared));
        unit.put(viewed("o1", "old", "w1", List.of("o1"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, shared));
        clock.now = clock.now.plusMillis(1500);

        var old = unit.summary(ClusterName.BLUE).get(1);
        assertEquals("old", old.name());
        assertFalse(old.reporting());
        assertEquals(List.of("o1"), old.notReporting());

        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of(new NodeReport.CacheCluster("kc", List.of("n1")))));
        assertEquals(List.of("kc"), unit.summary(ClusterName.BLUE).stream().map(CacheClusterSummary::name).toList());
        assertEquals(1, unit.reports(ClusterName.BLUE).size());
    }

    @Test
    void aSilentNodeWithoutACacheClusterIsEvictedOnceAnotherNodeOfTheClusterReports() {
        unit.put(viewed("before-restart", null, null, List.of("before-restart"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(2500);
        assertEquals(List.of("before-restart"), unit.summary(ClusterName.BLUE).get(0).notReporting());

        unit.put(viewed("after-restart", null, null, List.of("after-restart"), CaptureState.RECORDING, List.of()));
        var summaries = unit.summary(ClusterName.BLUE);
        assertEquals(1, summaries.size());
        assertEquals(1, summaries.get(0).recording());
        assertEquals(List.of("after-restart"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
    }

    @Test
    void aNodeRestartedUnderANewNameIsRemovedByTheNextReportWithoutASummary() {
        unit.put(viewed("pod-1", "kc", "v1", List.of("pod-1", "pod-2"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("pod-2", "kc", "v1", List.of("pod-1", "pod-2"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("pod-2", "kc", "v1", List.of("pod-1", "pod-2"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("pod-2", "kc", "v2", List.of("pod-2", "pod-3"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("pod-3", "kc", "v2", List.of("pod-2", "pod-3"), CaptureState.RECORDING, List.of()));

        assertEquals(List.of("pod-2", "pod-3"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
    }

    @Test
    void summaryChangesNoReportAndReturnsTheSameTwice() {
        unit.put(viewed("before-restart", null, null, List.of("before-restart"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("left", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING, List.of()));
        clock.now = clock.now.plusMillis(1500);
        var before = unit.reports(ClusterName.BLUE);

        var first = unit.summary(ClusterName.BLUE);
        assertEquals(before, unit.reports(ClusterName.BLUE));
        assertEquals(first, unit.summary(ClusterName.BLUE));
        assertEquals(before, unit.reports(ClusterName.BLUE));
        assertEquals(List.of("kc"), first.stream().map(CacheClusterSummary::name).toList());
    }

    @Test
    void aCacheClusterOfTheDatabaseWithoutAReportIsNeverReported() {
        unit.put(viewed("n1", "kc", "v1", List.of("n1"), CaptureState.RECORDING,
                List.of(new NodeReport.CacheCluster("kc", List.of("n1")), new NodeReport.CacheCluster("silent", List.of("s2", "s1")))));

        var never = unit.summary(ClusterName.BLUE).get(1);
        assertEquals("silent", never.name());
        assertFalse(never.reporting());
        assertEquals(2, never.members());
        assertEquals(List.of("s1", "s2"), never.notReporting());
        assertTrue(never.views().isEmpty());
        assertTrue(never.hasNodesNotRecording());
    }

    private static NodeReport counting(ClusterName cluster, String node, UUID incarnation, long sequence, long live, long relay, CaptureState state) {
        var counts = List.of(new DirectSendCounts.Count(Origin.LIVE, Outcome.ACKNOWLEDGED, live), new DirectSendCounts.Count(Origin.OUTBOX_RELAY, Outcome.FAILURE, relay));
        return new NodeReport(cluster, node, state, 1000L, "kc", new NodeReport.View("v1", List.of("n1", "n2")), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1).withDirectSends(new DirectSendCounts(incarnation, sequence, counts));
    }

    private static NodeReport counting(ClusterName cluster, String node, UUID incarnation, long sequence, long live, long relay) {
        return counting(cluster, node, incarnation, sequence, live, relay, CaptureState.RECORDING);
    }

    private static long total(NodeReports.DirectTotals totals, Origin origin, Outcome outcome) {
        return totals.counts().stream().filter(c -> c.origin() == origin && c.outcome() == outcome).findFirst().orElseThrow().attempts();
    }

    private static long live(NodeReports.DirectTotals totals) {
        return total(totals, Origin.LIVE, Outcome.ACKNOWLEDGED);
    }

    @Test
    void departureRemovesOnlyTheMatchingIncarnationAndCountsItsFinalAttemptsOnce() {
        var old = UUID.randomUUID();
        var current = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", old, 1, 0, 0));
        unit.put(counting(ClusterName.BLUE, "n1", current, 1, 10, 0).withSentAt(2));

        unit.depart(counting(ClusterName.BLUE, "n1", old, 2, 20, 0).asDeparture());
        assertEquals(current, unit.reports(ClusterName.BLUE).get(0).report().directSends().incarnation());
        assertEquals(0, live(unit.directTotals(ClusterName.BLUE)));

        var departure = counting(ClusterName.BLUE, "n1", current, 2, 14, 2).asDeparture();
        unit.depart(departure);
        unit.depart(departure);
        assertTrue(unit.reports(ClusterName.BLUE).isEmpty());
        assertEquals(4, live(unit.directTotals(ClusterName.BLUE)));
        assertEquals(2, total(unit.directTotals(ClusterName.BLUE), Origin.OUTBOX_RELAY, Outcome.FAILURE));
    }

    @Test
    void departureDoesNotRemoveAnotherClusterOrHideAnExpectedMember() {
        var departing = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", departing, 1, 0, 0));
        unit.put(counting(ClusterName.GREEN, "n1", departing, 1, 0, 0));
        unit.put(viewed("n2", "kc", "v1", List.of("n1", "n2"), CaptureState.RECORDING, List.of()));

        unit.depart(counting(ClusterName.BLUE, "n1", departing, 2, 0, 0).asDeparture());

        assertEquals(List.of("n2"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
        assertEquals(List.of("n1"), unit.summary(ClusterName.BLUE).get(0).notReporting());
        assertEquals(1, unit.reports(ClusterName.GREEN).size());
    }

    // R-STA-34
    @Test
    void directTotalsStartAtZeroForEveryOriginAndOutcome() {
        var totals = unit.directTotals(ClusterName.BLUE);

        assertEquals(Origin.values().length * Outcome.values().length, totals.counts().size());
        assertTrue(totals.counts().stream().allMatch(c -> c.attempts() == 0));
        assertEquals(List.of(NodeReports.Incomplete.NO_REPORTS), totals.incomplete());
    }

    @Test
    void theFirstReportIsABaselineAndLaterOnesAddTheDifference() {
        var incarnation = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 5, 40, 7));
        assertEquals(0, live(unit.directTotals(ClusterName.BLUE)));

        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 6, 43, 7));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 7, 44, 9));

        var totals = unit.directTotals(ClusterName.BLUE);
        assertEquals(4, live(totals));
        assertEquals(2, total(totals, Origin.OUTBOX_RELAY, Outcome.FAILURE));
        assertEquals(0, total(totals, Origin.RESYNC, Outcome.TIMEOUT));
    }

    @Test
    void aDuplicateOrReorderedReportAddsNothing() {
        var incarnation = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 1, 10, 0));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 3, 15, 0));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 3, 15, 0));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 2, 12, 0));
        assertEquals(5, live(unit.directTotals(ClusterName.BLUE)));

        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 4, 16, 0));
        assertEquals(6, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void aReportSentEarlierByTheClockStillCountsByItsSequence() {
        var incarnation = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 1, 0, 0).withSentAt(100));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 2, 3, 0).withSentAt(50));

        assertEquals(3, live(unit.directTotals(ClusterName.BLUE)));
        assertEquals(100, unit.reports(ClusterName.BLUE).get(0).report().sentAt());
    }

    @Test
    void aCountThatShrinksOrIsMissingDoesNotDecreaseTheTotal() {
        var incarnation = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 1, 10, 4));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 2, 14, 4));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 3, 2, 4));
        unit.put(viewed("n1", "kc", "v1", List.of("n1", "n2"), CaptureState.RECORDING, List.of())
                .withDirectSends(new DirectSendCounts(incarnation, 4, List.of())));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 5, 15, 4));

        assertEquals(5, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void aRestartedNodeWithTheSameNameStartsANewBaselineAndKeepsTheTotal() {
        unit.put(counting(ClusterName.BLUE, "n1", UUID.randomUUID(), 1, 100, 0));
        unit.put(counting(ClusterName.BLUE, "n1", UUID.randomUUID(), 1, 100, 0).withSentAt(2));
        var second = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", second, 1, 2, 0).withSentAt(3));
        assertEquals(0, live(unit.directTotals(ClusterName.BLUE)));

        unit.put(counting(ClusterName.BLUE, "n1", second, 2, 5, 0).withSentAt(4));

        assertEquals(3, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void theTotalsOfSourceClustersAreSeparate() {
        var blue = UUID.randomUUID();
        var green = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", blue, 1, 0, 0));
        unit.put(counting(ClusterName.BLUE, "n1", blue, 2, 4, 0));
        unit.put(counting(ClusterName.GREEN, "n1", green, 1, 0, 0));
        unit.put(counting(ClusterName.GREEN, "n1", green, 2, 9, 0));

        assertEquals(4, live(unit.directTotals(ClusterName.BLUE)));
        assertEquals(9, live(unit.directTotals(ClusterName.GREEN)));
    }

    @Test
    void anIncarnationIsCountedOnceAcrossNodesOfOneCluster() {
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", a, 1, 0, 0));
        unit.put(counting(ClusterName.BLUE, "n2", b, 1, 0, 0));
        unit.put(counting(ClusterName.BLUE, "n1", a, 2, 3, 0));
        unit.put(counting(ClusterName.BLUE, "n2", b, 2, 4, 0));

        assertEquals(7, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void concurrentReportsOfDifferentNodesAreAllCounted() throws Exception {
        int nodes = 8;
        int steps = 200;
        var incarnations = new UUID[nodes];
        for (int i = 0; i < nodes; i++) {
            incarnations[i] = UUID.randomUUID();
            unit.put(counting(ClusterName.BLUE, "c" + i, incarnations[i], 0, 0, 0));
        }
        var pool = Executors.newFixedThreadPool(nodes);
        var start = new CountDownLatch(1);
        try {
            for (int i = 0; i < nodes; i++) {
                int node = i;
                pool.submit(() -> {
                    start.await();
                    for (int step = 1; step <= steps; step++) {
                        unit.put(counting(ClusterName.BLUE, "c" + node, incarnations[node], step, step, 0));
                    }
                    return null;
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals((long) nodes * steps, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void concurrentReportsOfOneIncarnationCountEachAttemptOnce() throws Exception {
        var incarnation = UUID.randomUUID();
        int threads = 8;
        int steps = 300;
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 0, 0, 0));
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    start.await();
                    for (int step = 1; step <= steps; step++) {
                        unit.put(counting(ClusterName.BLUE, "n1", incarnation, step, step, 0));
                    }
                    return null;
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
        }
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(steps, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void aRemovedNodeKeepsItsTotalAndALateReportCountsNothingTwice() {
        var gone = UUID.randomUUID();
        var staying = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", gone, 1, 0, 0));
        unit.put(counting(ClusterName.BLUE, "n1", gone, 2, 5, 0));
        clock.now = clock.now.plusSeconds(10);
        // n2 is the only live node and its view no longer lists n1, so n1's stored report is removed
        unit.put(viewed("n2", "kc", "v2", List.of("n2"), CaptureState.RECORDING, List.of())
                .withDirectSends(new DirectSendCounts(staying, 1, List.of(new DirectSendCounts.Count(Origin.LIVE, Outcome.ACKNOWLEDGED, 1)))));
        assertEquals(List.of("n2"), unit.reports(ClusterName.BLUE).stream().map(e -> e.report().nodeName()).toList());
        assertEquals(5, live(unit.directTotals(ClusterName.BLUE)));

        unit.put(counting(ClusterName.BLUE, "n1", gone, 2, 5, 0));
        assertEquals(5, live(unit.directTotals(ClusterName.BLUE)));
        unit.put(counting(ClusterName.BLUE, "n1", gone, 3, 6, 0));
        assertEquals(6, live(unit.directTotals(ClusterName.BLUE)));
    }

    @Test
    void theLimitOfCheckpointsKeepsKnownIncarnationsAndMarksTheTotalsIncomplete() {
        var limited = new NodeReports(clock, 2);
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        var c = UUID.randomUUID();
        limited.put(counting(ClusterName.BLUE, "n1", a, 1, 0, 0));
        limited.put(counting(ClusterName.BLUE, "n2", b, 1, 0, 0));
        assertFalse(limited.directTotals(ClusterName.BLUE).incomplete().contains(NodeReports.Incomplete.CHECKPOINT_LIMIT));

        limited.put(counting(ClusterName.BLUE, "n3", c, 1, 0, 0));
        limited.put(counting(ClusterName.BLUE, "n3", c, 2, 50, 0));
        limited.put(counting(ClusterName.BLUE, "n1", a, 2, 2, 0));
        limited.put(counting(ClusterName.BLUE, "n2", b, 2, 3, 0));

        var totals = limited.directTotals(ClusterName.BLUE);
        assertEquals(5, live(totals));
        assertTrue(totals.incomplete().contains(NodeReports.Incomplete.CHECKPOINT_LIMIT));
        assertFalse(limited.directTotals(ClusterName.GREEN).incomplete().contains(NodeReports.Incomplete.CHECKPOINT_LIMIT));

        limited.put(counting(ClusterName.GREEN, "g1", UUID.randomUUID(), 1, 0, 0));
        assertFalse(limited.directTotals(ClusterName.GREEN).incomplete().contains(NodeReports.Incomplete.CHECKPOINT_LIMIT));
    }

    @Test
    void theTotalsSurviveSleepingAndSilenceAndAProxyRestartResetsThem() {
        var incarnation = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 1, 0, 0));
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 2, 6, 0, CaptureState.SLEEPING));
        clock.now = clock.now.plusSeconds(3600);
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 3, 8, 0, CaptureState.SLEEPING));

        assertEquals(8, live(unit.directTotals(ClusterName.BLUE)));

        var restarted = new NodeReports(clock);
        restarted.put(counting(ClusterName.BLUE, "n1", incarnation, 4, 9, 0));
        assertEquals(0, live(restarted.directTotals(ClusterName.BLUE)));
    }

    @Test
    void theTotalsSayWhyTheyAreIncomplete() {
        var incarnation = UUID.randomUUID();
        unit.put(counting(ClusterName.BLUE, "n1", incarnation, 1, 0, 0));
        assertEquals(List.of(NodeReports.Incomplete.MISSING_NODES), unit.directTotals(ClusterName.BLUE).incomplete());

        unit.put(viewed("n2", "kc", "v1", List.of("n1", "n2"), CaptureState.RECORDING, List.of()));
        assertEquals(List.of(NodeReports.Incomplete.UNSUPPORTED_NODES), unit.directTotals(ClusterName.BLUE).incomplete());

        unit.put(counting(ClusterName.BLUE, "n2", UUID.randomUUID(), 1, 0, 0));
        assertTrue(unit.directTotals(ClusterName.BLUE).complete());

        clock.now = clock.now.plusSeconds(5);
        assertEquals(List.of(NodeReports.Incomplete.SILENT_NODES), unit.directTotals(ClusterName.BLUE).incomplete());
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    NodeReports reports;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> post(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/nodes")).POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    private boolean stored(String node) {
        return reports.reports(ClusterName.BLUE).stream().anyMatch(e -> e.report().nodeName().equals(node));
    }

    @Test
    void answers401WithoutTheCorrectSecretAndKeepsNothing() throws Exception {
        String body = mapper.writeValueAsString(report(ClusterName.BLUE, "http-unauth", 1, CaptureState.RECORDING));

        assertEquals(401, post(body, null).statusCode());
        assertEquals(401, post(body, "Bearer wrong-secret-wrong-secret-wrong-secret").statusCode());
        assertFalse(stored("http-unauth"));
    }

    @Test
    void answers400ForInvalidReports() throws Exception {
        assertEquals(400, post("not json", SECRET).statusCode());
        assertEquals(400, post("{}", SECRET).statusCode());
        var blank = mapper.writeValueAsString(report(ClusterName.BLUE, " ", 1, CaptureState.RECORDING));
        assertEquals(400, post(blank, SECRET).statusCode());
        var noInterval = mapper.writeValueAsString(report(ClusterName.BLUE, "http-bad", 1, CaptureState.RECORDING)).replace("\"refreshIntervalMillis\":1000", "\"refreshIntervalMillis\":0");
        assertEquals(400, post(noInterval, SECRET).statusCode());
        assertFalse(stored("http-bad"));
    }

    @Test
    void storesAReportWithTheSecret() throws Exception {
        var response = post(mapper.writeValueAsString(report(ClusterName.BLUE, "http-ok", 1, CaptureState.RECORDING)), SECRET);

        assertEquals(204, response.statusCode());
        assertTrue(stored("http-ok"));
    }

    @Test
    void departureRequiresAuthenticationAndAProcessIncarnation() throws Exception {
        var node = "http-departure";
        var normal = counting(ClusterName.BLUE, node, UUID.randomUUID(), 1, 0, 0);
        assertEquals(204, post(mapper.writeValueAsString(normal), SECRET).statusCode());
        var departure = mapper.writeValueAsString(normal.asDeparture());

        assertEquals(401, post(departure, null).statusCode());
        assertEquals(401, post(departure, "Bearer wrong-secret-wrong-secret-wrong-secret").statusCode());
        assertEquals(400, post(mapper.writeValueAsString(report(ClusterName.BLUE, node, 2, CaptureState.RECORDING).asDeparture()), SECRET).statusCode());
        assertTrue(stored(node));
        assertEquals(204, post(departure, SECRET).statusCode());
        assertEquals(204, post(departure, SECRET).statusCode());
        assertFalse(stored(node));
    }
}
