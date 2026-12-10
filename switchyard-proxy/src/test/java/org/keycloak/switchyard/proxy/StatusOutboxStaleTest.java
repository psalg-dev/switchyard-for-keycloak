// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The proxy keeps the last capture report of a cluster that stops answering, so this test runs in an application of its own,
 * where no other test finds the stale counts it leaves (R-STA-8, R-STA-31).
 */
@QuarkusTest
@TestProfile(StatusOutboxStaleTest.Profile.class)
class StatusOutboxStaleTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.status.require-secret", "false");
        }
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    StateStore modes;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    private JsonNode green() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").build();
        return mapper.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body()).get("targets").get("GREEN");
    }

    private String page() throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/")).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static List<String> strings(JsonNode array) {
        var values = new ArrayList<String>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    // R-STA-8: the returns for a cluster that is not ready, needed or not, keep the outbox conditions
    @Test
    void theOutboxConditionsSurviveAClusterThatStopsAnsweringWhetherOrNotItIsNeeded() throws Exception {
        var vertx = Vertx.vertx();
        var green = new FakeCluster(vertx, ClusterName.GREEN, 18082, CaptureState.SLEEPING, true);
        green.outbox = ",\"outbox\":{\"pending\":3,\"deadLetters\":1,\"oldestCreatedAt\":" + (System.currentTimeMillis() - 5_000) + "}";
        green.start();
        Mode previousMode = modes.current().mode();
        try {
            JsonNode current = await("current counts").pollInterval(Duration.ofMillis(20)).until(() -> green(),
                    t -> "REPORTED".equals(t.get("capture").get("outboxState").asText()));
            assertEquals(List.of("OUTBOX_DEAD_LETTERS", "OUTBOX_PENDING"), strings(current.get("codes")));
            green.stop();
            await("GREEN no longer answers").pollInterval(Duration.ofMillis(20)).until(() -> !green().get("ready").asBoolean());

            JsonNode stale = green();
            assertEquals("STALE", stale.get("capture").get("outboxState").asText());
            assertEquals(3, stale.get("capture").get("outbox").get("pending").asLong());
            assertFalse(stale.get("capture").has("state"), "a cluster that does not answer reports no state");
            assertEquals("PROBLEM", stale.get("verdict").asText(), "not needed while Switchyard sleeps, a dead letter still counts");
            assertEquals(List.of("OUTBOX_DEAD_LETTERS", "OUTBOX_PENDING"), strings(stale.get("codes")));
            assertTrue(page().contains("unavailable, last reported 3"), page());

            assertTrue(modes.compareAndSet(previousMode, Mode.GREEN, "test"));
            JsonNode needed = green();
            assertEquals("PROBLEM", needed.get("verdict").asText());
            assertEquals(List.of("NOT_READY", "OUTBOX_DEAD_LETTERS", "OUTBOX_PENDING"), strings(needed.get("codes")));
            assertTrue(page().contains("<strong class=\"Problem\">Problem</strong>: not ready;"), page());
        } finally {
            modes.compareAndSet(modes.current().mode(), previousMode, "test");
            green.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
}
