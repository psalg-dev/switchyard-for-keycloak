// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.TestBodies;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The operator's choice of the route against two recording stub clusters (R-PRX-110, R-STA-28). */
@QuarkusTest
@TestProfile(RouteRoutesTest.Profile.class)
class RouteRoutesTest {

    private static final int BLUE_PORT = 19111;
    private static final int GREEN_PORT = 19112;
    private static final AtomicLong SENT_AT = new AtomicLong(System.currentTimeMillis());

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static Vertx vertx;
    private static FakeCluster blue;
    private static FakeCluster green;

    @BeforeAll
    static void startClusters() throws Exception {
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.RECORDING, true);
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.RECORDING, true);
        blue.start();
        green.start();
    }

    @AfterAll
    static void stopClusters() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        ReadinessMonitor readiness = io.quarkus.arc.Arc.container().instance(ReadinessMonitor.class).get();
        await("the clusters no longer ready").atMost(Duration.ofSeconds(10))
                .until(() -> !readiness.isReady(ClusterName.BLUE) && !readiness.isReady(ClusterName.GREEN));
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    NodeReports nodeReports;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    SwitchyardEventStore store;

    @Inject
    com.fasterxml.jackson.databind.ObjectMapper batchMapper;

    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void backToProxy() throws Exception {
        modes.setRoute(CaptureRoute.PROXY);
        cutoverRun.entryLimit(CutoverRun.ENTRY_LIMIT);
        green.applyStatus = 204;
        await("the queue toward GREEN empty").atMost(Duration.ofSeconds(10)).until(() -> store.stats(ClusterName.GREEN).pending() + store.stats(ClusterName.GREEN).inFlight() == 0);
        green.applyStatus = 404;
        reportRoutes(CaptureRoute.PROXY);
        await("the switch to proxy ends").atMost(Duration.ofSeconds(10)).until(() -> cutoverRun.routeSwitch() == CutoverRun.RouteSwitch.OFF);
        blue.route = "proxy";
        green.route = "proxy";
        blue.routePosts.clear();
        green.routePosts.clear();
    }

    private HttpResponse<String> choose(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/route"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> choose(String route) throws Exception {
        return choose("{\"route\":\"" + route + "\"}", "Bearer test-secret-at-least-32-bytes-long");
    }

    private JsonNode status() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").GET().build();
        return mapper.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    private void report(ClusterName cluster, String node, Boolean peerReachable) {
        report(cluster, node, true, peerReachable);
    }

    private void report(ClusterName cluster, String node, boolean peerConfigured, Boolean peerReachable) {
        report(cluster, node, CaptureRoute.PROXY, peerConfigured, peerReachable);
    }

    private void reportRoutes(CaptureRoute route) {
        report(ClusterName.BLUE, "route-blue-1", route, true, true);
        report(ClusterName.BLUE, "route-blue-2", route, true, true);
        report(ClusterName.GREEN, "route-green-1", route, true, true);
        report(ClusterName.GREEN, "route-green-2", route, true, true);
    }

    private void report(ClusterName cluster, String node, CaptureRoute route, boolean peerConfigured, Boolean peerReachable) {
        nodeReports.put(new NodeReport(cluster, node, CaptureState.RECORDING, route, peerConfigured, peerReachable, peerReachable == null ? null : 1L, 3_600_000L,
                "route-kc-" + cluster, new NodeReport.View("v1", List.of(node)), List.of(),
                new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of()), SENT_AT.incrementAndGet()));
    }

    private void bothClustersReadyAndReaching() {
        report(ClusterName.BLUE, "route-blue-1", true);
        report(ClusterName.BLUE, "route-blue-2", true);
        report(ClusterName.GREEN, "route-green-1", true);
        report(ClusterName.GREEN, "route-green-2", true);
        await("both clusters ready").until(() -> readiness.isReady(ClusterName.BLUE) && readiness.isReady(ClusterName.GREEN));
    }

    @Test
    void theRouteIsProxyUntilTheOperatorChoosesAnother() throws Exception {
        assertEquals("proxy", status().path("route").asText());
        assertEquals(CaptureRoute.PROXY, modes.current().route());
    }

    @Test
    void refusesDirectWithTheNodesThatDoNotReachTheOtherCluster() throws Exception {
        bothClustersReadyAndReaching();
        report(ClusterName.GREEN, "route-green-2", false);
        report(ClusterName.BLUE, "route-blue-2", null);

        var response = choose("direct");
        Refusals.assertRefusal(response, 409, StatusCode.ROUTE_NOT_READY, "every node reaching the other cluster", "peer-url");
        var nodes = mapper.readTree(response.body()).path("nodes");
        assertEquals(List.of("BLUE/route-blue-2: the node has not checked the other cluster yet", "GREEN/route-green-2: the node does not reach the other cluster"),
                List.of(nodes.get(0).asText(), nodes.get(1).asText()));
        assertEquals(2, nodes.size());
        assertEquals(CaptureRoute.PROXY, modes.current().route());
        assertFalse(blue.routePosts.contains("direct") || green.routePosts.contains("direct"));
    }

    @Test
    void refusesDirectForMembersWithoutReportsUntilTheyLeaveTheViewAndDatabase() throws Exception {
        bothClustersReadyAndReaching();
        try {
            nodeReports.put(new NodeReport(ClusterName.BLUE, "route-blue-1", CaptureState.RECORDING, CaptureRoute.PROXY, true, true, 1L, 3_600_000L,
                    "route-kc-BLUE", new NodeReport.View("v1", List.of("route-blue-1", "missing-view")),
                    List.of(new NodeReport.CacheCluster("other-cache", List.of("missing-database"))),
                    new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of()), SENT_AT.incrementAndGet()));

            var response = choose("direct");
            Refusals.assertRefusal(response, 409, StatusCode.ROUTE_NOT_READY, "every node reaching the other cluster", "peer-url");
            var nodes = mapper.readTree(response.body()).path("nodes").toString();
            assertTrue(nodes.contains("BLUE/missing-view: the node has not reported"), nodes);
            assertTrue(nodes.contains("BLUE/missing-database: the node has not reported"), nodes);
            assertEquals(CaptureRoute.PROXY, modes.current().route());

            report(ClusterName.BLUE, "route-blue-1", true);
            var waiting = chooseAsync("direct");
            await("both clusters told direct").until(() -> blue.route.equals("direct") && green.route.equals("direct"));
            reportRoutes(CaptureRoute.DIRECT);
            assertEquals(200, waiting.get(10, TimeUnit.SECONDS).statusCode());
        } finally {
            report(ClusterName.BLUE, "route-blue-1", true);
        }
    }

    @Test
    void refusesDirectWhileAClusterIsNotReady() throws Exception {
        bothClustersReadyAndReaching();
        blue.stop();
        try {
            await("BLUE not ready").until(() -> !readiness.isReady(ClusterName.BLUE));
            var response = choose("direct");
            assertEquals(409, response.statusCode(), response.body());
            assertTrue(mapper.readTree(response.body()).path("nodes").toString().contains("BLUE: the cluster is not ready"), response.body());
            assertEquals(CaptureRoute.PROXY, modes.current().route());
        } finally {
            blue.start();
            await("BLUE ready").until(() -> readiness.isReady(ClusterName.BLUE));
        }
    }

    @Test
    void refusesDirectWhenAPeerIsNotConfigured() throws Exception {
        bothClustersReadyAndReaching();
        report(ClusterName.BLUE, "route-blue-2", false, false);

        var response = choose("direct");
        Refusals.assertRefusal(response, 409, StatusCode.ROUTE_NOT_READY, "every node reaching the other cluster", "peer-url");
        assertTrue(mapper.readTree(response.body()).path("nodes").toString().contains("BLUE/route-blue-2: the node has no peer-url configured"));
        assertEquals(CaptureRoute.PROXY, modes.current().route());

        report(ClusterName.BLUE, "route-blue-2", false, true);
        assertEquals(409, choose("direct").statusCode());
    }

    private CompletableFuture<HttpResponse<String>> chooseAsync(String route) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/route"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString("{\"route\":\"" + route + "\"}")).build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private String ingest() throws Exception {
        var batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L,
                List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), TestBodies.NONCE, TestBodies.BODY)), null, null);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString(batchMapper.writeValueAsString(batch))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, response.statusCode(), response.body());
        return mapper.readTree(response.body()).path("outcome").asText().toUpperCase(java.util.Locale.ROOT);
    }

    @Test
    void acceptsDirectOnceTheNodesReportItAndWritesItToBothClusters() throws Exception {
        bothClustersReadyAndReaching();

        var waiting = chooseAsync("direct");
        await("both clusters told direct once the queues are empty").until(() -> blue.route.equals("direct") && green.route.equals("direct"));
        assertFalse(waiting.isDone(), "the request waits for the nodes' reports");
        reportRoutes(CaptureRoute.DIRECT);
        var response = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("direct", mapper.readTree(response.body()).path("route").asText());
        assertEquals(CaptureRoute.DIRECT, modes.current().route());

        var status = status();
        assertEquals("direct", status.path("route").asText());
        var node = status.path("targets").path("BLUE").path("nodes").get(0);
        assertEquals("direct", node.path("route").asText());
        assertTrue(node.path("peerConfigured").asBoolean());
        assertTrue(node.path("peerReachable").asBoolean());
    }

    @Test
    void keepsTheNodesOnProxyWhileAQueueHoldsABatchAndRefusesAtTheBound() throws Exception {
        bothClustersReadyAndReaching();
        green.applyStatus = 503;
        assertEquals("QUEUED", ingest());
        await("the batch is tried").until(() -> green.applies.get() > 0);
        cutoverRun.entryLimit(Duration.ofMillis(600));

        var response = choose("direct");

        Refusals.assertRefusal(response, 409, StatusCode.QUEUE_NOT_EMPTY, "GREEN has", "wait until both queues are empty");
        assertFalse(mapper.readTree(response.body()).path("reason").asText().contains("BLUE has"), response.body());
        assertEquals(CaptureRoute.PROXY, modes.current().route());
        assertFalse(blue.routePosts.contains("direct") || green.routePosts.contains("direct"), "the nodes were never told direct");
    }

    @Test
    void refusesWithTheNodesThatDoNotReportDirectAndWritesProxyBack() throws Exception {
        bothClustersReadyAndReaching();
        cutoverRun.entryLimit(Duration.ofMillis(600));

        var response = choose("direct");

        Refusals.assertRefusal(response, 409, StatusCode.ROUTE_NOT_CONFIRMED, "node route-blue-1 of cluster BLUE still reports the route proxy", "each node reports");
        assertEquals(CaptureRoute.PROXY, modes.current().route());
        await("proxy pushed back to both clusters").until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));
        assertTrue(blue.routePosts.contains("direct"));
    }

    @Test
    void refusesAnotherChoiceAndACutoverWhileADirectChoiceWaits() throws Exception {
        bothClustersReadyAndReaching();

        var waiting = chooseAsync("direct");
        await("the choice waits").until(() -> cutoverRun.routeChangeWaiting());
        Refusals.assertRefusal(choose("proxy"), 409, StatusCode.ROUTE_CHANGE_RUNNING, "waits for the queues and the nodes", "request again");
        Refusals.assertRefusal(choose("direct"), 409, StatusCode.ROUTE_CHANGE_RUNNING, "waits for the queues and the nodes", "request again");
        reportRoutes(CaptureRoute.DIRECT);
        assertEquals(200, waiting.get(10, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void deliversBeforeAnsweringWhileTheNodesSwitchBetweenTheRoutes() throws Exception {
        bothClustersReadyAndReaching();
        green.applyStatus = 204;

        var waiting = chooseAsync("direct");
        await("the nodes are told direct").until(() -> green.route.equals("direct"));
        assertEquals("APPLIED", ingest(), "delivered before the answer until the nodes report direct");
        reportRoutes(CaptureRoute.DIRECT);
        assertEquals(200, waiting.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals("QUEUED", ingest(), "answered at once once every node sends directly");

        assertEquals(200, choose("proxy").statusCode());
        assertEquals("APPLIED", ingest(), "delivered before the answer until the nodes report proxy");
        reportRoutes(CaptureRoute.PROXY);
        await("the nodes report proxy").until(() -> cutoverRun.routeSwitch() == CutoverRun.RouteSwitch.OFF);
        assertEquals("QUEUED", ingest());
    }

    @Test
    void choosesProxyBackEvenWhileANodeDoesNotReachTheOtherCluster() throws Exception {
        bothClustersReadyAndReaching();
        var waiting = chooseAsync("direct");
        await("the nodes are told direct").until(() -> green.route.equals("direct"));
        reportRoutes(CaptureRoute.DIRECT);
        assertEquals(200, waiting.get(10, TimeUnit.SECONDS).statusCode());
        report(ClusterName.GREEN, "route-green-2", CaptureRoute.DIRECT, true, false);

        var response = choose("proxy");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(CaptureRoute.PROXY, modes.current().route());
        await("both clusters back on the proxy route").until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));
    }

    @Test
    void sendsTheChosenRouteWithEachCapturePush() throws Exception {
        bothClustersReadyAndReaching();
        var waiting = chooseAsync("direct");
        await("the nodes are told direct").until(() -> green.route.equals("direct"));
        reportRoutes(CaptureRoute.DIRECT);
        assertEquals(200, waiting.get(10, TimeUnit.SECONDS).statusCode());
        blue.routePosts.clear();
        blue.route = "proxy";
        // a cluster that reports another route than the chosen one gets it again from the monitor
        await("the route written again").until(() -> blue.route.equals("direct"));
        assertTrue(blue.routePosts.contains("direct"));
    }

    @Test
    void rejectsAMissingOrUnknownRouteAndAnUnauthenticatedCall() throws Exception {
        assertEquals(400, choose("{}", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        assertEquals(400, choose("sideways").statusCode());
        assertEquals(401, choose("{\"route\":\"direct\"}", null).statusCode());
        assertEquals(CaptureRoute.PROXY, modes.current().route());
    }
}
