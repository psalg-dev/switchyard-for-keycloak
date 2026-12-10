// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.Ingestion;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.FileStateStore;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/** Cutover requests against stub clusters whose readiness the test controls (R-PRX-10 … R-PRX-13, R-PRX-15). */
@QuarkusTest
@TestProfile(CutoverTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CutoverTest {

    private static final int BLUE_PORT = 19091;
    private static final int GREEN_PORT = 19092;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "switchyard.initial-mode", "GREEN",
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static final class Stub {
        final ClusterName name;
        volatile boolean ready;
        volatile Promise<Void> gate;
        volatile CaptureState capture = CaptureState.RECORDING;
        volatile String outbox = "";
        volatile boolean acceptsCapture = true;
        volatile Promise<Void> preflightGate;
        volatile Runnable onPreflight;
        final AtomicInteger preflights = new AtomicInteger();

        Stub(Vertx vertx, ClusterName name, int port) throws Exception {
            this.name = name;
            vertx.createHttpServer().requestHandler(request -> {
                if (!ready && request.path().equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(503).end();
                    return;
                }
                if (request.path().equals("/realms/master/switchyard/preflight")) {
                    preflights.incrementAndGet();
                    Runnable hook = onPreflight;
                    if (hook != null) {
                        hook.run();
                    }
                    Promise<Void> held = preflightGate;
                    if (held == null) {
                        request.response().setStatusCode(204).end();
                    } else {
                        held.future().onSuccess(v -> request.response().setStatusCode(204).end());
                    }
                    return;
                }
                request.body().onSuccess(body -> {
                    if (request.path().equals("/realms/master/switchyard/capture")) {
                        if (request.method().name().equals("POST") && acceptsCapture) {
                            capture = CaptureState.valueOf(body.toJsonObject().getString("state"));
                        }
                        request.response().putHeader("Content-Type", "application/json").end(
                                "{\"cluster\":\"" + this.name + "\",\"record\":{\"state\":\"" + capture + "\",\"storedAt\":1},"
                                        + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000" + outbox + "}");
                        return;
                    }
                    Promise<Void> g = gate;
                    if (g == null) {
                        request.response().setStatusCode(204).end();
                    } else {
                        g.future().onSuccess(v -> request.response().setStatusCode(204).end());
                    }
                });
            }).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static Vertx vertx;
    private static final Map<ClusterName, Stub> STUBS = new EnumMap<>(ClusterName.class);

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    SwitchyardEventStore store;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    Ingestion ingestion;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    CaptureMonitor captures;

    @Inject
    NodeReports nodeReports;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        STUBS.put(ClusterName.BLUE, new Stub(vertx, ClusterName.BLUE, BLUE_PORT));
        STUBS.put(ClusterName.GREEN, new Stub(vertx, ClusterName.GREEN, GREEN_PORT));
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> cutover(String query, String authorization) throws Exception {
        return cutover(query, null, authorization);
    }

    private HttpResponse<String> cutoverBody(String body) throws Exception {
        return cutover("", body, "Bearer test-secret-at-least-32-bytes-long");
    }

    private HttpResponse<String> cutover(String query, String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/cutover" + query))
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> cutover(Mode mode) throws Exception {
        return cutoverBody("{\"mode\":\"" + mode + "\"}");
    }

    private void setReady(boolean blueReady, boolean greenReady) {
        STUBS.get(ClusterName.BLUE).ready = blueReady;
        STUBS.get(ClusterName.GREEN).ready = greenReady;
        await(() -> readiness.isReady(ClusterName.BLUE) == blueReady && readiness.isReady(ClusterName.GREEN) == greenReady
                && (!blueReady || captures.observed(ClusterName.BLUE).recording())
                && (!greenReady || captures.observed(ClusterName.GREEN).recording()));
    }

    private void setCaptureReports(CaptureState blue, CaptureState green) {
        STUBS.get(ClusterName.BLUE).capture = blue;
        STUBS.get(ClusterName.GREEN).capture = green;
        await(() -> reported(ClusterName.BLUE) == blue && reported(ClusterName.GREEN) == green);
    }

    private CaptureState reported(ClusterName cluster) {
        var observed = captures.observed(cluster);
        return observed.report() == null ? null : observed.report().record().state();
    }

    private HttpResponse<String> capture(CaptureState state) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/capture"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}"));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void setMode(Mode mode) {
        assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
    }

    private static void await(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(5)).until(condition);
    }

    private static SwitchyardBatch batchFrom(ClusterName source) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4", "0123456789abcdef", "cutover-realm", 1L,
                List.of("cutover-user"), List.of("cutover-session"), null, List.of(SwitchyardItem.of(new SessionLogout("cutover-session", "cutover-user"), NONCE, BODY)), null, null);
    }

    @Test
    @Order(1)
    void startsInTheConfiguredInitialMode() {
        assertEquals(Mode.GREEN, modes.current().mode());
    }

    private HttpResponse<String> cutover(Mode mode, String drain) throws Exception {
        return cutoverBody("{\"mode\":\"" + mode + "\",\"drain\":\"" + drain + "\"}");
    }

    private JsonNode status() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").GET().build();
        return new ObjectMapper().readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    private List<Timeline.Kind> kinds() {
        return modes.current().timeline().entries().stream().map(Timeline.Entry::kind).toList();
    }

    @Test
    void aRequestForTheOtherClustersModeStartsADrainWithADeadline() throws Exception {
        setReady(true, true);
        for (var step : List.of(List.of(Mode.BLUE, Mode.GREEN), List.of(Mode.GREEN, Mode.BLUE))) {
            setMode(step.get(0));
            var before = Instant.now();
            var response = cutover(step.get(1), "5m");
            assertEquals(200, response.statusCode(), step.toString());
            var drainMode = Mode.valueOf("DRAINING_TO_" + step.get(1));
            assertEquals(drainMode, modes.current().mode());
            var deadline = modes.current().drainDeadline();
            assertTrue(deadline.isAfter(before.plusSeconds(299)) && deadline.isBefore(Instant.now().plusSeconds(301)), deadline.toString());
            var body = new ObjectMapper().readTree(response.body());
            assertEquals(drainMode.name(), body.get("mode").asText());
            assertEquals(deadline, Instant.parse(body.get("drainDeadline").asText()));
            var cutover = status().get("cutover");
            assertEquals("DRAIN", cutover.get("step").asText());
            assertEquals("DRAINING", cutover.get("codes").get(0).asText());
        }
    }

    @Test
    void aNewRequestForTheSameTargetMovesTheDeadlineAndZeroEndsTheDrain() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
        var first = modes.current().drainDeadline();
        assertEquals(200, cutover(Mode.GREEN, "2h").statusCode());
        assertTrue(modes.current().drainDeadline().isAfter(first.plusSeconds(3000)));
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        assertTrue(kinds().contains(Timeline.Kind.DEADLINE));

        assertEquals(200, cutover(Mode.GREEN, "0s").statusCode());
        await(() -> modes.current().mode() == Mode.GREEN);
        assertNull(modes.current().drainDeadline());
        var recorded = kinds();
        assertTrue(recorded.lastIndexOf(Timeline.Kind.CLOSING) > recorded.lastIndexOf(Timeline.Kind.DEADLINE), recorded.toString());
        assertEquals(Timeline.Kind.MODE, recorded.get(recorded.size() - 1));
        assertEquals("drain", modes.current().timeline().entries().get(recorded.size() - 1).by());
    }

    @Test
    void aRequestForTheOriginsModeReturnsAtOnceAndAlsoDuringTheClosingStep() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
        var returned = cutover(Mode.BLUE);
        assertEquals(200, returned.statusCode());
        assertEquals(Mode.BLUE, modes.current().mode());
        assertNull(modes.current().drainDeadline());

        assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
        var held = cutoverRun.admit((state, closing) -> ClusterName.BLUE);
        try {
            assertEquals(200, cutover(Mode.GREEN, "0s").statusCode());
            await(() -> modes.current().closing(Instant.now()));
            assertEquals(200, cutover(Mode.BLUE).statusCode());
            assertEquals(Mode.BLUE, modes.current().mode());
        } finally {
            held.release();
        }
    }

    @Test
    void rejectsADrainingModeNamingTheModeToRequestInstead() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        var response = cutover(Mode.DRAINING_TO_GREEN);
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("DRAINING_TO_GREEN") && response.body().contains("request GREEN instead"), response.body());
        assertEquals(Mode.BLUE, modes.current().mode());
        assertTrue(cutover(Mode.DRAINING_TO_BLUE).body().contains("request BLUE instead"));
    }

    @Test
    void rejectsAnInvalidOrNegativeDrainTime() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(400, cutover(Mode.GREEN, "soon").statusCode());
        assertEquals(400, cutover(Mode.GREEN, "-5s").statusCode());
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    // R-PRX-12
    @Test
    void refusesADrainWhileTheTargetHasSpilledBatchesNamingTheTargetItsBatchesAndItsKeys() throws Exception {
        setReady(true, false);
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
        for (int i = 0; i < 4; i++) {
            store.store(batchFrom(ClusterName.BLUE), 100, limits, false);
        }
        try {
            var response = cutover(Mode.GREEN);
            Refusals.assertRefusal(response, 409, StatusCode.BACKLOG_SPILLED, "cluster GREEN has 1 spilled batches and 0 parked keys", "wait until the status shows no spill");
            assertEquals(Mode.BLUE, modes.current().mode());
            var blockers = status().get("advice").findParents("blockedBy");
            assertTrue(blockers.stream().anyMatch(step -> step.get("blockedBy").toString().contains("BACKLOG_SPILLED")), blockers.toString());
        } finally {
            store.purge(ClusterName.GREEN);
        }
        Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.CLUSTER_NOT_READY, "cluster GREEN is not ready", "start cluster GREEN");
    }

    @Test
    void rejectsARequestForTheCurrentStableModeAndKeepsTheMode() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        Refusals.assertRefusal(cutover(Mode.BLUE), 409, StatusCode.TRANSITION_NOT_ALLOWED, "not allowed", "request one of the allowed modes");
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    @Test
    void theClosingStepWaitsForRequestsInFlightToTheDrainedFromCluster() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        var held = cutoverRun.admit((state, closing) -> ClusterName.BLUE);
        try {
            assertEquals(200, cutover(Mode.GREEN, "0s").statusCode());
            await(() -> modes.current().closing(Instant.now()) && kinds().contains(Timeline.Kind.CLOSING));
            Awaitility.await("the drain held").during(Duration.ofMillis(300)).until(() -> modes.current().mode() == Mode.DRAINING_TO_GREEN);
            var cutover = status().get("cutover");
            assertEquals("CLOSING", cutover.get("step").asText());
            assertEquals(1, cutover.get("requestsInFlight").asInt());
            assertEquals("CLOSING", cutover.get("codes").get(0).asText());
            assertEquals("REQUESTS_IN_FLIGHT", cutover.get("codes").get(1).asText());
        } finally {
            held.release();
        }
        await(() -> modes.current().mode() == Mode.GREEN);
        assertEquals(0, cutoverRun.inFlight(ClusterName.BLUE));
    }

    @Test
    void theClosingStepWaitsForTheTargetsQueue() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            store.store(batchFrom(ClusterName.BLUE));
            await(() -> store.stats(ClusterName.GREEN).inFlight() == 1);
            assertEquals(200, cutover(Mode.GREEN, "0s").statusCode());
            await(() -> kinds().contains(Timeline.Kind.CLOSING));
            Awaitility.await("the drain held").during(Duration.ofMillis(300)).until(() -> modes.current().mode() == Mode.DRAINING_TO_GREEN);
            assertTrue(status().get("cutover").get("codes").toString().contains("PENDING_BATCHES"));
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> modes.current().mode() == Mode.GREEN);
    }

    @Test
    void routesNothingToTheDrainedFromClusterInTheClosingStep() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
        var drain = cutoverRun.admit((state, closing) -> Routing.route(state.mode(), closing, "/realms/r/login-actions/authenticate", ClusterName.BLUE, null));
        assertEquals(ClusterName.BLUE, drain.cluster());
        drain.release();

        var held = cutoverRun.admit((state, closing) -> ClusterName.BLUE);
        try {
            assertEquals(200, cutover(Mode.GREEN, "0s").statusCode());
            await(() -> modes.current().closing(Instant.now()));
            var closing = cutoverRun.admit((state, isClosing) -> Routing.route(state.mode(), isClosing, "/realms/r/login-actions/authenticate", ClusterName.BLUE, null));
            assertEquals(ClusterName.GREEN, closing.cluster());
            closing.release();
        } finally {
            held.release();
        }
        await(() -> modes.current().mode() == Mode.GREEN);
    }

    @Test
    void aRestartedProxyResumesTheDrainWithTheStoredDeadlineOrClosesWhenItPassed() throws Exception {
        var directory = Path.of("target", "cutover-restart").toAbsolutePath();
        if (Files.exists(directory)) {
            try (var files = Files.walk(directory)) {
                files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
        }
        var clock = Clock.systemUTC();
        var first = FileStateStore.open(directory, Mode.BLUE, clock);
        var deadline = clock.instant().plusSeconds(600);
        assertTrue(first.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover", "test", Map.of(), deadline));

        var resumed = FileStateStore.open(directory, Mode.BLUE, clock).current();
        assertEquals(Mode.DRAINING_TO_GREEN, resumed.mode());
        assertEquals(deadline.truncatedTo(java.time.temporal.ChronoUnit.MILLIS), resumed.drainDeadline().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        assertFalse(resumed.closing(clock.instant()));

        assertTrue(first.moveDrainDeadline(Mode.DRAINING_TO_GREEN, clock.instant().minusSeconds(1), "cutover", "test"));
        assertTrue(FileStateStore.open(directory, Mode.BLUE, clock).current().closing(clock.instant()));
    }

    @Test
    void rejectsATargetThatIsNotReady() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, false);
        Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.CLUSTER_NOT_READY, "GREEN is not ready", "start cluster GREEN");
        assertEquals(Mode.BLUE, modes.current().mode());

        setMode(Mode.DRAINING_TO_GREEN);
        var notReady = cutover(Mode.GREEN);
        Refusals.assertRefusal(notReady, 409, StatusCode.CLUSTER_NOT_READY, "GREEN is not ready: its capture endpoint http://localhost:", "start cluster GREEN and wait until it is ready");
        setReady(false, true);
        Refusals.assertRefusal(cutover(Mode.BLUE), 409, StatusCode.CLUSTER_NOT_READY, "BLUE is not ready", "start cluster BLUE");
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        assertEquals(200, cutover(Mode.GREEN).statusCode());
    }

    /** Queues a batch for GREEN that the stub holds, claimed at once by the worker that the ingestion wakes. */
    private void queueHeldBatch() {
        ingestion.ingest(batchFrom(ClusterName.BLUE), 100);
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 1);
    }

    @AfterEach
    void restoreTheEntryLimit() {
        cutoverRun.entryLimit(CutoverRun.ENTRY_LIMIT);
    }

    private List<Timeline.Entry> refusals() {
        return modes.current().timeline().entries().stream().filter(e -> e.kind() == Timeline.Kind.REFUSED).toList();
    }

    @Test
    void theEntryStepRefusesWhenTheQueuedBatchesAreNotAppliedInTimeAndRecordsIt() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        cutoverRun.entryLimit(Duration.ofMillis(800));
        int before = refusals().size();
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();
            Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.BACKLOG, "1 of the 1 batches queued for GREEN at the request were not applied within",
                    "force the cutover with \"force\": true");
            assertEquals(Mode.BLUE, modes.current().mode());
            assertNull(cutoverRun.entering());
            var entries = refusals();
            assertEquals(before + 1, entries.size());
            var entry = entries.get(entries.size() - 1);
            assertEquals("BLUE", entry.from());
            assertEquals("GREEN", entry.to());
            assertEquals(1L, entry.pendingBatches());
            var shown = status().get("timeline").get("entries");
            assertEquals("REFUSED", shown.get(shown.size() - 1).get("kind").asText());
            assertEquals(1, shown.get(shown.size() - 1).get("pendingBatches").asInt());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
        assertEquals(200, cutover(Mode.GREEN).statusCode());
    }

    @Test
    void theEntryStepRefusesAtOnceForABatchOlderThanTheLimit() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        cutoverRun.entryLimit(Duration.ofMillis(150));
        int before = refusals().size();
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();
            Thread.sleep(300);
            long started = System.nanoTime();
            Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.BACKLOG_TOO_OLD, "was accepted more than", "force the cutover with \"force\": true");
            assertTrue(System.nanoTime() - started < Duration.ofSeconds(1).toNanos());
            assertEquals(Mode.BLUE, modes.current().mode());
            assertNull(cutoverRun.entering());
            assertEquals(before + 1, refusals().size());
            assertEquals(1L, refusals().get(before).pendingBatches());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
    }

    @Test
    void theEntryStepWaitsForTheQueuedBatchesThenDrainsAndRefusesAnotherRequestMeanwhile() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();

            var waiting = CompletableFuture.supplyAsync(() -> {
                try {
                    return cutover(Mode.GREEN);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            await(() -> cutoverRun.entering() == ClusterName.GREEN);
            assertFalse(waiting.isDone());
            assertEquals(Mode.BLUE, modes.current().mode());
            Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.ENTRY_STEP_RUNNING, "entry step", "request again");

            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
            var response = waiting.get(5, TimeUnit.SECONDS);
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
            assertNull(cutoverRun.entering());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.tryComplete();
        }
    }

    private HttpResponse<String> forced(Mode mode, String drain) throws Exception {
        return cutoverBody("{\"mode\":\"" + mode + "\",\"drain\":\"" + drain + "\",\"force\":true}");
    }

    private CompletableFuture<HttpResponse<String>> cutoverAsync(String body) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return cutoverBody(body);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    // R-PRX-101
    @Test
    void aForcedRequestDuringAnEntryStepIsRefusedAndARequestWhoseModeChangedMeanwhileIsRefused() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();
            var waiting = cutoverAsync("{\"mode\":\"GREEN\"}");
            await(() -> cutoverRun.entering() == ClusterName.GREEN);
            Refusals.assertRefusal(forced(Mode.GREEN, "0s"), 409, StatusCode.ENTRY_STEP_RUNNING, "entry step", "request again");
            assertEquals(Mode.BLUE, modes.current().mode());

            assertTrue(modes.compareAndSet(Mode.BLUE, Mode.GREEN, "test"));
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
            Refusals.assertRefusal(waiting.get(5, TimeUnit.SECONDS), 409, StatusCode.MODE_CHANGED_CONCURRENTLY, "now GREEN", "request again");
            assertEquals(Mode.GREEN, modes.current().mode());
            assertNull(cutoverRun.entering());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.tryComplete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
    }

    // R-DLV-19
    @Test
    void aBatchIngestedDuringThePreflightAfterTheEntryStepIsDeliveredBeforeItIsAnswered() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        Promise<Void> second = Promise.promise();
        Promise<Void> preflightGate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();
            var waiting = cutoverAsync("{\"mode\":\"GREEN\"}");
            await(() -> cutoverRun.entering() == ClusterName.GREEN);
            int before = STUBS.get(ClusterName.BLUE).preflights.get();
            STUBS.values().forEach(stub -> stub.preflightGate = preflightGate);
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
            await(() -> STUBS.get(ClusterName.BLUE).preflights.get() > before);
            assertEquals(ClusterName.GREEN, cutoverRun.entering());

            STUBS.get(ClusterName.GREEN).gate = second;
            var ingested = ingestion.ingest(batchFrom(ClusterName.BLUE), 100);
            assertFalse(ingested.isComplete());
            assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
            STUBS.get(ClusterName.GREEN).gate = null;
            second.complete();
            await(ingested::isComplete);
            assertEquals(DeliveryOutcome.APPLIED, ingested.result().outcome());
            preflightGate.complete();
            assertEquals(200, waiting.get(5, TimeUnit.SECONDS).statusCode());
            assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        } finally {
            STUBS.values().forEach(stub -> stub.preflightGate = null);
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.tryComplete();
            second.tryComplete();
            preflightGate.tryComplete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
    }

    // R-PRX-104
    @Test
    void aClusterThatBecomesNotReadyDuringThePreflightRefusesTheCutover() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        var green = STUBS.get(ClusterName.GREEN);
        Promise<Void> preflightGate = Promise.promise();
        green.onPreflight = () -> {
            green.ready = false;
            green.preflightGate = preflightGate;
            vertx.setTimer(300, id -> preflightGate.complete());
        };
        try {
            Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.CLUSTER_NOT_READY, "GREEN", "request again");
            assertEquals(Mode.BLUE, modes.current().mode());
        } finally {
            green.onPreflight = null;
            green.preflightGate = null;
            setReady(true, true);
        }
    }

    // R-STA-24
    @Test
    void clearingTheTimelineDuringAForcedDrainKeepsTheDrainForcedAndShownAndTheClosingStepSkipsThePendingBatches() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();
            assertEquals(200, forced(Mode.GREEN, "2s").statusCode());
            assertTrue(modes.current().forced());
            modes.clearTimeline("test");
            assertTrue(modes.current().forced());
            assertEquals(List.of(Timeline.Kind.CLEARED, Timeline.Kind.MODE), kinds());
            assertEquals(1L, modes.current().timeline().entries().get(1).forcedPending());
            await(() -> modes.current().mode() == Mode.GREEN);
            assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
    }

    @Test
    void aForcedCutoverSkipsTheBacklogRefusalAndTheClosingStepsWaitForTheQueueAndKeepsTheResyncBody() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            queueHeldBatch();
            cutoverRun.entryLimit(Duration.ofMillis(300));
            Refusals.assertRefusal(cutover(Mode.GREEN, "0s"), 409, StatusCode.BACKLOG, "not applied within", "\"force\": true");
            cutoverRun.entryLimit(CutoverRun.ENTRY_LIMIT);
            assertEquals(400, cutoverBody("{\"mode\":\"GREEN\",\"force\":\"maybe\"}").statusCode());

            long started = System.nanoTime();
            assertEquals(200, forced(Mode.GREEN, "0s").statusCode());
            assertTrue(System.nanoTime() - started < Duration.ofSeconds(5).toNanos());
            await(() -> modes.current().mode() == Mode.GREEN);
            assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
            var entry = modes.current().timeline().entries().stream().filter(e -> e.forcedPending() != null).findFirst().orElseThrow();
            assertEquals(1L, entry.forcedPending());
            var forcedCutover = status().get("forcedCutover");
            assertEquals("GREEN", forcedCutover.get("to").asText());
            assertEquals(1, forcedCutover.get("pendingBatches").asInt());
            assertEquals("cutover-session", forcedCutover.get("resync").get("sessions").get(0).get("id").asText());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
    }

    @Test
    void aForcedClosingStepStillWaitsForRequestsInFlightAndARequestDuringTheDrainForcesIt() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
        assertFalse(modes.current().forced());
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        var held = cutoverRun.admit((state, closing) -> ClusterName.BLUE);
        try {
            store.store(batchFrom(ClusterName.BLUE));
            await(() -> store.stats(ClusterName.GREEN).inFlight() == 1);
            assertEquals(200, forced(Mode.GREEN, "0s").statusCode());
            assertTrue(modes.current().forced());
            await(() -> kinds().contains(Timeline.Kind.CLOSING));
            Awaitility.await("the drain held").during(Duration.ofMillis(300)).until(() -> modes.current().mode() == Mode.DRAINING_TO_GREEN);
            assertEquals("[CLOSING,REQUESTS_IN_FLIGHT]", status().get("cutover").get("codes").toString().replace("\"", ""));
        } finally {
            held.release();
        }
        await(() -> modes.current().mode() == Mode.GREEN);
        STUBS.get(ClusterName.GREEN).gate = null;
        gate.complete();
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
    }

    @Test
    void aForcedRequestSurvivesARestartAndANormalOneEndsTheForce() throws Exception {
        var directory = Path.of("target", "cutover-forced").toAbsolutePath();
        if (Files.exists(directory)) {
            try (var files = Files.walk(directory)) {
                files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
        }
        var clock = Clock.systemUTC();
        var first = FileStateStore.open(directory, Mode.BLUE, clock);
        var deadline = clock.instant().plusSeconds(600);
        assertTrue(first.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover", "test", Map.of(), deadline, 3L));
        assertTrue(FileStateStore.open(directory, Mode.BLUE, clock).current().forced());
        assertTrue(first.moveDrainDeadline(Mode.DRAINING_TO_GREEN, deadline, "cutover", "test"));
        assertFalse(FileStateStore.open(directory, Mode.BLUE, clock).current().forced());
    }

    @Test
    void rejectsADrainingModeWhileAClusterDoesNotRecord() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        STUBS.values().forEach(stub -> stub.acceptsCapture = false);
        try {
            setCaptureReports(CaptureState.RECORDING, CaptureState.SLEEPING);
            Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.CLUSTER_NOT_RECORDING, "GREEN reports the capture state SLEEPING, not RECORDING", "wake Switchyard on cluster GREEN");
            assertEquals(Mode.BLUE, modes.current().mode());

            setMode(Mode.GREEN);
            setCaptureReports(CaptureState.SLEEPING, CaptureState.RECORDING);
            Refusals.assertRefusal(cutover(Mode.BLUE), 409, StatusCode.CLUSTER_NOT_RECORDING, "BLUE reports the capture state SLEEPING", "wake Switchyard on cluster BLUE");
            assertEquals(Mode.GREEN, modes.current().mode());
        } finally {
            STUBS.values().forEach(stub -> stub.acceptsCapture = true);
            setCaptureReports(CaptureState.RECORDING, CaptureState.RECORDING);
        }
        assertEquals(200, cutover(Mode.BLUE).statusCode());
    }

    // R-PRX-112: the refusal names the cluster, the counts and the calls; a report without an outbox, as on Keycloak 26.6, blocks nothing
    @Test
    void rejectsTheStartOfACutoverWhileAnOutboxHasAnEntryAndAcceptsItOnceItIsEmpty() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        try {
            STUBS.get(ClusterName.BLUE).outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":0}";
            await(() -> captures.observed(ClusterName.BLUE).outbox() != null && !captures.observed(ClusterName.BLUE).outboxNotEmpty());
            STUBS.get(ClusterName.BLUE).outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":1,\"oldestCreatedAt\":1}";
            assertFalse(captures.observed(ClusterName.BLUE).outboxNotEmpty(), "the observed report is still empty before the cutover request");
            Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.OUTBOX_NOT_EMPTY, "the outbox of cluster BLUE has 0 pending entries and 1 dead letter",
                    "POST /admin/realms/<realm>/switchyard/outbox/requeue");
            assertEquals(Mode.BLUE, modes.current().mode());

            STUBS.get(ClusterName.BLUE).outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":0}";
            assertEquals(200, cutover(Mode.GREEN).statusCode());
        } finally {
            STUBS.get(ClusterName.BLUE).outbox = "";
        }
    }

    // R-PRX-112: entries that arise during the drain, pending or dead, do not extend the closing step
    @Test
    void theClosingStepDoesNotWaitForOutboxEntriesThatArisedDuringTheDrain() throws Exception {
        for (String outbox : List.of(",\"outbox\":{\"pending\":1,\"deadLetters\":0,\"oldestCreatedAt\":1}",
                ",\"outbox\":{\"pending\":0,\"deadLetters\":1,\"oldestCreatedAt\":1}")) {
            setReady(true, true);
            setMode(Mode.BLUE);
            try {
                assertEquals(200, cutover(Mode.GREEN, "1h").statusCode());
                STUBS.get(ClusterName.BLUE).outbox = outbox;
                await(() -> captures.observed(ClusterName.BLUE).outboxNotEmpty());
                assertTrue(modes.moveDrainDeadline(Mode.DRAINING_TO_GREEN, Instant.now().minusSeconds(1), "test", "test"));
                await(() -> modes.current().mode() == Mode.GREEN);
                assertTrue(captures.observed(ClusterName.BLUE).outboxNotEmpty());
            } finally {
                STUBS.get(ClusterName.BLUE).outbox = "";
                setReady(true, true);
                setMode(Mode.BLUE);
            }
        }
    }

    private void report(String node, long sentAt) {
        nodeReports.put(new NodeReport(ClusterName.GREEN, node, CaptureState.RECORDING, 3_600_000L, "cutover-kc", new NodeReport.View("v1", List.of("cutover-a", "cutover-b")),
                List.of(), new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of()), sentAt));
    }

    @Test
    void rejectsADrainingModeWhileAMemberOfAReportedViewDoesNotReport() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        report("cutover-a", System.currentTimeMillis());
        Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.NODE_NOT_RECORDING, "cluster GREEN has nodes that do not record or do not report: cutover-b",
                "start or fix those nodes");
        assertEquals(Mode.BLUE, modes.current().mode());

        report("cutover-b", System.currentTimeMillis());
        assertEquals(200, cutover(Mode.GREEN).statusCode());
    }

    @Test
    void rejectsTheStartOfACutoverWhileANodesClockDiffersFromTheProxysAndAcceptsItOnceItDoesNot() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        report("cutover-a", System.currentTimeMillis());
        report("cutover-b", System.currentTimeMillis());
        report("cutover-skewed", System.currentTimeMillis() - 10_000);
        var first = nodeReports.reports(ClusterName.GREEN).stream().filter(entry -> entry.report().nodeName().equals("cutover-skewed")).findFirst().orElseThrow();
        Awaitility.await().pollInterval(Duration.ofMillis(100)).until(() -> Instant.now().isAfter(first.receivedAt().plusSeconds(5)));
        report("cutover-skewed", System.currentTimeMillis() - 10_000);
        Refusals.assertRefusal(cutover(Mode.GREEN), 409, StatusCode.CLOCK_DIFFERS, "cutover-skewed", "synchronize the clocks");
        assertEquals(Mode.BLUE, modes.current().mode());

        report("cutover-skewed", System.currentTimeMillis());
        assertEquals(200, cutover(Mode.GREEN).statusCode());
    }

    @Test
    void rejectsACaptureChangeWhileDrainingAndAcceptsItOtherwise() throws Exception {
        setReady(true, true);
        setMode(Mode.DRAINING_TO_GREEN);
        Refusals.assertRefusal(capture(CaptureState.SLEEPING), 409, StatusCode.CAPTURE_CHANGE_WHILE_DRAINING, "DRAINING_TO_GREEN", "wait until draining ends");
        assertEquals(CaptureState.RECORDING, STUBS.get(ClusterName.BLUE).capture);

        setMode(Mode.GREEN);
        try {
            var response = capture(CaptureState.SLEEPING);
            assertEquals(200, response.statusCode());
            assertEquals(CaptureState.SLEEPING, modes.current().capture());
            assertEquals(CaptureState.SLEEPING, STUBS.get(ClusterName.BLUE).capture);
            assertEquals(CaptureState.SLEEPING, STUBS.get(ClusterName.GREEN).capture);
            Refusals.assertRefusal(cutover(Mode.BLUE), 409, StatusCode.CLUSTER_NOT_RECORDING, "BLUE reports the capture state SLEEPING", "wake Switchyard");
        } finally {
            assertEquals(200, capture(CaptureState.RECORDING).statusCode());
            setCaptureReports(CaptureState.RECORDING, CaptureState.RECORDING);
        }
        assertEquals(200, cutover(Mode.BLUE).statusCode());
    }

    @Test
    void rejectsAMissingOrWrongSecret() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(401, cutover("?mode=GREEN", null).statusCode());
        assertEquals(401, cutover("?mode=GREEN", "Bearer wrong").statusCode());
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    @Test
    void rejectsAMissingOrUnknownMode() throws Exception {
        assertEquals(400, cutover("", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        assertEquals(400, cutoverBody("{}").statusCode());
        assertEquals(400, cutoverBody("{\"mode\":\"SIDEWAYS\"}").statusCode());
        assertEquals(400, cutover("?mode=SIDEWAYS", "Bearer test-secret-at-least-32-bytes-long").statusCode());
    }

    @Test
    void rejectsABodyThatIsNotAnObjectOrHasAnUnknownFieldOrAWrongType() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        for (String body : List.of("not json", "[\"GREEN\"]", "\"GREEN\"", "{\"mode\":\"GREEN\",\"drian\":\"0s\"}",
                "{\"mode\":1}", "{\"mode\":\"GREEN\",\"drain\":0}", "{\"mode\":\"GREEN\",\"drain\":\"-1s\"}", "{\"mode\":\"GREEN\",\"force\":\"true\"}")) {
            assertEquals(400, cutoverBody(body).statusCode(), body);
        }
        assertTrue(cutoverBody("{\"mode\":\"GREEN\",\"drian\":\"0s\"}").body().contains("drian"));
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    @Test
    void theDeprecatedQueryParametersStillSwitchButNotTogetherWithABody() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(400, cutover("?drain=0s", "{\"mode\":\"GREEN\"}", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        assertEquals(Mode.BLUE, modes.current().mode());
        assertEquals(200, cutover("?mode=GREEN&drain=0s", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        Awaitility.await("the switch to GREEN").atMost(Duration.ofSeconds(10)).until(() -> modes.current().mode() == Mode.GREEN);
    }
}
