// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.images.builder.Transferable;

/** Orderly departures of serving and import processes on the two supported Keycloak versions (A-87). */
class NodeDepartureIT {

    private static final Duration TIMEOUT = Duration.ofMinutes(2);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    private static List<String> nodes(String cluster) {
        return environment.proxy().status().path("targets").path(cluster).path("nodes").valueStream()
                .map(node -> node.path("name").asText()).toList();
    }

    @Test
    void servingNodesDepartOnAnOrderlyStop() {
        for (String cluster : List.of("BLUE", "GREEN")) {
            Await.until(TIMEOUT, cluster + " reports its serving node", () -> nodes(cluster).size() == 1);
            String name = nodes(cluster).getFirst();
            boolean stopped = false;
            try {
                if ("BLUE".equals(cluster)) {
                    environment.stopBlue();
                } else {
                    environment.stopGreen();
                }
                stopped = true;
                assertFalse(nodes(cluster).contains(name), cluster + " removed the departing node before its container exited");
                assertTrue(environment.proxy().logs().contains("Node " + name + " of " + cluster + " departed"));
            } finally {
                if (stopped) {
                    if ("BLUE".equals(cluster)) {
                        environment.startStoppedBlue();
                    } else {
                        environment.startStoppedGreen();
                    }
                    Await.until(TIMEOUT, cluster + " serves and reports after restart",
                            () -> environment.proxy().status().path("targets").path(cluster).path("ready").asBoolean() && !nodes(cluster).isEmpty());
                }
            }
        }
    }

    @Test
    void independentImportProcessesDepartWithoutHoldingTheDirectRouteBack() throws Exception {
        SharedEnvironment.awaitDelivered(environment);
        try {
            environment.proxy().capture("SLEEPING");
            awaitCapture("SLEEPING");
            long blueAccepted = SharedEnvironment.accepted("BLUE");
            long greenAccepted = SharedEnvironment.accepted("GREEN");
            for (String cluster : List.of("BLUE", "GREEN")) {
                importOn(cluster);
            }
            assertEquals(blueAccepted, SharedEnvironment.accepted("BLUE"), "no imported changes were sent to BLUE");
            assertEquals(greenAccepted, SharedEnvironment.accepted("GREEN"), "no imported changes were sent to GREEN");
        } finally {
            environment.proxy().capture("RECORDING");
            awaitCapture("RECORDING");
        }
        try {
            Await.until(TIMEOUT, "both clusters reach their peers", () -> {
                JsonNode targets = environment.proxy().status().path("targets");
                return List.of("BLUE", "GREEN").stream().allMatch(cluster -> targets.path(cluster).path("nodes").valueStream()
                        .allMatch(node -> node.path("peerConfigured").asBoolean() && node.path("peerReachable").asBoolean()));
            });
            environment.proxy().route("direct");
        } finally {
            environment.proxy().route("proxy");
        }
    }

    private static void awaitCapture(String state) {
        Await.until(TIMEOUT, "both clusters report " + state, () -> {
            JsonNode targets = environment.proxy().status().path("targets");
            return List.of("BLUE", "GREEN").stream().allMatch(cluster -> {
                JsonNode target = targets.path(cluster);
                return state.equals(target.path("capture").path("state").asText())
                        && !target.path("nodes").isEmpty()
                        && target.path("nodes").valueStream().allMatch(node -> state.equals(node.path("captureState").asText()));
            });
        });
    }

    private static void importOn(String cluster) throws Exception {
            KeycloakNode serving = "BLUE".equals(cluster) ? environment.blueNode() : environment.greenNode();
            Await.until(TIMEOUT, cluster + " reports its serving node", () -> nodes(cluster).size() == 1);
            String servingName = nodes(cluster).getFirst();
            String realm = "departure-" + UUID.randomUUID();
            String path = "/opt/keycloak/data/import/" + realm + ".json";
            var representation = JSON.createObjectNode().put("realm", realm).put("enabled", true);
            var users = representation.putArray("users");
            for (int i = 0; i < 100; i++) {
                users.addObject().put("username", "user-" + i).put("enabled", true);
            }
            String before = environment.proxy().logs();
            serving.container().copyFileToContainer(Transferable.of(JSON.writeValueAsBytes(representation)), path);
            try {
                var result = serving.container().execInContainer("env", "KC_HTTP_MANAGEMENT_PORT=9001",
                        "/opt/keycloak/bin/kc.sh", "import", "--optimized", "--file", path, "--override=false");
                assertEquals(0, result.getExitCode(), result.getStdout() + result.getStderr());
                String logs = environment.proxy().logs().substring(before.length());
                var matcher = Pattern.compile("Node (\\S+) of " + cluster + " reports for the first time").matcher(logs);
                var imports = new ArrayList<String>();
                while (matcher.find()) {
                    if (!servingName.equals(matcher.group(1))) {
                        imports.add(matcher.group(1));
                    }
                }
                assertEquals(1, imports.size(), "the separate import reports once: " + logs);
                assertTrue(result.getStdout().contains("nodeName=" + imports.getFirst() + ",")
                        && result.getStdout().contains("cacheCluster=null"), "the import reports independently of the serving cluster");
                assertTrue(logs.contains("Node " + imports.getFirst() + " of " + cluster + " departed"), logs);
                assertFalse(nodes(cluster).contains(imports.getFirst()));
                assertTrue(nodes(cluster).contains(servingName), "the serving process remains");
            } finally {
                serving.container().execInContainer("rm", "-f", path);
                serving.admin().post("/master/clear-realm-cache", Map.of());
                serving.admin().post("/master/clear-user-cache", Map.of());
                serving.admin().delete("/" + realm);
            }
    }
}
