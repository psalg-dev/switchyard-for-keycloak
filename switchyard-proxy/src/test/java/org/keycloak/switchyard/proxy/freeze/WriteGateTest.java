// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.RawRequest;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.state.StateStore;

/** Runs the write gate on the public listener against Vert.x stubs that count every request that reaches an upstream (R-PRX-53, R-PRX-56 to R-PRX-60). */
@QuarkusTest
@TestProfile(WriteGateTest.Own.class)
class WriteGateTest {

    private static final Path RULES = Path.of("target", "write-gate-test-rules.yaml");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_MESSAGE = "This change is paused while Keycloak is being upgraded; try again later or contact your administrator";
    private static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile(" \\(reference ([0-9a-f]{8})\\)$");

    /** Gives this class its own application, because it sets the desired capture state and an operator's rules file. */
    public static class Own implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                Files.createDirectories(RULES.getParent());
                Files.writeString(RULES, """
                        rules:
                          - path: /admin/realms/{realm}/users/{user}/lock
                            category: frozen
                            status: 423
                            message: users are locked here
                            mediaType: text/plain
                            body: "locked by the operator, reference {reference}"
                          - path: /admin/realms/{realm}/groups/{group}/open-here
                            category: open
                          - path: /realms/{realm}/custom/{thing}
                            category: frozen
                            status: 451
                            message: custom things are frozen
                          - path: /admin/realms/{realm}/clients/{client}/first
                            category: frozen
                            message: first rule
                          - path: /admin/realms/{realm}/clients/{client}/{what}
                            category: frozen
                            message: second rule
                        """);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return Map.of("switchyard.rules-file", RULES.toAbsolutePath().toString(),
                    "quarkus.log.category.\"org.keycloak.switchyard.proxy.freeze.WriteGate\".level", "DEBUG");
        }
    }

    private static final int BLUE_PORT = 18081;
    private static final int GREEN_PORT = 18082;
    private static final String MEMBERS = "{\"Operations\":[{\"op\":\"add\",\"path\":\"members\",\"value\":[{\"value\":\"u1\"}]}]}";
    private static final String RENAME = "{\"Operations\":[{\"op\":\"replace\",\"path\":\"displayName\",\"value\":\"x\"}]}";

    record Seen(String method, String uri, String body) {
    }

    private static final List<Seen> seen = new CopyOnWriteArrayList<>();
    private static Vertx vertx;
    private static HttpServer blueStub;
    private static HttpServer greenStub;

    @Inject
    StateStore modes;

    @Inject
    WriteGate gate;

    @Inject
    WriteStats stats;

    @Inject
    io.micrometer.core.instrument.MeterRegistry registry;

    private static final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private static final Handler HANDLER = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @TestHTTPResource
    URL publicUrl;

    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void startStubs() throws Exception {
        java.util.logging.Logger.getLogger(WriteGate.class.getName()).addHandler(HANDLER);
        vertx = Vertx.vertx();
        blueStub = listen(BLUE_PORT);
        greenStub = listen(GREEN_PORT);
    }

    @AfterAll
    static void stopStubs() throws Exception {
        java.util.logging.Logger.getLogger(WriteGate.class.getName()).removeHandler(HANDLER);
        await(CompletableFuture.allOf(blueStub.close().toCompletionStage().toCompletableFuture(),
                greenStub.close().toCompletionStage().toCompletableFuture()));
        await(vertx.close().toCompletionStage().toCompletableFuture());
    }

    @BeforeEach
    void recording() {
        seen.clear();
        logged.clear();
        gate.resetLogs();
        modes.setCapture(CaptureState.RECORDING, "test");
    }

    @AfterEach
    void sleeping() {
        modes.setCapture(CaptureState.SLEEPING, "test");
    }

    private static HttpServer listen(int port) throws Exception {
        return await(vertx.createHttpServer().requestHandler(req -> {
            if (req.path().equals("/realms/master/switchyard/capture")) {
                req.response().setStatusCode(404).end();
                return;
            }
            req.body().onSuccess(body -> {
                seen.add(new Seen(req.method().name(), req.uri(), body.toString()));
                String status = req.getParam("status");
                req.response().setStatusCode(status == null ? 200 : Integer.parseInt(status)).end("upstream");
            });
        }).listen(port).toCompletionStage().toCompletableFuture());
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode assertRefused(HttpResponse<String> response, int status, StatusCode code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        JsonNode body = MAPPER.readTree(response.body());
        assertTrue(stats.refused().containsKey(code), code.toString());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null));
        assertEquals(List.of(), seen, "a refusal reaches no upstream");
        return body;
    }

    /** The body holds one field, the message and a reference; it names nothing of Switchyard, the rule, the request or the code. */
    private static String assertNeutral(JsonNode body, String field, String message, String... secrets) {
        assertEquals(List.of(field), java.util.stream.StreamSupport.stream(java.util.Spliterators.spliteratorUnknownSize(body.fieldNames(), 0), false).toList());
        String text = body.path(field).asText();
        var match = REFERENCE.matcher(text);
        assertTrue(match.find(), text);
        assertEquals(message, text.substring(0, match.start()));
        for (String secret : List.of("Switchyard", "STRUCTURAL", "UMA_FREEZE", "UNKNOWN_WRITE", "recording")) {
            assertFalse(body.toString().contains(secret), body.toString());
        }
        for (String secret : secrets) {
            assertFalse(body.toString().contains(secret), body.toString());
        }
        return match.group(1);
    }

    private void assertForwarded(HttpResponse<String> response, String method, String path) {
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("upstream", response.body());
        assertEquals(1, seen.size());
        assertEquals(method, seen.get(0).method());
        assertEquals(path, seen.get(0).uri());
    }

    @Test
    void frozenWriteIsRefusedWithTheNeutralKeycloakBody() throws Exception {
        var response = send("POST", "/admin/realms/r/clients", "{}");
        JsonNode body = assertRefused(response, 409, StatusCode.STRUCTURAL_FREEZE);
        assertNeutral(body, "errorMessage", DEFAULT_MESSAGE, "POST", "/admin/realms", "clients");
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        assertTrue(response.headers().firstValue("Vary").isEmpty());
    }

    @Test
    void frozenWriteWithAnAbsoluteFormTargetIsRefused() throws Exception {
        assertEquals(409, RawRequest.send(publicUrl.getPort(), "POST", "http://x/admin/realms/r/clients?a=1", "application/json", "{}"));
        assertEquals(List.of(), seen, "a refusal reaches no upstream");
    }

    @Test
    void frozenWriteWithoutALeadingSlashReachesNoUpstream() throws Exception {
        // the router answers 404 before the proxy sees it
        assertEquals(404, RawRequest.send(publicUrl.getPort(), "POST", "admin/realms/r/clients", "application/json", "{}"));
        assertEquals(List.of(), seen);
    }

    @Test
    void oauthStyleAnswersTemporarilyUnavailable() throws Exception {
        var response = send("POST", "/realms/r/clients-registrations/default", "{}");
        JsonNode body = assertRefused(response, 409, StatusCode.STRUCTURAL_FREEZE);
        assertEquals("temporarily_unavailable", body.path("error").asText());
        assertEquals(2, body.size());
        String text = body.path("error_description").asText();
        assertTrue(text.startsWith(DEFAULT_MESSAGE + " (reference "), text);
        assertTrue(REFERENCE.matcher(text).find(), text);
        assertFalse(body.toString().contains("Switchyard") || body.toString().contains("clients-registrations"), body.toString());
    }

    @Test
    void umaWritesAreCountedUnderTheirOwnCode() throws Exception {
        var response = send("PUT", "/realms/r/authz/protection/resource_set/abc", "{}");
        JsonNode body = assertRefused(response, 409, StatusCode.UMA_FREEZE);
        assertEquals("temporarily_unavailable", body.path("error").asText());
        assertRefused(send("DELETE", "/realms/r/account/resources/abc", null), 409, StatusCode.UMA_FREEZE);
    }

    @Test
    void ssfStreamManagementAnswers403() throws Exception {
        var response = send("POST", "/realms/r/ssf/transmitter/streams", "{}");
        JsonNode body = assertRefused(response, 403, StatusCode.STRUCTURAL_FREEZE);
        assertEquals("temporarily_unavailable", body.path("error").asText());
    }

    @Test
    void unknownWriteIsRefusedWithoutItsKey() throws Exception {
        JsonNode body = assertRefused(send("POST", "/admin/realms/r/my-extension/a/b", "{}"), 409, StatusCode.UNKNOWN_WRITE);
        assertNeutral(body, "errorMessage", DEFAULT_MESSAGE, "my-extension", "POST");
        body = assertRefused(send("DELETE", "/realms/r/provider", null), 409, StatusCode.UNKNOWN_WRITE);
        assertNeutral(body, "errorMessage", DEFAULT_MESSAGE, "provider", "DELETE");
    }

    @Test
    void theReferenceIsStablePerRuleAndDiffersBetweenRules() throws Exception {
        String first = assertNeutral(assertRefused(send("POST", "/admin/realms/r/clients", "{}"), 409, StatusCode.STRUCTURAL_FREEZE), "errorMessage", DEFAULT_MESSAGE);
        String again = assertNeutral(assertRefused(send("PUT", "/admin/realms/other/clients/c", "{}"), 409, StatusCode.STRUCTURAL_FREEZE), "errorMessage", DEFAULT_MESSAGE);
        String other = assertNeutral(assertRefused(send("POST", "/admin/realms/r/roles", "{}"), 409, StatusCode.STRUCTURAL_FREEZE), "errorMessage", DEFAULT_MESSAGE);
        assertEquals(first, again);
        assertFalse(first.equals(other));
    }

    @Test
    void validateRejectsABlankMessage() {
        WriteGate.validateMessage(DEFAULT_MESSAGE);
        assertThrows(IllegalStateException.class, () -> WriteGate.validateMessage(" "));
    }

    @Test
    void operatorRuleWithItsOwnResponseIsSentWithTheReference() throws Exception {
        var response = send("POST", "/admin/realms/r/users/u1/lock", "{}");
        assertEquals(423, response.statusCode());
        assertEquals("text/plain", response.headers().firstValue("Content-Type").orElse(null));
        assertTrue(response.body().matches("locked by the operator, reference [0-9a-f]{8}"), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null));
        assertEquals(List.of(), seen);
    }

    @Test
    void operatorMessageReplacesTheConfiguredMessageAndStatusIsKept() throws Exception {
        var response = send("POST", "/realms/r/custom/x", "{}");
        JsonNode body = assertRefused(response, 451, StatusCode.STRUCTURAL_FREEZE);
        assertNeutral(body, "errorMessage", "custom things are frozen");
    }

    @Test
    void operatorRulesDecideBeforeTheBuiltInOnesAndTheFirstMatchWins() throws Exception {
        assertForwarded(send("POST", "/admin/realms/r/groups/g1/open-here", "{}"), "POST", "/admin/realms/r/groups/g1/open-here");
        seen.clear();
        JsonNode body = assertRefused(send("POST", "/admin/realms/r/clients/c1/first", "{}"), 409, StatusCode.STRUCTURAL_FREEZE);
        assertNeutral(body, "errorMessage", "first rule");
    }

    @Test
    void anyFrozenFormMakesTheWriteFrozen() throws Exception {
        // split then decode matches the open users rules, decode then split the frozen profile rule
        assertRefused(send("PUT", "/admin/realms/r/users%2Fprofile", "{}"), 409, StatusCode.STRUCTURAL_FREEZE);
    }

    @Test
    void readsAreNeverClassified() throws Exception {
        for (String method : List.of("GET", "HEAD", "OPTIONS")) {
            seen.clear();
            var response = send(method, "/admin/realms/r/clients", null, "Origin", "https://console.example");
            assertEquals(200, response.statusCode(), method);
            assertEquals(1, seen.size(), method);
            assertEquals(method, seen.get(0).method());
        }
        seen.clear();
        assertForwarded(send("GET", "/admin/realms/r/my-extension/a", null), "GET", "/admin/realms/r/my-extension/a");
    }

    @Test
    void refusalEchoesTheOriginWithoutCredentials() throws Exception {
        var response = send("POST", "/admin/realms/r/clients", "{}", "Origin", "https://console.example");
        assertRefused(response, 409, StatusCode.STRUCTURAL_FREEZE);
        assertEquals("https://console.example", response.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("Origin", response.headers().firstValue("Vary").orElse(null));
        assertTrue(response.headers().firstValue("Access-Control-Allow-Credentials").isEmpty());
    }

    @Test
    void openWritesAreForwardedWhileRecording() throws Exception {
        String token = "/realms/r/protocol/openid-connect/token";
        assertForwarded(send("POST", token, "grant_type=client_credentials", "Content-Type", "application/x-www-form-urlencoded"), "POST", token);
        seen.clear();
        assertForwarded(send("PUT", "/admin/realms/r/users/u1", "{}"), "PUT", "/admin/realms/r/users/u1");
    }

    @Test
    void writesAreForwardedWhileAsleep() throws Exception {
        modes.setCapture(CaptureState.SLEEPING, "test");
        assertForwarded(send("POST", "/admin/realms/r/clients", "{}"), "POST", "/admin/realms/r/clients");
        seen.clear();
        assertForwarded(send("POST", "/admin/realms/r/my-extension/a", "{}"), "POST", "/admin/realms/r/my-extension/a");
        seen.clear();
        assertForwarded(send("POST", "/admin/realms/r/users/u1/lock", "{}"), "POST", "/admin/realms/r/users/u1/lock");
    }

    @Test
    void scimMembersPatchIsForwardedWithItsBodyAndOtherPatchesAreRefused() throws Exception {
        String group = "/realms/r/scim/v2/Groups/g1";
        var response = send("PATCH", group, MEMBERS, "Content-Type", "application/json");
        assertForwarded(response, "PATCH", group);
        assertEquals(MEMBERS, seen.get(0).body());
        seen.clear();
        assertRefused(send("PATCH", group, RENAME, "Content-Type", "application/json"), 409, StatusCode.STRUCTURAL_FREEZE);
        assertRefused(send("PUT", group, MEMBERS, "Content-Type", "application/json"), 409, StatusCode.STRUCTURAL_FREEZE);
    }

    @Test
    void scimPatchWhileAsleepIsForwardedUnread() throws Exception {
        modes.setCapture(CaptureState.SLEEPING, "test");
        assertForwarded(send("PATCH", "/realms/r/scim/v2/Groups/g1", RENAME, "Content-Type", "application/json"), "PATCH", "/realms/r/scim/v2/Groups/g1");
        assertEquals(RENAME, seen.get(0).body());
    }

    @Test
    void connectionSurvivesARefusedBody() throws Exception {
        HttpClient client = vertx.createHttpClient(new io.vertx.core.http.HttpClientOptions().setKeepAlive(true), new PoolOptions().setHttp1MaxSize(1));
        try {
            Buffer large = Buffer.buffer(new byte[4 * 1024 * 1024]);
            HttpConnection[] first = new HttpConnection[1];
            int status = await(client.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setMethod(HttpMethod.POST)
                    .setURI("/admin/realms/r/clients")).toCompletionStage().toCompletableFuture().thenCompose(request -> {
                        first[0] = request.connection();
                        return request.send(large).toCompletionStage().toCompletableFuture();
                    }).thenApply(response -> response.statusCode()));
            assertEquals(409, status);
            HttpConnection[] second = new HttpConnection[1];
            int next = await(client.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setMethod(HttpMethod.POST)
                    .setURI("/realms/r/protocol/openid-connect/token")).toCompletionStage().toCompletableFuture().thenCompose(request -> {
                        second[0] = request.connection();
                        return request.send("a=b").toCompletionStage().toCompletableFuture();
                    }).thenApply(response -> response.statusCode()));
            assertEquals(200, next);
            assertTrue(first[0] == second[0], "the next request used the same connection");
            assertEquals(1, seen.size());
            assertFalse(seen.get(0).uri().contains("clients"));
        } finally {
            client.close();
        }
    }

    private static String jwt(String payload) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "." + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    private List<String> lines(Level level) {
        return logged.stream().filter(r -> r.getLevel().equals(level)).map(LogRecord::getMessage).toList();
    }

    @Test
    void refusalsLogOncePerRuleAtInfoWithTheCaller() throws Exception {
        String bearer = "Bearer " + jwt("{\"azp\":\"console\",\"sid\":\"s\\u202e1\",\"sub\":\"secret-user\"}");
        for (int i = 0; i < 3; i++) {
            send("POST", "/admin/realms/r/groups/g" + i, "{}", "Authorization", bearer);
        }
        send("POST", "/admin/realms/r/roles", "{}");
        List<String> lines = lines(Level.INFO);
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("Refused a write with STRUCTURAL_FREEZE by the rule \"POST,PUT,PATCH,DELETE /admin/realms/{realm}/groups/**\": 1 refused since the last line, reference "), lines.get(0));
        assertTrue(lines.get(0).contains(", reference ") && lines.get(0).matches(".*, reference [0-9a-f]{8}, caller=.*"), lines.get(0));
        assertTrue(lines.get(0).endsWith("caller={\"azp\":\"console\",\"sid\":\"s\\u202e1\",\"verified\":false}"), lines.get(0));
        assertFalse(lines.get(0).contains("secret-user"));
        assertFalse(lines.get(1).contains("caller"), lines.get(1));
        assertEquals(List.of(), lines(Level.WARNING));
    }

    @Test
    void everyRefusalLogsItsReferenceAtDebugAndTheThrottledLineNamesIt() throws Exception {
        String bearer = "Bearer " + jwt("{\"azp\":\"console\"}");
        String reference = null;
        for (int i = 0; i < 2; i++) {
            var response = send("POST", "/admin/realms/r/groups/g" + i + "?x=1", "{}", "Authorization", bearer);
            var match = REFERENCE.matcher(MAPPER.readTree(response.body()).path("errorMessage").asText());
            assertTrue(match.find());
            reference = match.group(1);
        }
        send("POST", "/admin/realms/r/my-extension/a", "{}");
        List<String> debug = logged.stream().filter(r -> r.getLevel().getName().equals("DEBUG")).map(r -> r.getMessage() + " " + java.util.Arrays.toString(r.getParameters())).toList();
        assertEquals(3, debug.size(), debug.toString());
        assertTrue(debug.get(0).contains("POST") && debug.get(0).contains("\"/admin/realms/r/groups/g0\"") && debug.get(0).contains(reference)
                && debug.get(0).contains("caller={\"azp\":\"console\""), debug.get(0));
        assertTrue(debug.get(1).contains("g1") && debug.get(1).contains(reference), debug.get(1));
        assertEquals(1, lines(Level.INFO).size());
        assertTrue(lines(Level.INFO).get(0).contains(", reference " + reference + ", caller="), lines(Level.INFO).get(0));
        assertTrue(lines(Level.WARNING).get(0).matches(".*, reference [0-9a-f]{8}"), lines(Level.WARNING).get(0));
    }

    private double metric(String name, String tag, java.util.function.Predicate<String> value) {
        return registry.find(name).counters().stream().filter(c -> value.test(c.getId().getTag(tag))).mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    @Test
    void metricsCountARulesRefusalAnUnknownWritesKeyAndForwardedUnknownWritesWithoutStatusOrReference() throws Exception {
        double rule = metric("switchyard.writes.refused", "rule", v -> v.contains("resource_set"));
        double refusedUnknown = metric("switchyard.writes.refused", "rule", v -> v.equals("POST /admin/realms/{realm}/metric-ext/…"));
        double forwarded = metric("switchyard.writes.unknown", "key", v -> v.equals("POST /admin/realms/{realm}/metric-ext/…"));

        send("PUT", "/realms/r/authz/protection/resource_set/x", "{}");
        send("PUT", "/realms/r/authz/protection/resource_set/y", "{}");
        send("POST", "/admin/realms/r/metric-ext/a", "{}");
        assertEquals(rule + 2, metric("switchyard.writes.refused", "rule", v -> v.contains("resource_set")));
        assertEquals(refusedUnknown + 1, metric("switchyard.writes.refused", "rule", v -> v.equals("POST /admin/realms/{realm}/metric-ext/…")));
        assertEquals(forwarded, metric("switchyard.writes.unknown", "key", v -> v.equals("POST /admin/realms/{realm}/metric-ext/…")),
                "a refused write is not a forwarded one");

        modes.setCapture(CaptureState.SLEEPING, "test");
        send("POST", "/admin/realms/r/metric-ext/a?status=204", "{}");
        send("POST", "/admin/realms/r/metric-ext/b?status=404", "{}");
        assertEquals(forwarded + 1, metric("switchyard.writes.unknown", "key", v -> v.equals("POST /admin/realms/{realm}/metric-ext/…")));
        assertTrue(registry.find("switchyard.writes.refused").counters().stream()
                .allMatch(c -> c.getId().getTags().size() == 1), "only the rule or key is a tag");
        assertTrue(registry.find("switchyard.writes.unknown").counters().stream().allMatch(c -> c.getId().getTags().size() == 1));
    }

    @Test
    void unknownWriteMetricsUseTheKeyWriteStatsCountsAndFallBackToOther() {
        var own = new WriteStats();
        for (int i = 0; i < WriteStats.MAX_KEYS; i++) {
            assertEquals("POST /admin/k" + i + "/…", own.unknown("POST /admin/k" + i + "/…"));
        }
        assertEquals(WriteStats.OTHER, own.unknown("POST /admin/extra/…"));
        assertEquals("POST /admin/k0/…", own.unknown("POST /admin/k0/…"));
    }

    @Test
    void refusedWritesAreCountedPerCodeAndStartAgainWhenSwitchyardWakes() throws Exception {
        Thread.sleep(5);
        modes.setCapture(CaptureState.SLEEPING, "test");
        Thread.sleep(5);
        modes.setCapture(CaptureState.RECORDING, "test");
        send("POST", "/admin/realms/r/clients", "{}");
        send("PUT", "/realms/r/authz/protection/resource_set/x", "{}");
        send("PUT", "/realms/r/authz/protection/resource_set/y", "{}");
        send("POST", "/admin/realms/r/counted-ext/a", "{}");
        assertEquals(1L, stats.refused().get(StatusCode.STRUCTURAL_FREEZE));
        assertEquals(2L, stats.refused().get(StatusCode.UMA_FREEZE));
        assertEquals(1L, stats.refused().get(StatusCode.UNKNOWN_WRITE));
        assertEquals(1L, stats.unknown().get("POST /admin/realms/{realm}/counted-ext/…"));
        Thread.sleep(5);
        modes.setCapture(CaptureState.SLEEPING, "test");
        Thread.sleep(5);
        modes.setCapture(CaptureState.RECORDING, "test");
        assertEquals(java.util.Map.of(), stats.refused());
        assertEquals(1L, stats.unknown().get("POST /admin/realms/{realm}/counted-ext/…"), "unknown writes count since the proxy started");
    }

    @Test
    void unknownWriteWhileAsleepWarnsOnceAfterAStatusOtherThan404And405() throws Exception {
        modes.setCapture(CaptureState.SLEEPING, "test");
        String bearer = "Bearer " + jwt("{\"azp\":\"app\"}");
        send("POST", "/admin/realms/r/missing-ext/a?status=404", "{}");
        send("POST", "/admin/realms/r/missing-ext/b?status=405", "{}");
        assertEquals(List.of(), lines(Level.WARNING));
        assertNull(stats.unknown().get("POST /admin/realms/{realm}/missing-ext/…"));
        send("POST", "/admin/realms/r/found-ext/a?status=204", "{}", "Authorization", bearer);
        send("POST", "/admin/realms/r/found-ext/b", "{}");
        List<String> warnings = lines(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertEquals("Forwarded an unknown write \"POST /admin/realms/{realm}/found-ext/\\u2026\" while Switchyard sleeps: 1 since the last line, "
                + "caller={\"azp\":\"app\",\"sid\":null,\"verified\":false}; add a rule for it to the rules file before waking Switchyard", warnings.get(0));
        assertEquals(2L, stats.unknown().get("POST /admin/realms/{realm}/found-ext/…"));
        assertEquals(List.of(), lines(Level.INFO));
    }

    @Test
    void unknownKeysBeyondTheBoundAreCountedUnderOther() {
        var own = new WriteStats();
        for (int i = 0; i < WriteStats.MAX_KEYS; i++) {
            own.unknown("POST /admin/k" + i + "/…");
        }
        assertEquals(WriteStats.MAX_KEYS, own.unknown().size());
        own.unknown("POST /admin/extra/…");
        own.unknown("POST /admin/more/…");
        own.unknown("POST /admin/k0/…");
        assertEquals(2L, own.unknown().get(WriteStats.OTHER));
        assertEquals(2L, own.unknown().get("POST /admin/k0/…"));
        assertEquals(WriteStats.MAX_KEYS + 1, own.unknown().size());
    }
}
