// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DatabaseFacts;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.Preflight.Check;
import org.keycloak.switchyard.proxy.Preflight.ClusterFacts;
import org.keycloak.switchyard.proxy.Preflight.Inputs;
import org.keycloak.switchyard.proxy.Preflight.Status;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.freeze.WriteRules;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Each check of the preflight with each status from the reports and facts it reads (R-PRE-2 … R-PRE-4, R-PRE-6, R-PRE-7, R-PRE-9, DV-2),
 * and the refusals of a version mismatch on a wake, a cutover and a batch (R-STA-10, R-PRE-1).
 */
@QuarkusTest
@TestProfile(ManagementLogTest.Profile.class)
class PreflightTest {

    private static final int BLUE_PORT = 19097;
    private static final int GREEN_PORT = 19098;
    private static final String PROXY = "1.0.0";
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final List<String> TESTED = List.of("26.6", "26.7", "26.8");

    // the checks as pure functions

    private static NodeReport.Facts facts(String keycloak, String keyId, long dispatchTimeout, Map<String, List<String>> providers, List<String> bypassed) {
        return new NodeReport.Facts(PROXY, keycloak, keyId, dispatchTimeout, providers, bypassed);
    }

    private static NodeReport.Facts facts() {
        return facts("26.6.4", "key", 300, Map.of("user", List.of("jpa", "switchyard"), "singleUseObject", List.of("infinispan", "switchyard")), List.of());
    }

    private static NodeReports.Entry node(ClusterName cluster, String name, CaptureState state, List<String> view, NodeReport.Facts facts, long sentAt, long tookMillis) {
        var report = new NodeReport(cluster, name, state, 60_000, cluster + "-kc", new NodeReport.View("v1", view), List.of(), facts, sentAt);
        return new NodeReports.Entry(report, NOW, tookMillis, false);
    }

    private static NodeReports.Entry node(ClusterName cluster, String name) {
        return node(cluster, name, CaptureState.RECORDING, List.of(name), facts(), NOW.toEpochMilli(), 0);
    }

    private static ClusterFacts healthy(ClusterName cluster, String name) {
        var nodes = List.of(node(cluster, name));
        return new ClusterFacts(true, null, PROXY, "26.6.4", nodes, summaries(nodes), new DatabaseFacts("PostgreSQL", "17", List.of()));
    }

    private static List<CacheClusterSummary> summaries(List<NodeReports.Entry> nodes) {
        var members = nodes.stream().map(e -> e.report().nodeName()).sorted().toList();
        long recording = nodes.stream().filter(e -> e.report().captureState() == CaptureState.RECORDING).count();
        var other = nodes.stream().filter(e -> e.report().captureState() != CaptureState.RECORDING).map(e -> e.report().nodeName()).sorted().toList();
        return List.of(new CacheClusterSummary("kc", members.size(), (int) recording, false, true,
                List.of(new CacheClusterSummary.View("v1", members, members)), List.of(), other));
    }

    private static Inputs inputs(CaptureState desired, ClusterFacts blue, ClusterFacts green) {
        var clusters = new EnumMap<ClusterName, ClusterFacts>(ClusterName.class);
        clusters.put(ClusterName.BLUE, blue);
        clusters.put(ClusterName.GREEN, green);
        return new Inputs(PROXY, desired, Duration.ofMillis(200), TESTED, NOW, clusters);
    }

    private static List<Check> evaluate(ClusterFacts blue, ClusterFacts green) {
        return Preflight.evaluate(inputs(CaptureState.RECORDING, blue, green));
    }

    private static ClusterFacts with(ClusterFacts base, List<NodeReports.Entry> nodes) {
        return new ClusterFacts(base.ready(), base.notReadyProblem(), base.switchyardVersion(), base.keycloakVersion(), nodes, summaries(nodes), base.database());
    }

    private static ClusterFacts with(ClusterFacts base, DatabaseFacts database) {
        return new ClusterFacts(base.ready(), base.notReadyProblem(), base.switchyardVersion(), base.keycloakVersion(), base.nodes(), base.cacheClusters(), database);
    }

    private static List<Check> of(List<Check> checks, StatusCode code) {
        return checks.stream().filter(c -> c.code() == code).toList();
    }

    private static Check only(List<Check> checks, StatusCode code, Status status) {
        var found = of(checks, code);
        assertEquals(1, found.size(), found.toString());
        assertEquals(status, found.get(0).status(), found.toString());
        return found.get(0);
    }

    private static void assertOk(List<Check> checks, StatusCode code) {
        var found = of(checks, code);
        assertEquals(1, found.size(), found.toString());
        assertEquals(Status.OK, found.get(0).status(), found.toString());
        assertEquals(null, found.get(0).next());
    }

    private static void assertWarnWithStep(Check check, ClusterName cluster) {
        assertEquals(Status.WARN, check.status());
        assertEquals(cluster, check.cluster());
        assertNotNull(check.detail());
        assertFalse(check.next().isBlank());
    }

    @Test
    void aHealthyDeploymentPassesEveryCheck() {
        var checks = evaluate(healthy(ClusterName.BLUE, "blue-1"), healthy(ClusterName.GREEN, "green-1"));
        assertEquals(Set.of(StatusCode.SPILL_SPACE_LOW, StatusCode.VERSION_MISMATCH, StatusCode.NODE_NOT_RECORDING, StatusCode.CLUSTER_NOT_READY, StatusCode.KEY_ID_DIFFERS,
                StatusCode.CLUSTERS_SHARE_MEMBER, StatusCode.CLOCK_DIFFERS, StatusCode.UNTESTED_VERSION, StatusCode.DISPATCH_TIMEOUT_TOO_SHORT,
                StatusCode.CUSTOM_PROVIDER, StatusCode.WRAPPER_BYPASSED, StatusCode.DATABASE_NOT_TESTED, StatusCode.USER_MANAGED_ACCESS,
                StatusCode.WORKFLOW_ACROSS_SWITCH, StatusCode.PREFLIGHT_UNREADABLE, StatusCode.UNKNOWN_WRITES, StatusCode.CUSTOM_ENDPOINT,
                StatusCode.SSF_POLL_STREAM, StatusCode.OUTBOX), checks.stream().map(Check::code).collect(Collectors.toSet()));
        assertTrue(checks.stream().allMatch(c -> c.status() == Status.OK), checks.toString());
        assertEquals(20, checks.size());
    }

