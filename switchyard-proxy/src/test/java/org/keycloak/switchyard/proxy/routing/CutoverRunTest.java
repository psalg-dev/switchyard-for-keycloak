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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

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
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The hand-over to the proxy route in the entry step of a cutover and the return to the chosen route in the closing step (R-PRX-111, R-PRX-112). */
@QuarkusTest
@TestProfile(CutoverRunTest.Profile.class)
class CutoverRunTest {

    private static final int BLUE_PORT = 19131;
    private static final int GREEN_PORT = 19132;
    private static final String EMPTY = ",\"outbox\":{\"pending\":0,\"deadLetters\":0}";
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
    CaptureMonitor captures;

    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void reset() throws Exception {
        cutoverRun.entryLimit(CutoverRun.ENTRY_LIMIT);
        Mode mode = modes.current().mode();
        if (mode != Mode.BLUE) {
            modes.compareAndSet(mode, Mode.BLUE, "test", "test", cutoverRun.counters());
        }
        modes.setRoute(CaptureRoute.PROXY);
        for (FakeCluster cluster : List.of(blue, green)) {
            cluster.route = "proxy";
            cluster.outbox = EMPTY;
            cluster.routePosts.clear();
        }
        nodes(CaptureRoute.PROXY);
    }

    private HttpRequest.Builder request(String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/" + path))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private CompletableFuture<HttpResponse<String>> cutover(String drain) {
        return http.sendAsync(request("cutover", "{\"mode\":\"GREEN\",\"drain\":\"" + drain + "\"}").build(), HttpResponse.BodyHandlers.ofString());
    }

    private void nodes(CaptureRoute route) {
        for (ClusterName cluster : ClusterName.values()) {
            String node = cluster.name().toLowerCase(java.util.Locale.ROOT) + "-1";
            nodeReports.put(new NodeReport(cluster, node, CaptureState.RECORDING, route, true, true, 1L, 3_600_000L, "run-kc-" + cluster,
                    new NodeReport.View("v1", List.of(node)), List.of(),
                    new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of(), 5_000L), SENT_AT.incrementAndGet()));
        }
        await("both clusters ready").until(() -> readiness.isReady(ClusterName.BLUE) && readiness.isReady(ClusterName.GREEN));
    }

    private void chooseDirect() throws Exception {
        nodes(CaptureRoute.PROXY);
        var waiting = http.sendAsync(request("route", "{\"route\":\"direct\"}").build(), HttpResponse.BodyHandlers.ofString());
        await("both clusters told direct").until(() -> blue.route.equals("direct") && green.route.equals("direct"));
        nodes(CaptureRoute.DIRECT);
        var response = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
    }

    @Test
    void theEntryStepWritesProxyAndWaitsForTheNodesBeforeTheDrainStarts() throws Exception {
        blue.outbox = EMPTY;
        green.outbox = EMPTY;
        chooseDirect();

        var response = cutover("1h");
        await("proxy written to both capture records").until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));
        await("the nodes still report direct").during(Duration.ofMillis(300)).until(() -> !response.isDone() && modes.current().mode() == Mode.BLUE);
        assertEquals(CaptureRoute.DIRECT, modes.current().route());

        nodes(CaptureRoute.PROXY);
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode(), response.get().body());
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        assertEquals("proxy", blue.route);
        assertEquals("proxy", green.route);
        assertEquals(CaptureRoute.DIRECT, modes.current().route());
    }

    @Test
    void anOlderDirectWriteInFlightCannotApplyAfterTheProxyWrite() throws Exception {
        chooseDirect();
        blue.routePosts.clear();
        var release = new CompletableFuture<Void>();
        blue.postHold = release;
        int arrived = blue.postsArrived.get();
        captures.pushAll();
        await("the older direct write reaches BLUE").until(() -> blue.postsArrived.get() > arrived);
        blue.postHold = CompletableFuture.completedFuture(null);

        var response = cutover("1h");
        await("the proxy write waits for the older one").during(Duration.ofMillis(500))
                .until(() -> blue.postsArrived.get() == arrived + 1 && !response.isDone());
        release.complete(null);
        await("proxy written after the older direct write").until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));

        nodes(CaptureRoute.PROXY);
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
        await("direct does not return during the drain").during(Duration.ofMillis(300)).until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));
        assertEquals("proxy", blue.routePosts.get(blue.routePosts.size() - 1));
    }

    @Test
    void theEntryStepWaitsForTheOutboxesToEmpty() throws Exception {
        chooseDirect();
        blue.outbox = ",\"outbox\":{\"pending\":2,\"deadLetters\":0,\"oldestCreatedAt\":1}";
        nodes(CaptureRoute.PROXY);

        var response = cutover("1h");
        await("the outbox of BLUE has entries").during(Duration.ofMillis(300)).until(() -> !response.isDone() && modes.current().mode() == Mode.BLUE);

        blue.outbox = EMPTY;
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
    }

    @Test
    void refusesWithTheNodesItWaitedForWhenTheBoundExpires() throws Exception {
        chooseDirect();
        cutoverRun.entryLimit(Duration.ofMillis(400));

        var response = cutover("1h").get(10, TimeUnit.SECONDS);
        Refusals.assertRefusal(response, 409, StatusCode.ROUTE_NOT_PROXY, "node blue-1 of cluster BLUE still reports the route direct", "route proxy");
        assertTrue(response.body().contains("node green-1 of cluster GREEN"), response.body());
        assertEquals(Mode.BLUE, modes.current().mode());
        assertEquals(CaptureRoute.DIRECT, modes.current().route());
        await("the chosen route restored").until(() -> blue.route.equals("direct") && green.route.equals("direct"));
    }

    @Test
    void refusesWithTheOutboxEntriesItWaitedForWhenTheBoundExpires() throws Exception {
        chooseDirect();
        nodes(CaptureRoute.PROXY);
        green.outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":1,\"oldestCreatedAt\":1}";
        cutoverRun.entryLimit(Duration.ofMillis(400));

        var response = cutover("1h").get(10, TimeUnit.SECONDS);
        Refusals.assertRefusal(response, 409, StatusCode.OUTBOX_NOT_EMPTY, "the outbox of cluster GREEN has 0 pending entries and 1 dead letter", "dead letters");
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    @Test
    void theClosingStepDoesNotWaitForTheOutboxAndRestoresTheChosenRoute() throws Exception {
        chooseDirect();
        var started = cutover("1s");
        nodes(CaptureRoute.PROXY);
        assertEquals(200, started.get(10, TimeUnit.SECONDS).statusCode());
        green.outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":1,\"oldestCreatedAt\":1}";
        blue.outbox = ",\"outbox\":{\"pending\":1,\"deadLetters\":0,\"oldestCreatedAt\":1}";

        await("the cutover finished").atMost(Duration.ofSeconds(10)).until(() -> modes.current().mode() == Mode.GREEN);
        await("the chosen route restored").atMost(Duration.ofSeconds(10)).until(() -> blue.route.equals("direct") && green.route.equals("direct"));
    }

    @Test
    void aCutoverWithTheProxyRouteNeverWritesTheRoute() throws Exception {
        nodes(CaptureRoute.PROXY);
        var response = cutover("0s").get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
        await("the cutover finished").atMost(Duration.ofSeconds(10)).until(() -> modes.current().mode() == Mode.GREEN);
        assertFalse(blue.routePosts.contains("direct") || green.routePosts.contains("direct"));
    }
}
