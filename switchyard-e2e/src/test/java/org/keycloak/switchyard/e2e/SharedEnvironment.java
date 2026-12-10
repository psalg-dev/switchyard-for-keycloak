// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.WireHeaders;

/**
 * The one environment of the test JVM, with the proxy in mode {@code BLUE} and both clusters running (D-12).
 * <p>
 * Tests create their own users and sessions, so they don't depend on each other.
 * A test that stops or replaces {@code GREEN}, shifts a clock or changes the mode restores this state before it ends.
 */
final class SharedEnvironment {

    static final Duration TIMEOUT = Duration.ofMinutes(2);
    static final String REALM_PATH = "/" + SwitchyardEnvironment.REALM;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient APPLY_HTTP = HttpClient.newHttpClient();

    /** A user created by a test, with a password and the realm role {@code switchyard-user}. */
    record TestUser(String id, String username, String password) {
    }

    private static SwitchyardEnvironment environment;
    private static RuntimeException failure;

    private SharedEnvironment() {
    }

    static synchronized SwitchyardEnvironment get() {
        if (failure != null) {
            throw new IllegalStateException("The shared environment failed to start", failure);
        }
        if (environment == null) {
            try {
                SwitchyardEnvironment started = SwitchyardEnvironment.startWithProxy();
                Runtime.getRuntime().addShutdownHook(new Thread(started::close));
                started.cloneBlueDatabase();
                started.startGreen();
                environment = started;
            } catch (RuntimeException e) {
                failure = e;
                throw e;
            }
        }
        return environment;
    }

    static synchronized String diagnostics() {
        return environment == null ? "no environment" : environment.diagnostics();
    }

    /** Creates a user with a password and the given stored credentials, each as a credential representation. */
    @SafeVarargs
    static TestUser createUser(KeycloakNode node, Map<String, Object>... credentials) {
        String username = "user-" + UUID.randomUUID();
        String password = "pw-" + UUID.randomUUID();
        List<Map<String, Object>> all = new ArrayList<>(List.of(Map.of("type", "password", "value", password, "temporary", false)));
        all.addAll(List.of(credentials));
        String id = node.admin().create(REALM_PATH + "/users", Map.of("username", username, "enabled", true, "email", username + "@example.org",
                "firstName", "Test", "lastName", "User", "credentials", all));
        JsonNode role = node.admin().get(REALM_PATH + "/roles/switchyard-user");
        node.admin().post(REALM_PATH + "/users/" + id + "/role-mappings/realm", List.of(role));
        return new TestUser(id, username, password);
    }