    @Test
    void theOutboxIsReportedPerClusterByItsKeycloakVersion() {
        // R-PRE-18
        var old = new ClusterFacts(true, null, PROXY, "26.6.4", healthy(ClusterName.BLUE, "blue-1").nodes(), List.of(), null);
        var current = new ClusterFacts(true, null, PROXY, "26.8.2", healthy(ClusterName.GREEN, "green-1").nodes(), List.of(), null);
        var found = of(evaluate(old, current), StatusCode.OUTBOX);
        assertEquals(2, found.size(), found.toString());
        assertEquals(ClusterName.BLUE, found.get(0).cluster());
        assertEquals(Status.OK, found.get(0).status());
        assertTrue(found.get(0).detail().contains("26.6.4") && found.get(0).detail().contains("no outbox table") && found.get(0).detail().contains("only logged"), found.get(0).detail());
        assertEquals(ClusterName.GREEN, found.get(1).cluster());
        assertEquals(Status.OK, found.get(1).status());
        assertTrue(found.get(1).detail().contains("26.8.2") && found.get(1).detail().contains("waits in Keycloak's outbox table"), found.get(1).detail());
        assertEquals(null, found.get(1).next());
    }

    @Test
    void theOutboxStartsWithKeycloak26_7AndSaysNothingWithoutAVersion() {
        // R-PRE-18
        for (var entry : Map.of("26.7.0", true, "26.10.1", true, "27.0.0", true, "26.6.9", false).entrySet()) {
            var cluster = new ClusterFacts(true, null, PROXY, entry.getKey(), List.of(), List.of(), null);
            var detail = of(evaluate(cluster, cluster), StatusCode.OUTBOX).get(0).detail();
            assertEquals(entry.getValue(), detail.contains("waits in Keycloak's outbox table"), entry.getKey() + ": " + detail);
        }
        var unknown = new ClusterFacts(false, "it does not answer", null, null, List.of(), List.of(), null);
        var found = of(evaluate(unknown, unknown), StatusCode.OUTBOX);
        assertEquals(1, found.size(), found.toString());
        assertEquals(null, found.get(0).cluster());
        assertEquals(null, found.get(0).detail());
    }

