// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.DirectSendCounts.Origin;
import org.keycloak.switchyard.common.DirectSendCounts.Outcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;

/**
 * A proxy that rejects a batch neither fails the request nor logs the batch contents (R-SPI-10, R-SPI-12).
 * A stalled proxy is covered on the containers by {@code CaptureIT}.
 * The dispatch carries the trace context, and the span attributes name no user, session or token (R-TRC-1, R-TRC-4, R-TRC-6).
 */
class DispatcherTest {

    private static final PatternFormatter MESSAGE = new PatternFormatter("%s");

    private static final String SECRET = "the-switchyard-secret";
    private static final String BODY = "{\"secretData\":\"the-password-hash\"}";
    private static final List<SwitchyardPayload> PAYLOADS = List.of(new UserLogout("u1"), new SessionLogout("s1", "u1", true),
            new SessionLogout("s1", "u1"), new SessionLogout("s2", null), new TokenRevoke("t1", 7L));
    private static final List<SwitchyardItem> ITEMS = PAYLOADS.stream().map(payload -> SwitchyardItem.of(payload, null, null)).toList();

    private final List<String> messages = new ArrayList<>();
    private final Logger logger = Logger.getLogger(Dispatcher.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            synchronized (messages) {
                messages.add(MESSAGE.format(record));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final List<String> traceparents = new CopyOnWriteArrayList<>();
    private final List<Seen> proxyRequests = new CopyOnWriteArrayList<>();
    private final List<Seen> peerRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger proxyStatus = new AtomicInteger(503);
    private final AtomicInteger peerStatus = new AtomicInteger(503);
    private final AtomicBoolean waitPastApplyBy = new AtomicBoolean();
    private HttpServer ingestion;
    private HttpServer peer;
    private volatile long proxyDelayMillis;
    private volatile long peerDelayMillis;
    private volatile String peerResponseBody = "";

    private record Seen(String path, String applyBy, String authorization) {
    }

    @BeforeEach
    void start() throws IOException {
        ingestion = endpoint(proxyRequests, proxyStatus, false);
        peer = endpoint(peerRequests, peerStatus, true);
        logger.addHandler(handler);
    }

    private HttpServer endpoint(List<Seen> requests, AtomicInteger status, boolean direct) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String applyBy = exchange.getRequestHeaders().getFirst("Switchyard-Apply-By");
            requests.add(new Seen(exchange.getRequestURI().getPath(), applyBy, exchange.getRequestHeaders().getFirst("Authorization")));
            traceparents.add(String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")));
            try {
                if (direct && waitPastApplyBy.get()) {
                    long deadline = Long.parseLong(applyBy);
                    while (System.currentTimeMillis() <= deadline) {
                        Thread.sleep(5);
                    }
                } else {
                    Thread.sleep(direct ? peerDelayMillis : proxyDelayMillis);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] response = direct ? peerResponseBody.getBytes(StandardCharsets.UTF_8) : new byte[0];
            exchange.sendResponseHeaders(status.get(), response.length == 0 ? -1 : response.length);
            if (response.length > 0) {
                exchange.getResponseBody().write(response);
            }
            exchange.close();
        });
        server.start();
        return server;
    }

    @AfterEach
    void stop() {
        logger.removeHandler(handler);
        ingestion.stop(0);
        peer.stop(0);
    }

    private Dispatcher dispatcher() {
        return dispatcher(ingestion.getAddress().getPort(), Duration.ofSeconds(2));
    }

    private Dispatcher dispatcher(int port, Duration timeout) {
        return dispatcher(port, peer.getAddress().getPort(), timeout, CaptureRoute.PROXY, SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW);
    }

    private Dispatcher dispatcher(CaptureRoute route, Duration timeout) {
        return dispatcher(ingestion.getAddress().getPort(), peer.getAddress().getPort(), timeout, route,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW);
    }

    private Dispatcher dispatcher(int proxyPort, int peerPort, Duration timeout, CaptureRoute route, Duration applyWindow) {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + proxyPort), SECRET, timeout, SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME,
                URI.create("http://127.0.0.1:" + peerPort), applyWindow));
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, route));
        return dispatcher;
    }

    @Test
    void rejectedBatchIsCountedAndLoggedWithoutItsContents() {
        Dispatcher dispatcher = dispatcher();
        BatchSummary summary = BatchSummary.of(UUID.randomUUID(), "realm", ITEMS);

        assertEquals("rejected", dispatcher.send(summary, BODY.getBytes(StandardCharsets.UTF_8)));

        assertEquals(1, dispatcher.dispatchFailures());
        List<String> logged;
        synchronized (messages) {
            logged = List.copyOf(messages);
        }
        assertTrue(logged.stream().anyMatch(m -> m.contains("Dispatch failed for " + summary) && m.contains("503")), logged.toString());
        // R-SPI-25
        assertTrue(logged.stream().anyMatch(m -> m.endsWith("to resync, send {\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u1\"},{\"id\":\"s2\"}],\"revokedTokens\":[{\"id\":\"t1\",\"expiresAt\":7}]}")),
                logged.toString());
        assertFalse(logged.stream().anyMatch(m -> m.contains(SECRET) || m.contains("the-password-hash")), logged.toString());
    }

    @Test
    void bothRoutesHandleAcknowledgementsAndRefusalsWithoutCrossingDestinations() {
        for (CaptureRoute route : CaptureRoute.values()) {
            for (int status : List.of(204, 202, 422, 409, 503)) {
                proxyRequests.clear();
                peerRequests.clear();
                proxyStatus.set(status);
                peerStatus.set(status);
                peerResponseBody = status == 409 ? "{\"code\":\"apply_retry\"}" : "";

                String outcome = dispatcher(route, Duration.ofSeconds(2))
                        .send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8));

                assertEquals(status / 100 == 2 ? "sent" : "rejected", outcome, route + " status " + status);
                List<Seen> selected = route == CaptureRoute.DIRECT ? peerRequests : proxyRequests;
                List<Seen> unused = route == CaptureRoute.DIRECT ? proxyRequests : peerRequests;
                assertEquals(1, selected.size(), route + " status " + status);
                assertTrue(unused.isEmpty(), route + " status " + status + " did not fall back");
                assertEquals("Bearer " + SECRET, selected.getFirst().authorization());
                if (route == CaptureRoute.DIRECT) {
                    assertEquals("/realms/realm/switchyard/apply", selected.getFirst().path());
                    assertTrue(Long.parseLong(selected.getFirst().applyBy()) > System.currentTimeMillis());
                } else {
                    assertEquals("/q/switchyard/events", selected.getFirst().path());
                    assertNull(selected.getFirst().applyBy());
                }
            }
        }
    }

    @Test
    void directApplyCanReturnItsFenceRefusalAfterApplyBy() {
        peerStatus.set(503);
        peerResponseBody = "{\"code\":\"apply_too_late\"}";
        waitPastApplyBy.set(true);
        Dispatcher dispatcher = dispatcher(ingestion.getAddress().getPort(), peer.getAddress().getPort(), Duration.ofSeconds(2),
                CaptureRoute.DIRECT, Duration.ofMillis(50));

        assertEquals("rejected", dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));

        assertEquals(1, peerRequests.size());
        assertTrue(System.currentTimeMillis() > Long.parseLong(peerRequests.getFirst().applyBy()));
        assertTrue(proxyRequests.isEmpty());
    }

    @Test
    void directResyncUsesTheApplyEndpointAndDoesNotFallBack() throws IOException, InterruptedException {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));

        dispatcher.resync("realm", BODY.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, peerRequests.size());
        assertEquals("/realms/realm/switchyard/apply", peerRequests.getFirst().path());
        assertTrue(Long.parseLong(peerRequests.getFirst().applyBy()) > System.currentTimeMillis());
        assertTrue(proxyRequests.isEmpty());
    }

    @Test
    void directAttemptsCountAllOriginsAndOutcomesWithoutMetrics() throws Exception {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        DirectSendCounts first = dispatcher.directSends();

        for (int status : List.of(204, 422)) {
            peerStatus.set(status);
            dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);
            dispatcher.relay("realm", body, Duration.ofSeconds(2));
            dispatcher.resync("realm", body);
        }
        DirectSendCounts second = dispatcher.directSends();

        assertEquals(first.incarnation(), second.incarnation());
        assertTrue(second.sequence() > first.sequence());
        for (Origin origin : Origin.values()) {
            assertEquals(0, attempts(first, origin, Outcome.ACKNOWLEDGED));
            assertEquals(1, attempts(second, origin, Outcome.ACKNOWLEDGED));
            assertEquals(1, attempts(second, origin, Outcome.REJECTED));
            assertEquals(0, attempts(second, origin, Outcome.TIMEOUT));
            assertEquals(0, attempts(second, origin, Outcome.FAILURE));
        }
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.PROXY));
        dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);
        dispatcher.relay("realm", body, Duration.ofSeconds(2));
        dispatcher.resync("realm", body);
        assertEquals(second.counts(), dispatcher.directSends().counts());
    }

    @Test
    void directAttemptsDistinguishTimeoutAndConnectionFailure() throws Exception {
        peerDelayMillis = 1_000;
        Dispatcher slow = dispatcher(CaptureRoute.DIRECT, Duration.ofMillis(100));
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        slow.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);
        slow.relay("realm", body, Duration.ofMillis(100));
        assertThrows(IOException.class, () -> slow.resync("realm", body));
        DirectSendCounts timedOut = slow.directSends();
        for (Origin origin : Origin.values()) {
            assertEquals(1, attempts(timedOut, origin, Outcome.TIMEOUT), origin.toString());
        }

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        Dispatcher refused = dispatcher(ingestion.getAddress().getPort(), closedPort, Duration.ofSeconds(1), CaptureRoute.DIRECT,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW);
        refused.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);
        refused.relay("realm", body, Duration.ofSeconds(1));
        assertThrows(IOException.class, () -> refused.resync("realm", body));
        DirectSendCounts failed = refused.directSends();
        for (Origin origin : Origin.values()) {
            assertEquals(1, attempts(failed, origin, Outcome.FAILURE), origin.toString());
        }
    }

    @Test
    void directAttemptsAreAlsoPublishedAsMetrics() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        dispatcher.metrics(SwitchyardMetrics.of(registry));
        peerStatus.set(204);

        dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, attempts(dispatcher.directSends(), Origin.LIVE, Outcome.ACKNOWLEDGED));
        assertEquals(1, registry.get("switchyard.direct.send.attempts").tag("origin", "live").tag("outcome", "acknowledged").counter().count());
    }

    @Test
    void missingPeerCountsAsFailureForEachOrigin() {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + ingestion.getAddress().getPort()), SECRET, Duration.ofSeconds(2),
                SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES, SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME,
                null, SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW));
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT));
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);
        dispatcher.relay("realm", body, Duration.ofSeconds(2));
        assertThrows(IOException.class, () -> dispatcher.resync("realm", body));
        DirectSendCounts counts = dispatcher.directSends();
        for (Origin origin : Origin.values()) {
            assertEquals(1, attempts(counts, origin, Outcome.FAILURE), origin.toString());
        }
    }

    @Test
    void concurrentDirectAttemptsAreNotLost() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        peerStatus.set(204);
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var requests = new ArrayList<CompletableFuture<Void>>();
            for (int i = 0; i < 24; i++) {
                requests.add(CompletableFuture.runAsync(() -> dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body), executor));
            }
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).join();
        }
        assertEquals(24, attempts(dispatcher.directSends(), Origin.LIVE, Outcome.ACKNOWLEDGED));
    }

    private static long attempts(DirectSendCounts counts, Origin origin, Outcome outcome) {
        return counts.counts().stream().filter(count -> count.origin() == origin && count.outcome() == outcome)
                .findFirst().orElseThrow().attempts();
    }

    @Test
    void timeoutsAndRefusedConnectionsNeverUseTheOtherRoute() throws IOException {
        proxyDelayMillis = 500;
        peerDelayMillis = 500;
        assertEquals("failed", dispatcher(CaptureRoute.PROXY, Duration.ofMillis(100))
                .send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));
        assertEquals(1, proxyRequests.size());
        assertTrue(peerRequests.isEmpty());

        proxyRequests.clear();
        peerRequests.clear();
        Dispatcher direct = dispatcher(CaptureRoute.DIRECT, Duration.ofMillis(100));
        Dispatcher.Sent timedOut = direct.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8), true);
        assertEquals("failed", timedOut.outcome());
        assertEquals(1, peerRequests.size());
        assertEquals(Instant.ofEpochMilli(Long.parseLong(peerRequests.getFirst().applyBy()))
                .plus(Dispatcher.DIRECT_APPLY_FENCE_MARGIN), timedOut.retryAt());
        assertTrue(proxyRequests.isEmpty());

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        proxyRequests.clear();
        peerRequests.clear();
        assertEquals("failed", dispatcher(closedPort, peer.getAddress().getPort(), Duration.ofSeconds(1), CaptureRoute.PROXY,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW)
                .send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));
        assertTrue(peerRequests.isEmpty());

        assertEquals("failed", dispatcher(ingestion.getAddress().getPort(), closedPort, Duration.ofSeconds(1), CaptureRoute.DIRECT,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW)
                .send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));
        assertTrue(proxyRequests.isEmpty());
    }

    // R-MET-4 … R-MET-6
    @Test
    void sendIsMeasuredAndARejectionCounted() {
        Dispatcher dispatcher = dispatcher();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        dispatcher.metrics(SwitchyardMetrics.of(registry));
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);

        dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);

        assertEquals(1, registry.get("switchyard.capture.send").timer().count());
        assertEquals(body.length, registry.get("switchyard.capture.batch.bytes").summary().totalAmount());
        assertEquals(1, failures(registry, "rejected"));
        assertEquals(0, failures(registry, "timeout") + failures(registry, "failed"));
    }

    // R-MET-6, R-TRC-4: the span keeps "failed" for a timeout, the counter tells it apart
    @Test
    void timeoutIsCountedApartFromAFailure() throws IOException {
        proxyDelayMillis = 1_000;
        Dispatcher slow = dispatcher(ingestion.getAddress().getPort(), Duration.ofMillis(100));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        slow.metrics(SwitchyardMetrics.of(registry));
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        Dispatcher refused = dispatcher(closed, Duration.ofSeconds(2));
        refused.metrics(SwitchyardMetrics.of(registry));

        assertEquals("failed", slow.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));
        assertEquals("failed", refused.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));

        assertEquals(1, failures(registry, "timeout"));
        assertEquals(1, failures(registry, "failed"));
        assertEquals(2, registry.get("switchyard.capture.send").timer().count());
    }

    private static double failures(SimpleMeterRegistry registry, String outcome) {
        return registry.get("switchyard.capture.send.failures").tag("outcome", outcome).counter().count();
    }

    // R-TRC-1
    @Test
    void dispatchCarriesTheContextOfTheCurrentSpan() {
        SpanContext context = SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault());
        try (Scope ignored = Span.wrap(context).makeCurrent()) {
            dispatcher().send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8));
        }

        assertEquals(List.of("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"), traceparents);
    }

    // R-TRC-6: without tracing, the current span context is invalid
    @Test
    void dispatchWithoutSpanSendsNoTraceparent() {
        dispatcher().send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of("null"), traceparents);
    }

    // R-TRC-4
    @Test
    void spanAttributesNameTheBatchButNoUserSessionOrToken() {
        Span span = SdkTracerProvider.builder().build().get("test").spanBuilder(Tracing.DISPATCH_SPAN).startSpan();
        UUID batchId = UUID.randomUUID();

        Tracing.describe(span, batchId, "realm", ClusterName.BLUE, ClusterName.GREEN, "26.8.2", ITEMS, true);
        Tracing.outcome(span, "sent");

        Map<String, String> attributes = new HashMap<>();
        ((ReadableSpan) span).toSpanData().getAttributes().forEach((key, value) -> attributes.put(key.getKey(), String.valueOf(value)));
        assertEquals(Map.of("switchyard.batch.id", batchId.toString(), "switchyard.realm", "realm", "switchyard.source", "BLUE",
                "switchyard.target", "GREEN", "switchyard.source_version", "26.8.2",
                "switchyard.items", "USER_LOGOUT=1,SESSION_LOGOUT=3,TOKEN_REVOKE=1", "switchyard.guarded", "true", "switchyard.outcome", "sent"),
                attributes);
    }
}
