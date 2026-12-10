// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * {@code GREEN} runs with Keycloak's {@code stateless} feature, which disables the user cache, and captures after the switch to
 * {@code GREEN}, while {@code BLUE} applies (R-E2E-7, D-48).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class StatelessIT {

    private static SwitchyardEnvironment environment;
    private static String clientSecret;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxy();
        environment.cloneBlueDatabase();
        // 26.8.2 requires a cluster name with stateless and embedded Infinispan (SC-3)
        environment.startStatelessGreen(Map.of("KC_CACHE_EMBEDDED_CLUSTER_NAME", "switchyard-green"));
        clientSecret = environment.secrets().clientSecret();
        awaitDelivered();
        environment.proxy().cutover("GREEN");
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    private static void awaitDelivered() {
        SharedEnvironment.awaitDelivered(environment);
    }

    /**
     * R-CAP-14: a second stateless node of GREEN forms a cache cluster of its own on the same database, and each node reports both
     * cache clusters with their members; the first node sees the second one at its next refresh at the latest.
     */
    @Test
    void nodesReportTheCacheClustersThatShareTheirDatabase() {
        environment.startSecondStatelessGreen(Map.of("KC_CACHE_EMBEDDED_CLUSTER_NAME", "switchyard-green-2"));
        Await.until(SharedEnvironment.TIMEOUT, "both GREEN nodes report both cache clusters", () -> {
            JsonNode nodes = environment.proxy().status().path("targets").path("GREEN").path("nodes");
            if (nodes.size() != 2) {
                return false;
            }
            for (JsonNode node : nodes) {
                JsonNode sharedDatabase = node.path("sharedDatabase");
                if (sharedDatabase.size() != 2) {
                    return false;
                }
                for (JsonNode cluster : sharedDatabase) {
                    JsonNode members = cluster.path("members");
                    if (members.size() != 1 || "(starting)".equals(members.get(0).asText())) {
                        return false;
                    }
                }
            }
            return true;
        });
        JsonNode nodes = environment.proxy().status().path("targets").path("GREEN").path("nodes");
        Map<String, String> clusterOf = new TreeMap<>();
        nodes.forEach(node -> clusterOf.put(node.get("cacheCluster").asText(), node.get("name").asText()));
        assertEquals(Set.of("switchyard-green", "switchyard-green-2"), clusterOf.keySet());
        for (JsonNode node : nodes) {
            assertEquals(1, node.path("view").path("members").size(), node.toString());
            for (JsonNode shared : node.get("sharedDatabase")) {
                assertEquals(1, shared.get("members").size(), node.toString());
                assertEquals(clusterOf.get(shared.get("name").asText()), shared.get("members").get(0).asText(), node.toString());
            }
        }
    }

    private static Browser browser(KeycloakNode node) {
        return new Browser(environment.publicUrl(), node.baseUrl());
    }

    /** Step 3 on GREEN: an access token revoked through the proxy is inactive on BLUE, which applies it as a single-use record (SC-1). */
    @Test
    void accessTokenRevokedOnGreenIsInactiveOnBlue() {
        TestUser user = createUser(environment.greenNode());
        String accessToken = browser(environment.greenNode()).login(user.username(), user.password(), clientSecret).get("access_token").asText();
        awaitDelivered();
        assertTrue(browser(environment.blueNode()).active(accessToken, clientSecret), "the token on BLUE before the revocation");

        new Browser(environment.publicUrl(), environment.publicUrl()).revokeAccessToken(accessToken, clientSecret);
        awaitDelivered();
        assertFalse(browser(environment.greenNode()).active(accessToken, clientSecret), "the token on GREEN");
        assertFalse(browser(environment.blueNode()).active(accessToken, clientSecret), "the token on BLUE");
    }

    /** CompletenessIT steps 1 and 2 without the user cache: the wrapped user provider and the user model proxies sit directly on the stored users (R-SPI-46, R-SPI-58). */
    @Test
    void credentialWritesWithoutEventsOnGreenReachBlue() {
        CompletenessIT.labelChangeReaches(environment, environment.greenNode(), environment.blueNode());
        CompletenessIT.usedHotpCodeFailsOn(environment, environment.greenNode(), environment.blueNode());
    }
}
