// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.keycloak.common.Version;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.NodeReport.CacheCluster;
import org.keycloak.switchyard.common.NodeReport.View;
import org.keycloak.switchyard.spi.capture.NodeReporter.Membership;
import org.keycloak.switchyard.spi.capture.NodeReporter.Row;

class NodeReporterTest {

    private static final Membership MEMBER = new Membership("blue-0", "blue", new View("3", List.of("blue-0", "blue-1")));

    private static NodeReport report() {
        return new NodeReport(ClusterName.BLUE, "blue-0", CaptureState.RECORDING, 1000, null,
                new View(null, List.of("blue-0")), List.of(), null, 1);
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for the test");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void waitsForAnEarlierReportAndRejectsNewTriggers() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var events = new CopyOnWriteArrayList<String>();
        var reporter = new NodeReporter(NodeReporterTest::report, report -> {
            if (report.departing()) {
                events.add("departure");
            } else {
                entered.countDown();
                waitFor(release);
                events.add("report");
            }
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            reporter.trigger();
            waitFor(entered);
            var closing = pool.submit(() -> reporter.close());
            release.countDown();
            closing.get(3, TimeUnit.SECONDS);
            reporter.trigger();
            reporter.close();
            assertEquals(List.of("report", "departure"), events);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sendsDepartureWithinTheBoundWhenAReportIsBlocked() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var departed = new CountDownLatch(1);
        var reporter = new NodeReporter(NodeReporterTest::report, report -> {
            if (report.departing()) {
                departed.countDown();
            } else {
                entered.countDown();
                waitFor(release);
            }
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            reporter.trigger();
            waitFor(entered);
            var closing = pool.submit(() -> reporter.close());
            assertTrue(departed.await(3, TimeUnit.SECONDS));
            closing.get(1, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aFirstReportBuiltAfterCloseNeverStartsASend() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var built = new CountDownLatch(1);
        var sends = new AtomicInteger();
        var reporter = new NodeReporter(() -> {
            entered.countDown();
            waitFor(release);
            built.countDown();
            return report();
        }, report -> sends.incrementAndGet());
        var pool = Executors.newSingleThreadExecutor();
        try {
            reporter.trigger();
            waitFor(entered);
            pool.submit(() -> reporter.close()).get(3, TimeUnit.SECONDS);
            reporter.trigger();
            release.countDown();
            waitFor(built);
            reporter.awaitStopped(TimeUnit.SECONDS.toNanos(3));
            assertEquals(0, sends.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void groupsFreshRowsByCacheClusterAndIgnoresStaleOnes() {
        List<Row> rows = List.of(new Row("blue-1", "blue", 100L), new Row("blue-0", "blue", 95L), new Row("other-0", "other", 90L),
                new Row("gone-0", "other", 89L), new Row("old-0", "blue", null));

        assertEquals(List.of(new CacheCluster("blue", List.of("blue-0", "blue-1")), new CacheCluster("other", List.of("other-0"))),
                NodeReporter.cacheClusters(rows, 90, MEMBER));
    }

    @Test
    void reportsOnlyItsOwnCacheClusterWithoutFreshRowsOrTheColumn() {
        List<CacheCluster> own = List.of(new CacheCluster("blue", List.of("blue-0", "blue-1")));

        assertEquals(own, NodeReporter.cacheClusters(null, 90, MEMBER));
        assertEquals(own, NodeReporter.cacheClusters(List.of(new Row("old-0", "blue", 10L)), 90, MEMBER));
        assertEquals(List.of(), NodeReporter.cacheClusters(List.of(), 90, new Membership("local", null, new View(null, List.of("local")))));
    }

    // R-STA-9, R-STA-10: the proxy refuses a node of another release by this version
    @Test
    void theFactsCarryTheVersionOfTheExtensionsBuild() {
        NodeReport.Facts facts = NodeReporter.facts("key", 300, Map.of(), List.of(), 5_000);

        assertEquals(System.getProperty("switchyard.build-version"), facts.switchyardVersion());
        assertEquals(Version.VERSION, facts.keycloakVersion());
        assertEquals(5_000, facts.directApplyWindowMillis());
    }

    @Test
    void probesThePeerWhenTheRouteChangesAndWhileRecording() {
        assertTrue(NodeReporter.shouldProbePeer(CaptureState.SLEEPING, CaptureRoute.DIRECT, CaptureRoute.PROXY));
        assertTrue(NodeReporter.shouldProbePeer(CaptureState.RECORDING, CaptureRoute.DIRECT, CaptureRoute.DIRECT));
        assertFalse(NodeReporter.shouldProbePeer(CaptureState.SLEEPING, CaptureRoute.DIRECT, CaptureRoute.DIRECT));
    }

    @Test
    void aReportAnsweredLateIsSentOnceMore() {
        assertFalse(NodeReporter.resend(NodeReporter.LATE, false), "answered in time");
        assertTrue(NodeReporter.resend(NodeReporter.LATE.plusMillis(1), false), "answered late");
        assertFalse(NodeReporter.resend(Duration.ofSeconds(4), true), "the report sent once more, so a slow proxy gets no stream of reports");
    }
}
