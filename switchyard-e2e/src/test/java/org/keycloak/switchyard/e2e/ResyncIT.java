// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.clients;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.offlineSession;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The manual resync of a lost dispatch (T-28, R-E2E-4).
 */
class ResyncIT {

    private static final String RESYNC = REALM_PATH + "/switchyard/resync";
    private static final Pattern RESYNC_BODY = Pattern.compile("Dispatch failed for .*; to resync, send (\\{.*})");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void resyncFromTheLogHealsALostProfileUpdate() {
        assumeTrue(!E2eSettings.atLeast(E2eSettings.load().blueVersion(), "26.7.0"),
                "from Keycloak 26.7 on a failed dispatch writes an outbox entry instead of the log's resync request, as OutboxIT shows");
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        ObjectNode representation = (ObjectNode) blueNode.admin().get(path);
        representation.put("firstName", "Healed");
        String body;
        environment.proxy().pause();
        try {
            blueNode.admin().put(path, representation);
            body = resyncBody(blueNode, user.id());
        } finally {
            environment.proxy().unpause();
        }
        assertEquals("{\"users\":[\"" + user.id() + "\"],\"sessions\":[]}", body);
        awaitDelivered();
        // The proxy may still read the timed-out request after the pause, so put GREEN back to the state that missed the update.
        apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null,
                List.of(new UserUpsert(user.id(), null, null, null, "Test", null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null)), null, null));
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        // D-85: the administrator sends the resync to the cluster that sent the batch, not through the proxy.
        HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, body);
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
        assertEquals("Healed", greenNode.admin().get(path).get("firstName").asText());
    }

    // R-RSY-5: BLUE holds a revocation that GREEN missed, as an applied batch produces no batch
    @Test
    void resyncOfRevokedTokensHealsALostRevocationAndSkipsTokensTheSourceDoesNotHave() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(blueNode);
        String revoked = new Browser(environment.publicUrl(), blueNode.baseUrl()).login(user.username(), user.password(), clientSecret)
                .get("access_token").asText();
        String kept = new Browser(environment.publicUrl(), blueNode.baseUrl()).login(user.username(), user.password(), clientSecret)
                .get("access_token").asText();
        awaitDelivered();
        String revokedId = Browser.claims(revoked).get("jti").asText();
        long expiresAt = Browser.claims(revoked).get("exp").asLong() * 1000;
        apply(blueNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.GREEN, "26.6.4", List.of(), List.of(), null,
                List.of(new TokenRevoke(revokedId, expiresAt)), null, null));
        Browser onGreen = new Browser(environment.publicUrl(), greenNode.baseUrl());
        assertFalse(new Browser(environment.publicUrl(), blueNode.baseUrl()).active(revoked, clientSecret), "the token on BLUE");
        assertTrue(onGreen.active(revoked, clientSecret), "the token on GREEN before the resync");

        String body = "{\"revokedTokens\":[{\"id\":\"" + revokedId + "\",\"expiresAt\":" + expiresAt + "},{\"id\":\""
                + Browser.claims(kept).get("jti").asText() + "\",\"expiresAt\":" + expiresAt + "}]}";
        HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, body);
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
        assertFalse(onGreen.active(revoked, clientSecret), "the healed revocation on GREEN");
        assertTrue(onGreen.active(kept, clientSecret), "a token that BLUE has not revoked");
    }

    // R-E2E-4, D-28: GREEN in the state that a lost sign-out and a lost consent revocation with the online flag leave behind
    @Test
    void resyncOfAUserRemovesTheSessionsAndClientSessionsTheSourceNoLongerHas() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        String sid = Browser.claims(new Browser(environment.publicUrl(), blueNode.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("refresh_token").asText()).get("sid").asText();
        awaitDelivered();
        int now = (int) (System.currentTimeMillis() / 1000);
        String signedOut = UUID.randomUUID().toString();
        String offline = UUID.randomUUID().toString();
        List<SessionSync> leftovers = List.of(
                leftover(signedOut, user, now, null, SwitchyardEnvironment.CLIENT_ID),
                leftover(offline, user, now, Boolean.TRUE, SwitchyardEnvironment.CLIENT_ID),
                // R-APL-16: the batch lists the client sessions of sid, so it keeps the one of the login
                leftover(sid, user, now, null, "account", SwitchyardEnvironment.CLIENT_ID));
        assertEquals(204, apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()),
                List.of(signedOut, offline, sid), null, List.copyOf(leftovers), null, null)).statusCode());
        assertNotNull(session(greenNode, user.id(), signedOut), "the session left by the lost sign-out");
        assertNotNull(offlineSession(greenNode, user.id(), offline), "the offline session left by the lost sign-out");
        assertEquals(List.of("account", SwitchyardEnvironment.CLIENT_ID), clients(greenNode, user.id(), sid), "the client session left by the lost revocation");

        HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
        assertNull(session(greenNode, user.id(), signedOut), "the resync removes the online session BLUE does not have");
        assertNull(offlineSession(greenNode, user.id(), offline), "the resync removes the offline session BLUE does not have");
        assertEquals(clients(blueNode, user.id(), sid), clients(greenNode, user.id(), sid), "the resync removes the client session BLUE does not have");
    }

    private static SessionSync leftover(String sid, TestUser user, int now, Boolean offline, String... clientIds) {
        return new SessionSync(sid, user.id(), user.username(), "127.0.0.1", "openid-connect", false, now, now, "LOGGED_IN", Map.of(),
                Arrays.stream(clientIds).map(clientId -> new ClientSessionSnapshot(clientId, null, null, now, now, Map.of())).toList(), offline);
    }

    @Test
    void proxyRejectsAResyncFromTheInactiveCluster() {
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        String body = "{\"users\":[\"" + user.id() + "\"]}";

        HttpResponse<String> fromGreen = environment.greenNode().admin().send("POST", RESYNC, body);
        assertEquals(409, fromGreen.statusCode(), fromGreen.body());
        assertTrue(fromGreen.body().contains("\"reason\"") && fromGreen.body().contains("\"next\""), fromGreen.body());
    }

    // R-RSY-2: unlike a captured batch, a resync fails when the guard times out
    @Test
    void resyncFailsWhileTheUsersRowStaysLocked() {
        KeycloakNode blueNode = environment.blueNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        CompletableFuture<String> lock = holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "4.2");
        try {
            HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
            assertEquals(503, response.statusCode(), response.body());
            assertTrue(response.body().contains("\"locked\""), response.body());
        } finally {
            lock.join();
        }
    }

    // R-RSY-10, D-269: the resync waits for the proxy only as long as a live dispatch, so the user's live writes do not wait longer
    @Test
    void resyncAgainstAStalledProxyGivesUpWithinTheDispatchTimeout() {
        KeycloakNode blueNode = environment.blueNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        environment.proxy().pause();
        try {
            long start = System.nanoTime();
            HttpResponse<String> response = blueNode.admin().send("POST", RESYNC, "{\"users\":[\"" + user.id() + "\"]}");
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            assertEquals(502, response.statusCode(), response.body());
            assertTrue(response.body().contains("request the resync again"), response.body());
            // the tests' dispatch timeout is 2s; before R-RSY-10 the resync waited 10s
            assertTrue(took.compareTo(Duration.ofSeconds(6)) < 0, "the resync took " + took);

            ObjectNode representation = (ObjectNode) blueNode.admin().get(path);
            representation.put("firstName", "Live");
            blueNode.admin().put(path, representation);
            assertEquals("Live", blueNode.admin().get(path).get("firstName").asText(), "the live write of the same user");
        } finally {
            environment.proxy().unpause();
        }
        awaitDelivered();
    }

    @Test
    void invalidAndUnauthorizedRequestsAreRejected() throws IOException, InterruptedException {
        KeycloakNode blueNode = environment.blueNode();
        HttpResponse<String> empty = blueNode.admin().send("POST", RESYNC, "{\"users\":[],\"sessions\":[]}");
        assertEquals(400, empty.statusCode(), empty.body());

        TestUser user = createUser(blueNode);
        String accessToken = new Browser(environment.publicUrl(), blueNode.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("access_token").asText();
        HttpRequest request = HttpRequest.newBuilder(URI.create(blueNode.baseUrl() + "/admin/realms" + RESYNC))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString("{\"users\":[\"" + user.id() + "\"]}")).build();
        // from 26.8.2, Keycloak refuses a token without the Admin API's audience and scope as unauthenticated (CVE-2026-19688)
        int refused = E2eSettings.atLeast(E2eSettings.load().blueVersion(), "26.8.2") ? 401 : 403;
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertEquals(refused, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    // R-RSY-8, D-228: the proxy's endpoint for parked keys, next to apply and behind the shared secret
    @Test
    void theProxysEndpointResyncsWithTheSharedSecret() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        TestUser user = createUser(blueNode);
        awaitDelivered();
        String path = REALM_PATH + "/users/" + user.id();
        apply(greenNode, environment.secrets().switchyardSecret(), Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(user.id()), List.of(), null,
                List.of(new UserUpsert(user.id(), null, null, null, "Stale", null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null)), null, null));
        assertEquals("Stale", greenNode.admin().get(path).get("firstName").asText());

        String body = "{\"users\":[\"" + user.id() + "\"]}";
        assertEquals(401, proxyResync(blueNode, "wrong-secret", body).statusCode());
        HttpResponse<String> response = proxyResync(blueNode, environment.secrets().switchyardSecret(), body);
        assertEquals(202, response.statusCode(), response.body());
        awaitDelivered();
        assertEquals("Test", greenNode.admin().get(path).get("firstName").asText());

        String users = IntStream.range(0, 101).mapToObj(i -> "\"u" + i + "\"").collect(Collectors.joining(","));
        HttpResponse<String> tooMany = proxyResync(blueNode, environment.secrets().switchyardSecret(), "{\"users\":[" + users + "]}");
        assertEquals(400, tooMany.statusCode(), tooMany.body());
        assertTrue(tooMany.body().contains("\"too_many\"") && tooMany.body().contains("\"maxEntries\":100"), tooMany.body());
    }

    private static HttpResponse<String> proxyResync(KeycloakNode node, String secret, String body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/resync"))
                .header("Authorization", "Bearer " + secret)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // R-SPI-25: the WARN line of the failed dispatch names the request body
    private static String resyncBody(KeycloakNode node, String userId) {
        AtomicReference<String> body = new AtomicReference<>();
        Await.until(TIMEOUT, "the WARN line of the failed dispatch for " + userId, () -> {
            for (String line : node.logs().split("\\R")) {
                Matcher matcher = RESYNC_BODY.matcher(line);
                if (line.contains("USER_UPSERT " + userId) && matcher.find()) {
                    body.set(matcher.group(1));
                    return true;
                }
            }
            return false;
        });
        assertNotNull(body.get());
        return body.get();
    }
}
