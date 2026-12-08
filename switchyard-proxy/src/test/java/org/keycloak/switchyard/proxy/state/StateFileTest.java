// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;

/**
 * Starts the Quarkus application with the state file enabled in a directory that an earlier start left behind (R-PRX-28, R-PRX-31, R-PRX-32).
 * The profile seeds the directory through a {@link FileStateStore}, as an earlier run of the proxy does, so the new application must keep that mode
 * and not take {@code switchyard.initial-mode}; the test then shows that a cutover is persisted and a failed write answers {@code 503}.
 */
@QuarkusTest
@TestProfile(StateFileTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StateFileTest {

    private static final int PORT = 19093;
    private static final Path DIRECTORY = Path.of("target", "state-file-test").toAbsolutePath();
    private static Vertx vertx;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                deleteDirectory();
                var earlier = FileStateStore.open(DIRECTORY, Mode.BLUE, Clock.systemUTC());
                earlier.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            return Map.of(
                    "switchyard.state.enabled", "true",
                    "switchyard.state.directory", DIRECTORY.toString(),
                    "switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.green.url", "http://localhost:" + PORT,
                    "switchyard.readiness.interval", "20ms");
        }

        private static void deleteDirectory() throws java.io.IOException {
            if (Files.exists(DIRECTORY)) {
                try (var files = Files.walk(DIRECTORY)) {
                    files.sorted(Comparator.reverseOrder()).forEach(p -> {
                        p.toFile().setWritable(true);
                        p.toFile().delete();
                    });
                }
            }
        }
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    StateStore state;

    @Inject
    ReadinessMonitor readiness;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startStub() throws Exception {
        vertx = Vertx.vertx();
        vertx.createHttpServer().requestHandler(r -> r.response().putHeader("Content-Type", "application/json").end(
                "{\"cluster\":\"GREEN\",\"record\":{\"state\":\"SLEEPING\",\"storedAt\":1},"
                        + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}"))
                .listen(PORT).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopStub() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> cutover(Mode mode, String drain) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/cutover"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"" + mode + "\",\"drain\":\"" + drain + "\"}")).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Mode modeInFile() throws Exception {
        return Mode.valueOf(new ObjectMapper().readTree(DIRECTORY.resolve("switchyard-state.json").toFile()).get("mode").asText());
    }

    // D-199
    @Test
    void keepsRunningTrueInTheStateFileWhileTheProxyRuns() throws Exception {
        assertTrue(new ObjectMapper().readTree(DIRECTORY.resolve("switchyard-state.json").toFile()).path("running").asBoolean());
    }

    @Test
    @Order(1)
    void keepsTheModeOfTheEarlierStartAndPersistsEachCutover() throws Exception {
        assertEquals(Mode.DRAINING_TO_GREEN, state.current().mode());
        assertNotNull(state.current().drainDeadline(), "a drain from an earlier start without a deadline gets one");
        await("green to be ready").pollInterval(Duration.ofMillis(5)).until(() -> readiness.isReady(ClusterName.GREEN));

        try {
            // Windows keeps a directory writable whatever its read-only flag says, so the failed write is tested elsewhere only.
            if (DIRECTORY.toFile().setWritable(false) && !Files.isWritable(DIRECTORY)) {
                HttpResponse<String> response = cutover(Mode.GREEN, "0s");
                Refusals.assertRefusal(response, 503, StatusCode.STATE_FILE_NOT_WRITABLE, "switchyard-state.json", "make the state directory writable");
            }
        } finally {
            DIRECTORY.toFile().setWritable(true);
        }
        assertEquals(Mode.DRAINING_TO_GREEN, state.current().mode());
        assertEquals(Mode.DRAINING_TO_GREEN, modeInFile());

        assertEquals(200, cutover(Mode.GREEN, "0s").statusCode());
        await("the closing step to switch").pollInterval(Duration.ofMillis(5)).until(() -> state.current().mode() == Mode.GREEN);
        assertEquals(Mode.GREEN, modeInFile());
        assertEquals("cutover", state.current().changedBy());
    }

    // R-STA-17; runs after the cutover to GREEN, as a clear while draining keeps the drain's entry
    @Test
    @Order(2)
    void clearingTheTimelineStartsANewOneWithTheCallerAndSurvivesARestart() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/timeline/clear"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var body = new ObjectMapper().readTree(response.body());
        assertEquals(1, body.get("entries").size());
        assertEquals("CLEARED", body.get("entries").get(0).get("kind").asText());
        assertTrue(body.get("entries").get(0).get("by").asText().contains("127.0.0.1") || body.get("entries").get(0).get("by").asText().contains(":1"));
        assertEquals(0, body.get("dropped").asInt());

        var unauthenticated = http.send(HttpRequest.newBuilder(request.uri()).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthenticated.statusCode());

        var reopened = FileStateStore.open(DIRECTORY, Mode.BLUE, Clock.systemUTC()).current().timeline();
        assertEquals(Timeline.Kind.CLEARED, reopened.entries().get(0).kind());

        var status = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").GET().build(), HttpResponse.BodyHandlers.ofString());
        var timeline = new ObjectMapper().readTree(status.body()).get("timeline");
        assertEquals("CLEARED", timeline.get("entries").get(0).get("kind").asText());
        assertTrue(timeline.get("entries").get(0).get("at").isTextual());
    }
}