    @Test
    void aNodeWithAnotherSwitchyardVersionIsAnErrorNamingBothVersions() {
        var old = new NodeReport.Facts("0.9.0", "26.6.4", "key", 300, Map.of(), List.of());
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1"), old, NOW.toEpochMilli(), 0)));
        Check check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.VERSION_MISMATCH, Status.ERROR);
        assertEquals(ClusterName.GREEN, check.cluster());
        assertTrue(check.detail().contains("green-1") && check.detail().contains("0.9.0") && check.detail().contains(PROXY), check.detail());
        assertFalse(check.next().isBlank());
    }

    @Test
    void anExtensionWithoutReportsShowsInTheVersionOfItsAnswers() {
        var silent = new ClusterFacts(true, null, "0.1.0", "26.6.4", List.of(), List.of(), null);
        Check check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), silent), StatusCode.VERSION_MISMATCH, Status.ERROR);
        assertTrue(check.detail().contains("0.1.0") && check.detail().contains(PROXY), check.detail());
        var stopped = new ClusterFacts(false, "it does not answer", "0.1.0", "26.6.4", List.of(), List.of(), null);
        assertOk(evaluate(healthy(ClusterName.BLUE, "blue-1"), stopped), StatusCode.VERSION_MISMATCH);
    }

    @Test
    void aNodeThatDoesNotRecordIsAnErrorOnlyWhileSwitchyardRecords() {
        var nodes = List.of(node(ClusterName.GREEN, "green-1"), node(ClusterName.GREEN, "green-2", CaptureState.SLEEPING, List.of("green-1", "green-2"), facts(), NOW.toEpochMilli(), 0));
        var green = with(healthy(ClusterName.GREEN, "green-1"), nodes);
        Check check = only(Preflight.evaluate(inputs(CaptureState.RECORDING, healthy(ClusterName.BLUE, "blue-1"), green)), StatusCode.NODE_NOT_RECORDING, Status.ERROR);
        assertEquals(ClusterName.GREEN, check.cluster());
        assertTrue(check.detail().contains("green-2"), check.detail());
        assertOk(Preflight.evaluate(inputs(CaptureState.SLEEPING, healthy(ClusterName.BLUE, "blue-1"), green)), StatusCode.NODE_NOT_RECORDING);
    }

    @Test
    void aClusterThatIsNotReadyWarns() {
        var green = new ClusterFacts(false, "it does not answer at http://green", PROXY, null, List.of(), List.of(), null);
        var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.CLUSTER_NOT_READY, Status.WARN);
        assertWarnWithStep(check, ClusterName.GREEN);
        assertTrue(check.detail().contains("it does not answer"));
        assertOk(evaluate(healthy(ClusterName.BLUE, "blue-1"), healthy(ClusterName.GREEN, "green-1")), StatusCode.UNTESTED_VERSION);
    }

    @Test
    void encryptionKeyIdsThatDifferWarn() {
        var other = new NodeReport.Facts(PROXY, "26.6.4", "other-key", 300, Map.of(), List.of());
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1"), other, NOW.toEpochMilli(), 0)));
        var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.KEY_ID_DIFFERS, Status.WARN);
        assertTrue(check.detail().contains("other-key") && check.detail().contains("GREEN/green-1") && check.detail().contains("BLUE/blue-1"), check.detail());
        assertFalse(check.next().isBlank());
    }

    @Test
    void clustersSharingAMemberWarnWhileSharedCacheClusterNamesDoNot() {
        // both clusters name their cache cluster "kc", which is no reason to warn; the same member in both views is
        var blue = with(healthy(ClusterName.BLUE, "blue-1"), List.of(node(ClusterName.BLUE, "blue-1", CaptureState.RECORDING, List.of("blue-1", "shared-9"), facts(), NOW.toEpochMilli(), 0)));
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1", "shared-9"), facts(), NOW.toEpochMilli(), 0)));
        var check = only(evaluate(blue, green), StatusCode.CLUSTERS_SHARE_MEMBER, Status.WARN);
        assertTrue(check.detail().contains("shared-9"), check.detail());
        assertOk(evaluate(healthy(ClusterName.BLUE, "blue-1"), healthy(ClusterName.GREEN, "green-1")), StatusCode.CLUSTERS_SHARE_MEMBER);
    }

    @Test
    void aClockOffByMoreThanTheToleranceAndHalfTheReportTimeFails() {
        long now = NOW.toEpochMilli();
        assertOk(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clock("blue-1", now - 1_900, 0))), healthy(ClusterName.GREEN, "green-1")), StatusCode.CLOCK_DIFFERS);
        assertOk(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clock("blue-1", now - 1_000, 0))), healthy(ClusterName.GREEN, "green-1")), StatusCode.CLOCK_DIFFERS);
        var behind = evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clock("blue-1", now - 3_000, 0))), healthy(ClusterName.GREEN, "green-1"));
        var warning = only(behind, StatusCode.CLOCK_DIFFERS, Status.WARN);
        assertTrue(warning.detail().contains("blue-1") && warning.detail().contains("second report"), warning.detail());
        var confirmedBehind = evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clockWithPrevious("blue-1", now - 3_000, 0, 5_000))),
                healthy(ClusterName.GREEN, "green-1"));
        var check = only(confirmedBehind, StatusCode.CLOCK_DIFFERS, Status.ERROR);
        assertEquals(ClusterName.BLUE, check.cluster());
        assertTrue(check.detail().contains("blue-1"), check.detail());
        assertFalse(check.next().isBlank());
        var ahead = evaluate(healthy(ClusterName.BLUE, "blue-1"), with(healthy(ClusterName.GREEN, "green-1"),
                List.of(clockWithPrevious("green-1", now + 3_000, 0, 5_000))));
        assertEquals(ClusterName.GREEN, only(ahead, StatusCode.CLOCK_DIFFERS, Status.ERROR).cluster());
        var tooSoon = evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clockWithPrevious("blue-1", now - 3_000, 0, 4_999))),
                healthy(ClusterName.GREEN, "green-1"));
        assertEquals(Status.WARN, only(tooSoon, StatusCode.CLOCK_DIFFERS, Status.WARN).status());
        // a report that took 4 s to arrive raises the tolerance by 2 s, to 4 s
        assertOk(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clock("blue-1", now - 3_900, 4_000))), healthy(ClusterName.GREEN, "green-1")), StatusCode.CLOCK_DIFFERS);
        assertEquals(Status.WARN, only(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clock("blue-1", now - 4_100, 4_000))),
                healthy(ClusterName.GREEN, "green-1")), StatusCode.CLOCK_DIFFERS, Status.WARN).status());
        assertEquals(Status.ERROR, only(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), List.of(clockWithPrevious("blue-1", now - 4_100, 4_000, 5_000))),
                healthy(ClusterName.GREEN, "green-1")), StatusCode.CLOCK_DIFFERS, Status.ERROR).status());
    }

    private static List<Check> clocksOnRoute(CaptureRoute route, ClusterFacts blue, ClusterFacts green) {
        var in = inputs(CaptureState.RECORDING, blue, green);
        return Preflight.evaluate(new Inputs(in.proxyVersion(), in.desired(), in.forwardTimeout(), in.testedMinors(), in.now(), in.clusters(), Map.of(), List.of(), null, route));
    }

    private static ClusterFacts windowed(ClusterName cluster, String name, long offsetMillis, long windowMillis) {
        return windowed(cluster, name, offsetMillis, windowMillis, 0);
    }

    private static ClusterFacts windowed(ClusterName cluster, String name, long offsetMillis, long windowMillis, long tookMillis) {
        var reported = new NodeReport.Facts(PROXY, "26.6.4", "key", 300, Map.of("user", List.of("jpa", "switchyard"), "singleUseObject", List.of("infinispan", "switchyard")),
                List.of(), windowMillis);
        return with(healthy(cluster, name),
                List.of(node(cluster, name, CaptureState.RECORDING, List.of(name), reported, NOW.toEpochMilli() - offsetMillis, tookMillis)));
    }

    private static ClusterFacts withoutWindow(ClusterName cluster, String name, long offsetMillis) {
        return with(healthy(cluster, name),
                List.of(node(cluster, name, CaptureState.RECORDING, List.of(name), facts(), NOW.toEpochMilli() - offsetMillis, 0)));
    }

    @Test
    void theProxyRouteIgnoresTheDifferenceBetweenTheNodesOfBothClusters() {
        var checks = clocksOnRoute(CaptureRoute.PROXY, windowed(ClusterName.BLUE, "blue-1", 2_000, 5_000), windowed(ClusterName.GREEN, "green-1", -2_000, 5_000));
        assertOk(checks, StatusCode.CLOCK_DIFFERS);
        assertNull(of(checks, StatusCode.CLOCK_DIFFERS).get(0).detail());
        // the proxy route keeps warning about a node that differs from the proxy
        only(clocksOnRoute(CaptureRoute.PROXY, windowed(ClusterName.BLUE, "blue-1", 3_000, 5_000), windowed(ClusterName.GREEN, "green-1", 0, 5_000)),
                StatusCode.CLOCK_DIFFERS, Status.WARN);
    }

    @Test
    void theDirectRouteFailsOnlyAboveHalfTheApplyWindow() {
        var below = clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 1_000, 5_000), windowed(ClusterName.GREEN, "green-1", -1_000, 5_000));
        assertTrue(only(below, StatusCode.CLOCK_DIFFERS, Status.OK).detail().contains("2000 ms"));
        // exactly half of the window is allowed
        assertEquals(Status.OK, only(clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 1_250, 5_000),
                windowed(ClusterName.GREEN, "green-1", -1_250, 5_000)), StatusCode.CLOCK_DIFFERS, Status.OK).status());
        var above = only(clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 2_000, 5_000), windowed(ClusterName.GREEN, "green-1", -2_000, 5_000)),
                StatusCode.CLOCK_DIFFERS, Status.ERROR);
        assertTrue(above.detail().contains("4000 ms") && above.detail().contains("5000 ms"), above.detail());
        assertFalse(above.next().isBlank());
    }

    @Test
    void theDirectRouteEstimatesNodeClocksAtTheMiddleOfEachReport() {
        var check = only(clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 1_000, 5_000, 1_000),
                windowed(ClusterName.GREEN, "green-1", -1_000, 5_000)), StatusCode.CLOCK_DIFFERS, Status.OK);
        assertTrue(check.detail().contains("1500 ms"), check.detail());
    }

    @Test
    void theDirectRouteUsesHalfTheSmallestReportedWindow() {
        // a difference of 2 s passes for a 5 s window but not for a 3 s one
        assertEquals(Status.OK, only(clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 1_000, 5_000),
                windowed(ClusterName.GREEN, "green-1", -1_000, 5_000)), StatusCode.CLOCK_DIFFERS, Status.OK).status());
        only(clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 1_000, 5_000), windowed(ClusterName.GREEN, "green-1", -1_000, 3_000)),
                StatusCode.CLOCK_DIFFERS, Status.ERROR);
    }

    @Test
    void theDirectRouteRequiresEveryLiveNodeToReportItsApplyWindow() {
        var check = only(clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 1_000, 5_000),
                withoutWindow(ClusterName.GREEN, "green-1", -1_000)), StatusCode.CLOCK_DIFFERS, Status.ERROR);
        assertTrue(check.detail().contains("2000 ms") && check.detail().contains("green-1") && check.detail().contains("direct apply window"), check.detail());
        assertTrue(check.next().contains("choose the proxy route"), check.next());
    }

    @Test
    void theDirectRouteReportsItsClockDifferenceAlongsideProxyClockWarnings() {
        var checks = clocksOnRoute(CaptureRoute.DIRECT, windowed(ClusterName.BLUE, "blue-1", 3_000, 5_000),
                windowed(ClusterName.GREEN, "green-1", 1_000, 5_000));
        assertTrue(of(checks, StatusCode.CLOCK_DIFFERS).stream().anyMatch(check -> check.status() == Status.WARN));
        var summary = of(checks, StatusCode.CLOCK_DIFFERS).stream().filter(check -> check.status() == Status.OK).findFirst().orElseThrow();
        assertTrue(summary.detail().contains("2000 ms"));
    }

    private static NodeReports.Entry clock(String name, long sentAt, long took) {
        return node(ClusterName.BLUE, name, CaptureState.RECORDING, List.of(name), facts(), sentAt, took);
    }

    private static NodeReports.Entry clockWithPrevious(String name, long sentAt, long took, long gapMillis) {
        var current = clock(name, sentAt, took);
        return new NodeReports.Entry(current.report(), current.receivedAt(), current.tookMillis(), current.silent(),
                new NodeReports.ClockReading(sentAt - gapMillis, NOW.minusMillis(gapMillis), took));
    }

    @Test
    void aMinorReleaseWithoutATestWarnsAndAPatchReleaseOfATestedMinorPasses() {
        for (String tested : List.of("26.6.0", "26.7.5", "26.8.99", "26.8.0-SNAPSHOT")) {
            assertOk(evaluate(healthy(ClusterName.BLUE, "blue-1"), withKeycloak(ClusterName.GREEN, tested)), StatusCode.UNTESTED_VERSION);
        }
        for (String untested : List.of("26.9.0", "27.0.1", "26.5.4", "nightly")) {
            var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), withKeycloak(ClusterName.GREEN, untested)), StatusCode.UNTESTED_VERSION, Status.WARN);
            assertWarnWithStep(check, ClusterName.GREEN);
            assertTrue(check.detail().contains(untested) && check.detail().contains("26.6, 26.7, 26.8"), check.detail());
        }
    }

    private static ClusterFacts withKeycloak(ClusterName cluster, String version) {
        var facts = new NodeReport.Facts(PROXY, version, "key", 300, Map.of(), List.of());
        return with(healthy(cluster, "node-1"), List.of(node(cluster, "node-1", CaptureState.RECORDING, List.of("node-1"), facts, NOW.toEpochMilli(), 0)));
    }

    @Test
    void theTestedMinorReleasesComeFromTheSupportedVersionsFile() {
        var minors = Preflight.readTestedMinors(new ObjectMapper());
        assertFalse(minors.isEmpty());
        assertTrue(minors.stream().allMatch(m -> m.matches("\\d+\\.\\d+")), minors.toString());
        assertEquals("26.6", Preflight.minorOf("26.6.4"));
        assertEquals(null, Preflight.minorOf("nightly"));
    }

    @Test
    void aDispatchTimeoutThatDoesNotExceedTheForwardTimeoutWarns() {
        var equal = new NodeReport.Facts(PROXY, "26.6.4", "key", 200, Map.of(), List.of());
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1"), equal, NOW.toEpochMilli(), 0)));
        var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.DISPATCH_TIMEOUT_TOO_SHORT, Status.WARN);
        assertWarnWithStep(check, ClusterName.GREEN);
        assertTrue(check.next().contains("dispatch-timeout") && check.next().contains("forward-timeout"), check.next());
        assertOk(evaluate(healthy(ClusterName.BLUE, "blue-1"), healthy(ClusterName.GREEN, "green-1")), StatusCode.DISPATCH_TIMEOUT_TOO_SHORT);
    }

    @Test
    void customProvidersOfAWrappedSpiWarn() {
        var custom = new NodeReport.Facts(PROXY, "26.6.4", "key", 300, Map.of("user", List.of("jpa", "ldap-sync", "switchyard"), "eventsStore", List.of("jpa")), List.of());
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1"), custom, NOW.toEpochMilli(), 0)));
        var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.CUSTOM_PROVIDER, Status.WARN);
        assertWarnWithStep(check, ClusterName.GREEN);
        assertTrue(check.detail().contains("user: ldap-sync") && !check.detail().contains("jpa"), check.detail());
    }

    @Test
    void aWrapperThatAnOptionBypassesWarns() {
        var bypassed = new NodeReport.Facts(PROXY, "26.6.4", "key", 300, Map.of(), List.of("singleUseObject"));
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1"), bypassed, NOW.toEpochMilli(), 0)));
        var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.WRAPPER_BYPASSED, Status.WARN);
        assertWarnWithStep(check, ClusterName.GREEN);
        assertTrue(check.detail().contains("singleUseObject"), check.detail());
    }

    @Test
    void aDatabaseOtherThanPostgresqlWarns() {
        var green = with(healthy(ClusterName.GREEN, "green-1"), new DatabaseFacts("MariaDB", "11.4", List.of()));
        var check = only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.DATABASE_NOT_TESTED, Status.WARN);
        assertWarnWithStep(check, ClusterName.GREEN);
        assertTrue(check.detail().contains("MariaDB"), check.detail());
    }

    @Test
    void userManagedAccessInARealmWarnsNamingTheRealm() {
        var realms = List.of(new DatabaseFacts.Realm("shop", true, List.of()), new DatabaseFacts.Realm("plain", false, List.of()));
        var check = only(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), new DatabaseFacts("PostgreSQL", "17", realms)), healthy(ClusterName.GREEN, "green-1")),
                StatusCode.USER_MANAGED_ACCESS, Status.WARN);
        assertWarnWithStep(check, ClusterName.BLUE);
        assertTrue(check.detail().contains("shop") && !check.detail().contains("plain"), check.detail());
    }

    @Test
    void eachWorkflowThatCouldRunTwiceWarnsNamingTheRealmTheWorkflowAndWhy() {
        var delayed = new DatabaseFacts.Workflow("w1", "disable-inactive", List.of(new DatabaseFacts.Reason(DatabaseFacts.WorkflowReason.DELAYED_STEP, "90d")));
        var scheduled = new DatabaseFacts.Workflow("w2", "nightly", List.of(new DatabaseFacts.Reason(DatabaseFacts.WorkflowReason.SCHEDULE, "1d"),
                new DatabaseFacts.Reason(DatabaseFacts.WorkflowReason.SCHEDULED_STEPS, null)));
        var green = with(healthy(ClusterName.GREEN, "green-1"), new DatabaseFacts("PostgreSQL", "17", List.of(new DatabaseFacts.Realm("people", false, List.of(delayed, scheduled)))));
        var checks = of(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.WORKFLOW_ACROSS_SWITCH);
        assertEquals(2, checks.size(), checks.toString());
        assertTrue(checks.stream().allMatch(c -> c.status() == Status.WARN && c.cluster() == ClusterName.GREEN && !c.next().isBlank()));
        assertTrue(checks.get(0).detail().contains("people") && checks.get(0).detail().contains("disable-inactive") && checks.get(0).detail().contains("90d"), checks.get(0).detail());
        assertTrue(checks.get(1).detail().contains("nightly") && checks.get(1).detail().contains("1d") && checks.get(1).detail().contains("failed"), checks.get(1).detail());
    }

    // R-PRE-10, R-PRE-11
    @Test
    void aDelayedStepNamesItsPositionTypeAndAfterAndTheNextStepDoesNotSuggestDisabling() {
        var step = new DatabaseFacts.Workflow("w1", "inactive", List.of(new DatabaseFacts.Reason(DatabaseFacts.WorkflowReason.DELAYED_STEP, "90d", 2, "delete-user")));
        var schedule = new DatabaseFacts.Workflow("w2", "nightly", List.of(new DatabaseFacts.Reason(DatabaseFacts.WorkflowReason.SCHEDULE, "1d")));
        var green = with(healthy(ClusterName.GREEN, "green-1"), new DatabaseFacts("PostgreSQL", "17", List.of(new DatabaseFacts.Realm("people", false, List.of(step, schedule)))));
        var checks = of(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.WORKFLOW_ACROSS_SWITCH);
        assertTrue(checks.get(0).detail().contains("step 2 of type delete-user runs after 90d"), checks.get(0).detail());
        assertTrue(checks.get(0).next().contains("decide whether a step of type delete-user may run twice, or not at all"), checks.get(0).next());
        assertTrue(checks.get(0).next().contains("disabling the workflow does not help") && !checks.get(0).next().startsWith("disable"), checks.get(0).next());
        assertEquals("people", checks.get(0).realm());
        assertTrue(checks.get(1).detail().contains("schedule.after is 1d"), checks.get(1).detail());
    }

    // R-PRE-15
    @Test
    void theUserManagedAccessNextStepNamesTheRefusedWritesAndTheLostPermissionRequests() {
        var realms = List.of(new DatabaseFacts.Realm("shop", true, List.of()));
        var check = only(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), new DatabaseFacts("PostgreSQL", "17", realms)), healthy(ClusterName.GREEN, "green-1")),
                StatusCode.USER_MANAGED_ACCESS, Status.WARN);
        assertTrue(check.next().contains("refuses the writes") && check.next().contains("permission requests made at the token endpoint during the window are lost"), check.next());
        assertFalse(check.next().contains("short"), check.next());
    }

    // R-PRE-14
    @Test
    void anSsfPollStreamWarnsPerRealmAndReceiverAndAsksToTellTheOwner() {
        var realms = List.of(new DatabaseFacts.Realm("shop", false, List.of(), List.of("receiver-a", "receiver-b")), new DatabaseFacts.Realm("plain", false, List.of()));
        var checks = of(evaluate(with(healthy(ClusterName.BLUE, "blue-1"), new DatabaseFacts("PostgreSQL", "17", realms)), healthy(ClusterName.GREEN, "green-1")),
                StatusCode.SSF_POLL_STREAM);
        assertEquals(2, checks.size(), checks.toString());
        assertTrue(checks.stream().allMatch(c -> c.status() == Status.WARN && c.cluster() == ClusterName.BLUE && c.detail().contains("shop") && !c.detail().contains("plain")));
        assertTrue(checks.get(0).detail().contains("receiver-a") && checks.get(1).detail().contains("receiver-b"));
        assertTrue(checks.get(0).next().contains("owner of the receiver") && checks.get(0).next().contains("sync again"), checks.get(0).next());
    }

    // R-PRE-12
    @Test
    void unknownWritesWarnNamingTheirKeys() {
        var in = inputs(CaptureState.RECORDING, healthy(ClusterName.BLUE, "blue-1"), healthy(ClusterName.GREEN, "green-1"));
        var withUnknown = new Inputs(in.proxyVersion(), in.desired(), in.forwardTimeout(), in.testedMinors(), in.now(), in.clusters(),
                Map.of("POST /admin/realms/{realm}/my-ext/…", 3L), List.of());
        var check = only(Preflight.evaluate(withUnknown), StatusCode.UNKNOWN_WRITES, Status.WARN);
        assertTrue(check.detail().contains("POST /admin/realms/{realm}/my-ext/… (3)"), check.detail());
        assertTrue(check.next().contains("refuses these writes while it records") && check.next().contains("add a rule"), check.next());
    }

    // R-PRE-16
    @Test
    void aSpillDirectoryWhoseFreeSpaceAndFilesAreBelowTheMaximumWarns() {
        var in = inputs(CaptureState.RECORDING, healthy(ClusterName.BLUE, "blue-1"), healthy(ClusterName.GREEN, "green-1"));
        var dir = java.nio.file.Path.of("/spill");
        java.util.function.Function<SpillDirectory.Space, List<Check>> run = space -> Preflight.evaluate(new Inputs(in.proxyVersion(), in.desired(),
                in.forwardTimeout(), in.testedMinors(), in.now(), in.clusters(), Map.of(), List.of(), space));

        var low = only(run.apply(new SpillDirectory.Space(dir, 900, 50, 1000, null)), StatusCode.SPILL_SPACE_LOW, Status.WARN);
        assertNull(low.cluster());
        assertTrue(low.detail().contains("900 bytes of free space") && low.detail().contains("take 50 bytes") && low.detail().contains("1000 bytes"), low.detail());
        assertTrue(low.next().contains("switchyard.queue.max-size"), low.next());

        assertOk(run.apply(new SpillDirectory.Space(dir, 900, 100, 1000, null)), StatusCode.SPILL_SPACE_LOW);
        assertOk(run.apply(new SpillDirectory.Space(dir, Long.MAX_VALUE, 10, Long.MAX_VALUE, null)), StatusCode.SPILL_SPACE_LOW);
        assertOk(run.apply(null), StatusCode.SPILL_SPACE_LOW);

        var unreadable = only(run.apply(new SpillDirectory.Space(dir, -1, -1, 1000, "java.io.IOException: gone")), StatusCode.SPILL_SPACE_LOW, Status.WARN);
        assertTrue(unreadable.detail().contains("cannot read the free space") && unreadable.detail().contains("gone"), unreadable.detail());
    }

    // R-PRE-13
    @Test
    void customResourceProvidersWarnUnlessShippedOrNamedByAnOperatorRule() {
        var reported = new NodeReport.Facts(PROXY, "26.6.4", "key", 300, Map.of(
                "realm-restapi-extension", List.of("device", "scim", "switchyard", "my-ext", "named"),
                "admin-realm-restapi-extension", List.of("ui-ext", "testLDAPConnection", "switchyard", "my-admin", "named-admin")), List.of());
        var green = with(healthy(ClusterName.GREEN, "green-1"), List.of(node(ClusterName.GREEN, "green-1", CaptureState.RECORDING, List.of("green-1"), reported, NOW.toEpochMilli(), 0)));
        var in = inputs(CaptureState.RECORDING, healthy(ClusterName.BLUE, "blue-1"), green);
        var rules = WriteRules.parse("""
                rules:
                  - {path: "/realms/{realm}/named/**", category: open}
                  - {path: "/admin/realms/{realm}/named-admin/{id}", category: frozen}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8), false).rules();

        var check = only(Preflight.evaluate(new Inputs(in.proxyVersion(), in.desired(), in.forwardTimeout(), in.testedMinors(), in.now(), in.clusters(), Map.of(), rules)),
                StatusCode.CUSTOM_ENDPOINT, Status.WARN);
        assertWarnWithStep(check, ClusterName.GREEN);
        assertEquals("custom resource providers of GREEN: /admin/realms/{realm}/my-admin, /realms/{realm}/my-ext", check.detail());
        assertTrue(check.next().contains("add a rule"), check.next());

        var both = WriteRules.parse("""
                rules:
                  - {path: "/realms/{realm}/named/**", category: open}
                  - {path: "/realms/{realm}/my-ext/**", category: open}
                  - {path: "/admin/realms/{realm}/my-admin/**", category: frozen}
                  - {path: "/admin/realms/{realm}/named-admin/**", category: frozen}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8), false).rules();
        assertOk(Preflight.evaluate(new Inputs(in.proxyVersion(), in.desired(), in.forwardTimeout(), in.testedMinors(), in.now(), in.clusters(), Map.of(), both)),
                StatusCode.CUSTOM_ENDPOINT);
    }

    @Test
    void aReadyClusterWhoseFactsWereNotReadWarns() {
        var green = with(healthy(ClusterName.GREEN, "green-1"), (DatabaseFacts) null);
        assertWarnWithStep(only(evaluate(healthy(ClusterName.BLUE, "blue-1"), green), StatusCode.PREFLIGHT_UNREADABLE, Status.WARN), ClusterName.GREEN);
    }

    @Test
    void onlyAVersionMismatchAndANodeThatDoesNotRecordAreErrorsUntilAClockDifferenceIsConfirmed() {
        var old = new NodeReport.Facts("0.9.0", "27.1.0", "other", 100, Map.of("user", List.of("custom")), List.of("user"));
        var sleeping = node(ClusterName.GREEN, "green-1", CaptureState.SLEEPING, List.of("blue-1", "green-1"), old, 1, 0);
        var green = with(new ClusterFacts(false, "gone", "0.9.0", null, List.of(), List.of(), null), List.of(sleeping));
        var blue = with(healthy(ClusterName.BLUE, "blue-1"), new DatabaseFacts("Oracle", "23", List.of(new DatabaseFacts.Realm("r", true,
                List.of(new DatabaseFacts.Workflow("w", "w", List.of(new DatabaseFacts.Reason(DatabaseFacts.WorkflowReason.SCHEDULED_STEPS, null))))))));
        var checks = evaluate(blue, green);
        var errors = checks.stream().filter(c -> c.status() == Status.ERROR).map(Check::code).collect(Collectors.toSet());
        assertEquals(Set.of(StatusCode.VERSION_MISMATCH, StatusCode.NODE_NOT_RECORDING), errors);
        assertEquals(Status.WARN, only(checks, StatusCode.CLOCK_DIFFERS, Status.WARN).status());
        assertTrue(checks.stream().filter(c -> c.status() == Status.WARN).count() >= 8, checks.toString());
        assertTrue(checks.stream().filter(c -> c.status() != Status.OK).allMatch(c -> c.next() != null && !c.next().isBlank() && c.detail() != null));
    }

    // the refusals, against stub clusters

    private static final class Stub {
        volatile String version = PROXY;

        Stub(Vertx vertx, ClusterName name, int port) throws Exception {
            vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
                var response = request.response().putHeader("Switchyard-Version", version).putHeader("Content-Type", "application/json");
                if (request.path().equals("/realms/master/switchyard/capture")) {
                    response.end("{\"cluster\":\"" + name + "\",\"record\":{\"state\":\"RECORDING\",\"storedAt\":1},\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}");
                } else if (request.path().equals("/realms/master/switchyard/preflight")) {
                    response.end("{\"databaseVendor\":\"PostgreSQL\",\"databaseVersion\":\"17\",\"realms\":[{\"name\":\"people\",\"userManagedAccess\":false,"
                            + "\"workflows\":[{\"id\":\"w1\",\"name\":\"disable-inactive\",\"reasons\":[{\"code\":\"DELAYED_STEP\",\"detail\":\"90d\"}]}]}]}");
                } else {
                    response.setStatusCode(204).end();
                }
            })).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static Vertx vertx;
    private static final Map<ClusterName, Stub> STUBS = new EnumMap<>(ClusterName.class);
    private static final AtomicLong SENT_AT = new AtomicLong(System.currentTimeMillis());

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    ClusterVersions clusterVersions;

    @Inject
    CaptureMonitor captures;

    @Inject
    NodeReports nodeReports;

    @Inject
    Preflight preflight;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        STUBS.put(ClusterName.BLUE, new Stub(vertx, ClusterName.BLUE, BLUE_PORT));
        STUBS.put(ClusterName.GREEN, new Stub(vertx, ClusterName.GREEN, GREEN_PORT));
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void awaitReady() {
        await("the clusters to be ready").pollInterval(Duration.ofMillis(5))
                .until(() -> readiness.isReady(ClusterName.BLUE) && readiness.isReady(ClusterName.GREEN));
    }

    private void greenNodeRuns(String version) {
        nodeReports.put(new NodeReport(ClusterName.GREEN, "pf-green", CaptureState.RECORDING, 3_600_000L, "pf-kc", new NodeReport.View("v1", List.of("pf-green")), List.of(),
                new NodeReport.Facts(version, "26.6.4", "key", 300, Map.of(), List.of()), SENT_AT.incrementAndGet()));
        STUBS.get(ClusterName.GREEN).version = version;
    }

    private void reset() {
        modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
        STUBS.get(ClusterName.BLUE).version = proxyVersion;
        greenNodeRuns(proxyVersion);
        // another test of the same profile may have left a version that a readiness poll still has to replace
        await("the clusters' versions to be read").pollInterval(Duration.ofMillis(5))
                .until(() -> proxyVersion.equals(clusterVersions.switchyard(ClusterName.BLUE)) && proxyVersion.equals(clusterVersions.switchyard(ClusterName.GREEN)));
    }

    private SwitchyardBatch batch() {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "0123456789abcdef", "pf-realm", 1L,
                List.of("pf-user"), List.of("pf-session"), null, List.of(SwitchyardItem.of(new SessionLogout("pf-session", "pf-user"), NONCE, BODY)), null, null);
    }

    private HttpResponse<String> ingest(String switchyardVersion) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(batch())));
        if (switchyardVersion != null) {
            request.header("Switchyard-Version", switchyardVersion);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aWakeAndACutoverWarnButProceedWhenOnlyWarningsRemain() throws Exception {
        awaitReady();
        reset();
        var wake = post("/q/switchyard/capture", "{\"state\":\"RECORDING\"}");
        assertEquals(200, wake.statusCode(), wake.body());
        assertNotNull(preflight.last());
        var warned = of(preflight.last().checks(), StatusCode.WORKFLOW_ACROSS_SWITCH);
        assertEquals(2, warned.size(), "one workflow on each cluster");
        assertTrue(warned.get(0).detail().contains("people") && warned.get(0).detail().contains("disable-inactive"), warned.toString());
        assertEquals(Status.WARN, warned.get(0).status());

        var before = preflight.last().at();
        var cutover = post("/q/switchyard/cutover", "{\"mode\":\"GREEN\",\"drain\":\"1h\"}");
        assertEquals(200, cutover.statusCode(), cutover.body());
        assertTrue(preflight.last().at().isAfter(before));
        reset();
    }

    @Test
    void aVersionMismatchRefusesAWakeAndACutoverNamingBothVersions() throws Exception {
        awaitReady();
        reset();
        greenNodeRuns("0.9.0");
        var wake = post("/q/switchyard/capture", "{\"state\":\"RECORDING\"}");
        Refusals.assertRefusal(wake, 409, StatusCode.VERSION_MISMATCH, "0.9.0", "run the Switchyard release of the proxy");
        assertTrue(wake.body().contains(proxyVersion), wake.body());

        var cutover = post("/q/switchyard/cutover", "{\"mode\":\"GREEN\",\"drain\":\"1h\"}");
        Refusals.assertRefusal(cutover, 409, StatusCode.VERSION_MISMATCH, "0.9.0", "run the Switchyard release of the proxy");
        assertTrue(cutover.body().contains(proxyVersion), cutover.body());
        assertEquals(Mode.BLUE, modes.current().mode());

        var steps = mapper.readTree(get("/q/switchyard/status", "Bearer test-secret-at-least-32-bytes-long").body()).get("advice");
        boolean blocked = false;
        for (JsonNode step : steps) {
            for (JsonNode blocker : step.get("blockedBy")) {
                blocked |= blocker.get("code").asText().equals("VERSION_MISMATCH") && blocker.get("cluster").asText().equals("GREEN");
            }
        }
        assertTrue(blocked, "the advice names the mismatch as what blocks the next step: " + steps);

        greenNodeRuns(proxyVersion);
        Thread.sleep(300);
        assertEquals(200, post("/q/switchyard/capture", "{\"state\":\"RECORDING\"}").statusCode());
        reset();
    }

    @Test
    void aClockDifferenceRefusesAWakeAndACutoverNamingTheNodeAndTheAdviceNamesIt() throws Exception {
        awaitReady();
        reset();
        nodeReports.put(new NodeReport(ClusterName.GREEN, "pf-skewed", CaptureState.RECORDING, 3_600_000L, "pf-kc", new NodeReport.View("v1", List.of("pf-skewed")), List.of(),
                new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300, Map.of(), List.of()), System.currentTimeMillis() - 10_000));
        assertEquals(Status.WARN, only(preflight.run().checks(), StatusCode.CLOCK_DIFFERS, Status.WARN).status());
        var first = nodeReports.reports(ClusterName.GREEN).stream().filter(entry -> entry.report().nodeName().equals("pf-skewed")).findFirst().orElseThrow();
        await("the next clock report can confirm the difference").pollInterval(Duration.ofMillis(100))
                .until(() -> Instant.now().isAfter(first.receivedAt().plusSeconds(5)));
        nodeReports.put(new NodeReport(ClusterName.GREEN, "pf-skewed", CaptureState.RECORDING, 3_600_000L, "pf-kc",
                new NodeReport.View("v1", List.of("pf-skewed")), List.of(),
                new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300, Map.of(), List.of()), System.currentTimeMillis() - 10_000));
        var wake = post("/q/switchyard/capture", "{\"state\":\"RECORDING\"}");
        Refusals.assertRefusal(wake, 409, StatusCode.CLOCK_DIFFERS, "pf-skewed", "synchronize the clocks");
        var cutover = post("/q/switchyard/cutover", "{\"mode\":\"GREEN\",\"drain\":\"1h\"}");
        Refusals.assertRefusal(cutover, 409, StatusCode.CLOCK_DIFFERS, "pf-skewed", "synchronize the clocks");
        assertEquals(Mode.BLUE, modes.current().mode());

        var steps = mapper.readTree(get("/q/switchyard/status", "Bearer test-secret-at-least-32-bytes-long").body()).get("advice");
        boolean blocked = false;
        for (JsonNode step : steps) {
            for (JsonNode blocker : step.get("blockedBy")) {
                blocked |= blocker.get("code").asText().equals("CLOCK_DIFFERS") && blocker.get("cluster").asText().equals("GREEN");
            }
        }
        assertTrue(blocked, "the advice names the clock difference as what blocks the next step: " + steps);

        greenNodeRuns(proxyVersion);
        nodeReports.put(new NodeReport(ClusterName.GREEN, "pf-skewed", CaptureState.RECORDING, 3_600_000L, "pf-kc", new NodeReport.View("v1", List.of("pf-skewed")), List.of(),
                new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300, Map.of(), List.of()), SENT_AT.incrementAndGet() + 1_000_000));
        reset();
    }

    @Test
    void aBatchFromAnExtensionOfAnotherVersionIsRefusedNamingBothVersions() throws Exception {
        awaitReady();
        reset();
        var refused = ingest("0.9.0");
        Refusals.assertRefusal(refused, 409, StatusCode.VERSION_MISMATCH, "Switchyard 0.9.0", "resync from the Keycloak log");
        assertTrue(refused.body().contains("the proxy " + proxyVersion), refused.body());
        assertEquals(202, ingest(proxyVersion).statusCode());
        assertEquals(202, ingest(null).statusCode());
    }

    @Test
    void thePreflightEndpointReportsEachCheckAndTheStatusShowsTheLastResultAndThePageRunsNone() throws Exception {
        awaitReady();
        reset();
        assertEquals(401, get("/q/switchyard/status", null).statusCode());
        var unauthorized = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/preflight"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthorized.statusCode());

        greenNodeRuns("0.9.0");
        var response = post("/q/switchyard/preflight", null);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = mapper.readTree(response.body());
        assertTrue(Instant.parse(result.get("at").asText()).isAfter(Instant.now().minusSeconds(60)));
        var codes = new ArrayList<String>();
        JsonNode mismatch = null;
        for (JsonNode check : result.get("checks")) {
            codes.add(check.get("code").asText());
            if (check.get("code").asText().equals("VERSION_MISMATCH") && check.get("status").asText().equals("ERROR")) {
                mismatch = check;
            }
        }
        assertTrue(codes.containsAll(List.of("VERSION_MISMATCH", "NODE_NOT_RECORDING", "KEY_ID_DIFFERS", "UNTESTED_VERSION", "WORKFLOW_ACROSS_SWITCH")), codes.toString());
        assertNotNull(mismatch, response.body());
        assertEquals("GREEN", mismatch.get("cluster").asText());
        assertTrue(mismatch.get("detail").asText().contains("0.9.0") && mismatch.get("next").asText().length() > 10);

        JsonNode status = mapper.readTree(get("/q/switchyard/status", "Bearer test-secret-at-least-32-bytes-long").body());
        assertEquals(result.get("at").asText(), status.get("preflight").get("at").asText());
        assertEquals(result.get("checks").size(), status.get("preflight").get("checks").size());

        String page = get("/", null).body();
        assertTrue(page.contains("Preflight check") && page.contains("VERSION_MISMATCH") && page.contains("run the Switchyard release of the proxy"), page);
        assertFalse(page.contains("0.9.0") || page.contains("disable-inactive") || page.contains("people"), "the page shows no version, realm or workflow");
        assertEquals(result.get("at").asText(), mapper.readTree(get("/q/switchyard/status", "Bearer test-secret-at-least-32-bytes-long").body()).get("preflight").get("at").asText(),
                "the page ran no check");
        reset();
    }
}
