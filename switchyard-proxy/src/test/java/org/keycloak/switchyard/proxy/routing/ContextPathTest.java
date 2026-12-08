// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.freeze.WriteStats;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The proxy in front of a Keycloak on the relative path {@code /my-keycloak}, as both cluster URLs name it (R-PRX-109 … R-PRX-112). */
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
        modes.setCapture(CaptureState.RECORDING, "test");
    }

    @AfterEach
    void sleeping() {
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

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
