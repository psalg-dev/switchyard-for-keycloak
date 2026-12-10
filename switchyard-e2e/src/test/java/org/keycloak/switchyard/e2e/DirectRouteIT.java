// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The direct route (T-307): the nodes send to the other cluster's apply endpoint and not to the proxy, what the other cluster cannot receive waits in
 * the outbox, and a drain and a rollback hand the nodes over to the proxy and back.
 */
class DirectRouteIT {

    private static final String OUTBOX = REALM_PATH + "/switchyard/outbox";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @BeforeEach
    void chooseDirect() {
        assumeTrue(E2eSettings.atLeast(E2eSettings.load().greenVersion(), "26.7.0"), "GREEN has an outbox from Keycloak 26.7 on");
        awaitDelivered();
        Await.until(TIMEOUT, "every node reaching the other cluster", () -> {
            JsonNode targets = environment.proxy().status().path("targets");
            return nodes(targets, "BLUE").allMatch(node -> node.path("peerConfigured").asBoolean() && node.path("peerReachable").asBoolean())
                    && nodes(targets, "GREEN").allMatch(node -> node.path("peerConfigured").asBoolean() && node.path("peerReachable").asBoolean());
        });
        environment.proxy().route("direct");
        awaitNodeRoute("direct");
    }

    @AfterEach
    void restore() {
        ProxyNode proxy = environment.proxy();
        environment.blueNode().unpause();
        if (!"BLUE".equals(proxy.status().path("mode").asText())) {
            proxy.cutover("BLUE");
        }
        awaitDelivered();
        proxy.route("proxy");
        awaitNodeRoute("proxy");
    }

    @Test
    void directRouteReplicatesWithoutTheProxyAndKeepsEntriesForAPausedCluster() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        assertEquals("direct", environment.proxy().status().path("route").asText());

        long blueAccepted = accepted("BLUE");
        long greenAccepted = accepted("GREEN");
        String sid = sid(new Browser(environment.publicUrl(), blueNode.baseUrl()).login(user.username(), user.password(), clientSecret));
        Await.until(TIMEOUT, "BLUE's session on GREEN without the proxy", () -> session(greenNode, user.id(), sid) != null);

        TestUser paused = createUser(blueNode);
        awaitDelivered();
        String pausedSid;
        environment.blueNode().pause();
        try {
            pausedSid = sid(new Browser(environment.publicUrl(), greenNode.baseUrl()).login(paused.username(), paused.password(), clientSecret));
            Await.until(TIMEOUT, "an entry of GREEN's session while BLUE is paused",
                    () -> entities(greenNode.admin().get(OUTBOX).get("pending")).contains("session:" + pausedSid));
        } finally {
            blueNode.unpause();
        }

        Await.until(TIMEOUT, "GREEN's entries sent", () -> !entities(greenNode.admin().get(OUTBOX).get("pending")).contains("session:" + pausedSid));
        Await.until(TIMEOUT, "GREEN's session on BLUE", () -> session(blueNode, paused.id(), pausedSid) != null);
        assertEquals(blueAccepted, accepted("BLUE"), "nothing went to the proxy for BLUE");
        assertEquals(greenAccepted, accepted("GREEN"), "nothing went to the proxy for GREEN");
        assertEquals("direct", environment.proxy().status().path("route").asText());
    }

    @Test
    void drainAndRollbackUseTheProxyAndRestoreTheDirectRoute() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        awaitDelivered();

        proxy.cutover("GREEN", Duration.ofSeconds(10));
        awaitNodeRoute("proxy");
        assertEquals("direct", proxy.status().path("route").asText(), "the drain keeps the route the operator chose");
        long viaProxy = accepted("BLUE") + accepted("GREEN");
        String sid = sid(new Browser(environment.publicUrl(), environment.publicUrl()).login(user.username(), user.password(), clientSecret));
        proxy.awaitMode("GREEN");
        awaitDelivered();
        assertTrue(accepted("BLUE") + accepted("GREEN") > viaProxy, "the proxy carried the change of the drain");
        assertTrue(session(greenNode, user.id(), sid) != null, "the session on GREEN");
        awaitNodeRoute("direct");

        proxy.cutover("BLUE");
        awaitDelivered();
        assertEquals("direct", proxy.status().path("route").asText());
        awaitNodeRoute("direct");

        TestUser after = createUser(blueNode);
        awaitDelivered();
        long blueAccepted = accepted("BLUE");
        long greenAfter = accepted("GREEN");
        String afterSid = sid(new Browser(environment.publicUrl(), blueNode.baseUrl()).login(after.username(), after.password(), clientSecret));
        Await.until(TIMEOUT, "the session after the rollback on GREEN without the proxy", () -> session(greenNode, after.id(), afterSid) != null);
        assertEquals(blueAccepted, accepted("BLUE"));
        assertEquals(greenAfter, accepted("GREEN"));
    }

    private static void awaitNodeRoute(String route) {
        Await.until(TIMEOUT, "every node on the route " + route, () -> {
            JsonNode targets = environment.proxy().status().path("targets");
            return nodes(targets, "BLUE").allMatch(node -> route.equals(node.path("route").asText()))
                    && nodes(targets, "GREEN").allMatch(node -> route.equals(node.path("route").asText()));
        });
    }

    private static java.util.stream.Stream<JsonNode> nodes(JsonNode targets, String cluster) {
        return targets.path(cluster).path("nodes").valueStream();
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static List<String> entities(JsonNode entries) {
        return entries.valueStream().map(entry -> entry.get("entity").asText()).toList();
    }
}
