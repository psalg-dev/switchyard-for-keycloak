// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.Arc;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.RawRequest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.freeze.WriteStats;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The proxy in front of a Keycloak on the relative path {@code /my-keycloak}, as both cluster URLs name it (R-PRX-67109 … R-PRX-67112). */
@QuarkusTest
@TestProfile(ContextPathTest.Profile.class)
class ContextPathTest {

    private static final int BLUE_PORT = 18081;
    private static final int GREEN_PORT = 18082;
    private static final String PREFIX = "/my-keycloak";

    /** An application of its own, as no other class serves Keycloak on a relative path. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT + PREFIX,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT + PREFIX);
        }
    }

    private static Vertx vertx;
    private static FakeCluster blue;
    private static FakeCluster green;

    @TestHTTPResource
    URL publicUrl;

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    StateStore modes;

    @Inject
    WriteStats stats;

    @Inject
    ObjectMapper mapper;

    @Inject
    SwitchyardEventStore store;

    @Inject
    RequestHold hold;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void startClusters() throws Exception {
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.RECORDING, true, PREFIX);
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.RECORDING, true, PREFIX);
        blue.start();
        green.start();
    }

    @AfterAll
    static void stopClusters() throws Exception {
        blue.stop();
        green.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        // the stubs are gone, so the next test class of this application must not find them ready
        ReadinessMonitor readiness = Arc.container().instance(ReadinessMonitor.class).get();
        await("both clusters no longer ready").atMost(Duration.ofSeconds(10))
                .until(() -> !readiness.isReady(ClusterName.BLUE) && !readiness.isReady(ClusterName.GREEN));
    }

    @BeforeEach
    void recording() {
        blue.requests.clear();
        green.requests.clear();
        blue.lastBody = null;
        modes.setCapture(CaptureState.RECORDING, "test");
    }

    @AfterEach
    void sleeping() {
        modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
        modes.setCapture(CaptureState.SLEEPING, "test");
    }

    @Test
    void theExtensionsEndpointsAnswer404BelowTheRelativePathAndOutsideIt() throws Exception {
        for (String path : List.of(PREFIX + "/realms/master/switchyard/capture", PREFIX + "/admin/realms/r/switchyard/resync",
                "/foo/.." + PREFIX + "/realms/r/switchyard/apply", "/realms/master/switchyard/capture")) {
            assertEquals(404, send("GET", path, null).statusCode(), path);
        }
        assertEquals(List.of(), blue.requests, "a blocked path reaches no upstream");
        assertEquals(List.of(), green.requests, "a blocked path reaches no upstream");
    }

    @Test
    void aFrozenWriteBelowTheRelativePathIsRefusedWhileRecording() throws Exception {
        long before = stats.refused().getOrDefault(StatusCode.STRUCTURAL_FREEZE, 0L);
        var response = send("POST", PREFIX + "/admin/realms/r/clients", "{}");
        assertEquals(409, response.statusCode(), response.body());
        assertEquals(before + 1, stats.refused().getOrDefault(StatusCode.STRUCTURAL_FREEZE, 0L), "a frozen rule refused it, not the unknown write");
        assertEquals(List.of(), blue.requests, "a refusal reaches no upstream");
    }

    @Test
    void anUnknownWriteIsKeyedWithoutTheRelativePath() throws Exception {
        var response = send("POST", PREFIX + "/admin/realms/r/my-extension/x", "{}");
        assertEquals(409, response.statusCode(), response.body());
        assertTrue(stats.unknown().keySet().stream().anyMatch(key -> key.startsWith("POST /admin/realms/{realm}/my-extension")), stats.unknown().toString());
        assertTrue(stats.unknown().keySet().stream().noneMatch(key -> key.contains("my-keycloak")), stats.unknown().toString());
    }

    @Test
    void aBatchIsDeliveredBelowTheRelativePath() throws Exception {
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L,
                List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY)), null, null);
        var response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(batch))).build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() == 200 || response.statusCode() == 202, response.body());
        await("the delivery to GREEN").atMost(Duration.ofSeconds(10)).until(() -> green.requests.contains("POST " + PREFIX + "/realms/master/switchyard/apply"));
    }

    @Test
    void aTokenRequestLosesTheMarkerOfItsCodeBelowTheRelativePath() throws Exception {
        var response = send("POST", PREFIX + "/realms/r/protocol/openid-connect/token", "grant_type=authorization_code&code=abc.def~sy-blue",
                "application/x-www-form-urlencoded");
        assertEquals(404, response.statusCode());
        assertEquals("grant_type=authorization_code&code=abc.def", blue.lastBody);
    }

    @Test
    void aTokenRequestIsHeldWhileADrainQueuesItsSessionBelowTheRelativePath() throws Exception {
        // the batch stays in flight to GREEN until the test lets the fake cluster answer
        green.applyHold = new CompletableFuture<>();
        try {
            long heldBefore = hold.held(ClusterName.GREEN);
            assertTrue(modes.compareAndSet(modes.current().mode(), Mode.DRAINING_TO_GREEN, "test"));
            store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "r", 1L,
                    List.of("u2"), List.of("s2"), null, List.of(SwitchyardItem.of(new SessionLogout("s2", "u2"), NONCE, BODY)), null, null));
            var response = http.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + PREFIX + "/realms/r/protocol/openid-connect/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("refresh_token=" + jwt("{\"sub\":\"u2\",\"sid\":\"s2\"}"))).build(), HttpResponse.BodyHandlers.ofString());
            await("the token request held").atMost(Duration.ofSeconds(10)).until(() -> hold.held(ClusterName.GREEN) == heldBefore + 1);
            assertFalse(response.isDone(), "the request is held until the batch is delivered");
            assertFalse(green.requests.stream().anyMatch(request -> request.contains("/token")), "the held request reached no cluster");
            green.applyHold.complete(null);
            assertEquals(404, response.get(10, TimeUnit.SECONDS).statusCode());
            assertTrue(green.requests.contains("POST " + PREFIX + "/realms/r/protocol/openid-connect/token"), green.requests.toString());
        } finally {
            green.applyHold.complete(null);
        }
    }

    @Test
    void aFlowContinuationFollowsItsMarkerBelowTheRelativePath() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.DRAINING_TO_GREEN, "test"));
        send("GET", PREFIX + "/realms/r/login-actions/authenticate", null, null, "Cookie", "AUTH_SESSION_ID=a~sy-blue");
        assertEquals(1, blue.requests.size(), "the marker names BLUE");
        assertEquals(List.of(), green.requests);
    }

    @Test
    void thePathReachesTheClusterUnchanged() throws Exception {
        send("GET", PREFIX + "/realms/r/account", null);
        assertEquals(List.of("GET " + PREFIX + "/realms/r/account"), blue.requests);
    }

    @Test
    void anAbsoluteFormWriteIsRefusedWhileRecording() throws Exception {
        long before = stats.refused().getOrDefault(StatusCode.STRUCTURAL_FREEZE, 0L);
        assertEquals(409, RawRequest.send(publicUrl.getPort(), "POST", "http://localhost:" + publicUrl.getPort() + PREFIX + "/admin/realms/r/clients",
                "application/json", "{}"));
        assertEquals(before + 1, stats.refused().getOrDefault(StatusCode.STRUCTURAL_FREEZE, 0L), "a frozen rule refused it");
        assertEquals(List.of(), blue.requests, "a refusal reaches no upstream");
    }

    private static String jwt(String payload) {
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".signature";
    }

    private HttpResponse<String> send(String method, String path, String body, String contentType, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