    /** A stored recovery codes credential with the given codes, numbered from 1, as Keycloak's {@code RecoveryAuthnCodesCredentialModel} writes it. */
    static Map<String, Object> recoveryCodes(List<String> codes) {
        List<Map<String, Object>> hashed = new ArrayList<>();
        try {
            for (int i = 0; i < codes.size(); i++) {
                byte[] hash = MessageDigest.getInstance("SHA-512").digest(codes.get(i).getBytes(StandardCharsets.UTF_8));
                hashed.add(Map.of("number", i + 1, "encodedHashedValue", Base64.getEncoder().encodeToString(hash)));
            }
            return Map.of("type", "recovery-authn-codes",
                    "credentialData", JSON.writeValueAsString(Map.of("algorithm", "SHA-512", "remaining", codes.size(), "total", codes.size())),
                    "secretData", JSON.writeValueAsString(Map.of("codes", hashed)));
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A stored OTP credential of the given subtype, {@code totp} or {@code hotp}, with the counter at {@code 0}, for Keycloak's default OTP policy. */
    static Map<String, Object> otp(String secret, String subType, String label) {
        return Map.of("type", "otp", "userLabel", label, "secretData", "{\"value\":\"" + secret + "\"}",
                "credentialData", "{\"subType\":\"" + subType + "\",\"digits\":6,\"counter\":0,\"period\":30,\"algorithm\":\"HmacSHA1\"}");
    }

    /** A user's first credential of a type on a node; throws if there is none. */
    static JsonNode credential(KeycloakNode node, String userId, String type) {
        for (JsonNode credential : node.admin().get(REALM_PATH + "/users/" + userId + "/credentials")) {
            if (credential.get("type").asText().equals(type)) {
                return credential;
            }
        }
        throw new IllegalStateException("no " + type + " credential for " + userId + " on " + node.name());
    }

    /** The counter of a user's OTP credential on a node. */
    static int otpCounter(KeycloakNode node, String userId) {
        try {
            return JSON.readTree(credential(node, userId, "otp").get("credentialData").asText()).get("counter").asInt();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The number of recovery codes a user has left on a node, after the first use; Keycloak then writes the credential data back as {@code remainingCodes}. */
    static int remainingRecoveryCodes(KeycloakNode node, String userId) {
        for (JsonNode credential : node.admin().get(REALM_PATH + "/users/" + userId + "/credentials")) {
            if (credential.get("type").asText().equals("recovery-authn-codes")) {
                try {
                    return JSON.readTree(credential.get("credentialData").asText()).get("remainingCodes").asInt();
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        throw new IllegalStateException("no recovery codes for " + userId + " on " + node.name());
    }

    /**
     * Sets the browser flow's recovery code form, which is disabled by default, to {@code ALTERNATIVE} or back to {@code DISABLED}.
     * Configuration is not replicated, so each cluster's node gets it.
     */
    static void offerRecoveryCodes(List<KeycloakNode> nodes, boolean enabled) {
        String executions = REALM_PATH + "/authentication/flows/browser/executions";
        for (KeycloakNode node : nodes) {
            for (JsonNode execution : node.admin().get(executions)) {
                if ("auth-recovery-authn-code-form".equals(execution.path("providerId").asText())) {
                    ((ObjectNode) execution).put("requirement", enabled ? "ALTERNATIVE" : "DISABLED");
                    node.admin().put(executions, execution);
                }
            }
        }
    }

    /** All batches the proxy accepted for a target so far, whatever their state. */
    static long accepted(String target) {
        JsonNode stats = environment.proxy().status().get("targets").get(target);
        return stats.get("pending").asLong() + stats.get("inFlight").asLong() + stats.get("delivered").asLong() + stats.get("failed").asLong();
    }

    /**
     * Waits until both clusters are ready and the proxy has no pending or in-flight batches, so the changes made so far are replicated.
     * Outside draining the proxy's answer to the extension does not imply it (R-TST-1).
     */
    static void awaitDelivered() {
        awaitDelivered(environment);
    }

    /**
     * Waits until both clusters of an environment are ready, its proxy has no pending or in-flight batches, and no cluster of Keycloak 26.7
     * or later has a pending outbox entry in its database; dead letters wait for an administrator and count as handled.
     */
    static void awaitDelivered(SwitchyardEnvironment environment) {
        E2eSettings settings = E2eSettings.load();
        Await.until(TIMEOUT, "no pending or in-flight batches and no pending outbox entries", () -> {
            JsonNode targets = environment.proxy().status().get("targets");
            for (String target : new String[] {"BLUE", "GREEN"}) {
                JsonNode stats = targets.get(target);
                if (!stats.get("ready").asBoolean() || stats.get("pending").asLong() != 0 || stats.get("inFlight").asLong() != 0) {
                    return false;
                }
            }
            return (!E2eSettings.atLeast(settings.blueVersion(), "26.7.0") || noPendingEntries(environment.blueNode()))
                    && (!E2eSettings.atLeast(settings.greenVersion(), "26.7.0") || noPendingEntries(environment.greenNode()));
        });
    }

    private static boolean noPendingEntries(KeycloakNode node) {
        return node.admin().get(REALM_PATH + "/switchyard/outbox").get("pending").isEmpty();
    }

    /** The user session with the given ID on a node, or {@code null}. */
    static JsonNode session(KeycloakNode node, String userId, String sid) {
        return find(node.admin().get(REALM_PATH + "/users/" + userId + "/sessions"), sid);
    }

    /** The client IDs of an online session on a node, sorted; none if the session is gone. */
    static List<String> clients(KeycloakNode node, String userId, String sid) {
        JsonNode session = session(node, userId, sid);
        List<String> clients = new ArrayList<>();
        if (session != null) {
            session.get("clients").forEach(client -> clients.add(client.asText()));
        }
        return clients.stream().sorted().toList();
    }

    /** The offline session with the given ID and a client session of the test client on a node, or {@code null}. */
    static JsonNode offlineSession(KeycloakNode node, String userId, String sid) {
        String client = node.admin().get(REALM_PATH + "/clients?clientId=" + SwitchyardEnvironment.CLIENT_ID).get(0).get("id").asText();
        return find(node.admin().get(REALM_PATH + "/users/" + userId + "/offline-sessions/" + client), sid);
    }

    private static JsonNode find(JsonNode sessions, String sid) {
        if (sessions == null) {
            return null;
        }
        for (JsonNode session : sessions) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        return null;
    }

    /** POSTs a batch to the SPI apply endpoint of a node, as the proxy does. */
    static HttpResponse<String> apply(KeycloakNode node, String secret, SwitchyardBatch batch) {
        return apply(node, secret, batch, null);
    }

    /** POSTs a batch to the SPI apply endpoint of a node with the time after which it must not apply, as the proxy does (R-DLV-18). */
    static HttpResponse<String> apply(KeycloakNode node, String secret, SwitchyardBatch batch, Long applyBy) {
        try {
            return post(node, secret, JSON.writeValueAsString(batch), applyBy);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** POSTs a raw body to the SPI apply endpoint of a node. */
    static HttpResponse<String> post(KeycloakNode node, String secret, String body) {
        return post(node, secret, body, null);
    }

    private static HttpResponse<String> post(KeycloakNode node, String secret, String body, Long applyBy) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/apply"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (applyBy != null) {
            request.header(WireHeaders.APPLY_BY, applyBy.toString());
        }
        if (secret != null) {
            request.header("Authorization", "Bearer " + secret);
        }
        try {
            return APPLY_HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Reads ({@code body} null) or stores the capture state of a node's cluster through the SPI's capture endpoint in a realm. */
    static HttpResponse<String> capture(KeycloakNode node, String realm, String secret, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + realm + "/switchyard/capture"))
                .timeout(Duration.ofSeconds(30));
        if (body == null) {
            request.GET();
        } else {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (secret != null) {
            request.header("Authorization", "Bearer " + secret);
        }
        try {
            return APPLY_HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Runs a statement on a database in a transaction that stays open for the given seconds; returns once it is open.
     * The seconds tell the transactions apart, so tests that hold rows at the same time use different durations.
     */
    static CompletableFuture<String> holdInDatabase(UnaryOperator<String> database, String statement, String seconds) {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        CompletableFuture<String> done = CompletableFuture.supplyAsync(
                () -> database.apply("BEGIN; " + statement + "; SELECT pg_sleep(" + seconds + "); COMMIT;"), executor);
        done.whenComplete((result, error) -> executor.shutdown());
        Await.until(Duration.ofSeconds(30), "the open transaction", () -> !database.apply(
                "SELECT pid FROM pg_stat_activity WHERE query LIKE '%pg_sleep(" + seconds + ")%' AND state = 'active' AND pid <> pg_backend_pid()").isBlank());
        return done;
    }

    /** Ends a transaction of {@link #holdInDatabase} before its seconds pass, so a test that no longer needs the lock does not wait for it. */
    static void releaseInDatabase(UnaryOperator<String> database, String seconds, CompletableFuture<String> lock) {
        var unused = database.apply("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE query LIKE '%pg_sleep(" + seconds + ")%' AND pid <> pg_backend_pid()");
        // the cancelled statement fails psql, which rolls the transaction back
        lock.exceptionally(error -> "").join();
    }

    // Keycloak's metrics endpoint in the Prometheus format, which adds _total to a counter's name
    static double scrape(KeycloakNode node, String prefix) {
        try {
            HttpResponse<String> response = APPLY_HTTP.send(HttpRequest.newBuilder(URI.create(node.managementUrl() + "/metrics")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            // a sample may end with an exemplar, " # {span_id=...} ...", whose braces are not the labels
            return response.body().lines().filter(line -> line.startsWith(prefix))
                    .map(line -> line.contains(" # ") ? line.substring(0, line.indexOf(" # ")) : line)
                    .map(line -> line.contains("}") ? line.substring(line.indexOf('}') + 1) : line.substring(prefix.length()))
                    .mapToDouble(value -> Double.parseDouble(value.trim().split(" ")[0])).sum();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
