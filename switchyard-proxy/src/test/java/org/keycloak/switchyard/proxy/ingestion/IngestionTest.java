// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.queue.Deliverer;
import org.keycloak.switchyard.proxy.queue.DeliveryWorker;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.ParkedKeyResync;
import org.keycloak.switchyard.proxy.queue.QueueMetrics;
import org.keycloak.switchyard.proxy.queue.QueueMetricsTest;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.StateStore;

@QuarkusTest
class IngestionTest {

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ObjectMapper mapper;

    @Inject
    InMemorySpanExporter spans;

    @Inject
    Vertx vertx;

    @Inject
    CutoverRun cutover;

    @Inject
    ParkedKeyResync parkedKeyResync;

    @Inject
    Tracing tracing;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> post(String authorization, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String envelope(ClusterName source) throws Exception {
        return envelope(source, null);
    }

    private String envelope(ClusterName source, Boolean resync) throws Exception {
        return mapper.writeValueAsString(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4",
                "0123456789abcdef", "master", 1L, List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY)), resync, null));
    }

    private long pending(ClusterName target) {
        return store.stats(target).pending();
    }

    @Test
    void acceptsBatchesFromBothClustersInEveryMode() throws Exception {
        long last = 0;
        for (Mode mode : Mode.values()) {
            for (ClusterName source : ClusterName.values()) {
                Mode before = modes.current().mode();
                assertTrue(modes.compareAndSet(before, mode, "test"));
                long pendingBefore = pending(source.peer());
                long othersBefore = pending(source);

                var response = post(SECRET, envelope(source));

                assertEquals(202, response.statusCode(), mode + " " + source);
                IngestResponse body = mapper.readValue(response.body(), IngestResponse.class);
                assertTrue(body.seqId() > last, "seqId must strictly increase");
                last = body.seqId();
                assertEquals(DeliveryOutcome.QUEUED, body.outcome());
                assertEquals(pendingBefore + 1, pending(source.peer()));
                assertEquals(othersBefore + (mode.draining() ? 1 : 0), pending(source), "the echo of the logout while draining (R-PRX-27)");
            }
        }
        modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
    }

    @Test
    void recordsNoSpanWhileTracingIsDisabled() throws Exception {
        spans.reset();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Content-Type", "application/json")
                .header("Authorization", SECRET)
                .header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
                .POST(HttpRequest.BodyPublishers.ofString(envelope(ClusterName.BLUE))).build();

        assertEquals(202, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());

        assertTrue(spans.getFinishedSpanItems().isEmpty());
    }

    @Test
    void rejectsMissingOrWrongSecretAndStoresNothing() throws Exception {
        long blue = pending(ClusterName.BLUE);
        long neu = pending(ClusterName.GREEN);
        for (String authorization : new String[] {null, "", "Bearer wrong", "test-secret-at-least-32-bytes-long", "Basic dGVzdC1zZWNyZXQtYXQtbGVhc3QtMzItYnl0ZXMtbG9uZw=="}) {
            assertEquals(401, post(authorization, envelope(ClusterName.BLUE)).statusCode(), String.valueOf(authorization));
        }
        assertEquals(blue, pending(ClusterName.BLUE));
        assertEquals(neu, pending(ClusterName.GREEN));
    }

    @Test
    void rejectsMalformedEnvelopesAndUnknownClustersAndStoresNothing() throws Exception {
        long blue = pending(ClusterName.BLUE);
        long neu = pending(ClusterName.GREEN);
        String valid = envelope(ClusterName.BLUE);
        String[] bodies = {
                "",
                "not json",
                "[]",
                "{}",
                valid.replace("\"BLUE\"", "\"OTHER\""),
                valid.replace("\"BLUE\"", "null"),
                valid.replace("\"schemaVersion\":3", "\"schemaVersion\":1"),
                valid.replaceAll("\"sourceVersion\":\"[^\"]*\",", ""),
                valid.replaceAll("\"sourceVersion\":\"[^\"]*\"", "\"sourceVersion\":\"\""),
                valid.replaceAll("\"batchId\":\"[^\"]*\"", "\"batchId\":\"nope\""),
                valid.replaceAll("\"batchId\":\"[^\"]*\",", ""),
                valid.replace("\"realm\":\"master\"", "\"realm\":\"\""),
                valid.replace("\"userIds\":[\"u1\"]", "\"userIds\":[\"u1\",null]"),
                valid.replace("\"sessionIds\":[\"s1\"]", "\"sessionIds\":[\"s1\",null]"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":null"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":[{\"nonce\":\"n\",\"body\":\"b\"}]"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":[null]"),
                valid.replaceAll("\"body\":\"[^\"]*\"", "\"body\":\"not base64!\""),
        };
        for (String body : bodies) {
            assertEquals(400, post(SECRET, body).statusCode(), body);
        }
        String withKeys = mapper.writeValueAsString(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(),
                ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L, List.of("u1"), List.of("s1"), List.of("h1"),
                List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY)), null, null));
        assertEquals(400, post(SECRET, withKeys.replace("[\"h1\"]", "[\"h1\",null]")).statusCode());
        assertEquals(blue, pending(ClusterName.BLUE));
        assertEquals(neu, pending(ClusterName.GREEN));
    }

    @Test
    void acceptsAbsentOrEmptyUserIds() throws Exception {
        String valid = envelope(ClusterName.BLUE);
        for (String body : new String[] {
                valid.replace("\"userIds\":[\"u1\"],", ""),
                valid.replace("\"userIds\":[\"u1\"]", "\"userIds\":[]")}) {
            long before = pending(ClusterName.GREEN);
            assertEquals(202, post(SECRET, body).statusCode(), body);
            assertEquals(before + 1, pending(ClusterName.GREEN));
        }
    }

    @Test
    void acceptsAbsentOrEmptySessionIds() throws Exception {
        String valid = envelope(ClusterName.BLUE);
        for (String body : new String[] {
                valid.replace("\"sessionIds\":[\"s1\"],", ""),
                valid.replace("\"sessionIds\":[\"s1\"]", "\"sessionIds\":[]")}) {
            long before = pending(ClusterName.GREEN);
            assertEquals(202, post(SECRET, body).statusCode(), body);
            assertEquals(before + 1, pending(ClusterName.GREEN));
        }
    }

    @Test
    void acceptsAResyncBatchOnlyInTheModeOfItsSource() throws Exception {
        try {
            for (Mode mode : Mode.values()) {
                for (ClusterName source : ClusterName.values()) {
                    assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
                    long before = pending(source.peer());
                    boolean allowed = mode.name().equals(source.name());

                    var response = post(SECRET, envelope(source, true));

                    assertEquals(allowed ? 202 : 409, response.statusCode(), mode + " " + source);
                    if (!allowed) {
                        Refusals.assertRefusal(response, 409, StatusCode.RESYNC_WRONG_MODE, "is accepted only in mode " + source, "resync again once the mode is " + source);
                    }
                    assertEquals(allowed ? before + 1 : before, pending(source.peer()), mode + " " + source);
                }
            }
        } finally {
            modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
        }
    }

    @Test
    void acceptsAResyncBatchOfTheClusterWhileItsParkedKeysResync() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        long before = pending(ClusterName.BLUE);
        assertEquals(409, post(SECRET, envelope(ClusterName.GREEN, true)).statusCode());

        parkedKeyResync.setRunning(ClusterName.GREEN, true);
        try {
            assertEquals(202, post(SECRET, envelope(ClusterName.GREEN, true)).statusCode(), "while the run lasts");
        } finally {
            parkedKeyResync.setRunning(ClusterName.GREEN, false);
        }

        assertEquals(409, post(SECRET, envelope(ClusterName.GREEN, true)).statusCode(), "not after it");
        assertEquals(before + 1, pending(ClusterName.BLUE));
    }

    /** An ingestion of its own over one stub that serves the apply endpoint of both clusters, so that the answer per mode and step is observable (R-DLV-8). */
    private final class Harness implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger arrivals = new AtomicInteger();
        volatile Promise<Void> gate;
        final ReadinessMonitor readiness = new ReadinessMonitor();
        final InMemoryEventStore own;
        final io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        final Deliverer deliverer;
        final DeliveryWorker worker;
        final Ingestion ingestion;

        Harness(Mode mode, String forwardTimeout) throws Exception {
            this(mode, forwardTimeout, null);
        }

        Harness(Mode mode, String forwardTimeout, java.nio.file.Path spillDirectory) throws Exception {
            own = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), spillDirectory, mapper);
            server = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
                arrivals.incrementAndGet();
                Promise<Void> held = gate;
                if (held == null) {
                    request.response().setStatusCode(204).end();
                } else {
                    held.future().onSuccess(v -> request.response().setStatusCode(204).end());
                }
            })).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
            properties.put("switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret");
            properties.put("switchyard.clusters.blue.url", "http://localhost:" + server.actualPort());
            properties.put("switchyard.clusters.green.url", "http://localhost:" + server.actualPort());
            properties.put("switchyard.forward-timeout", forwardTimeout);
            properties.put("switchyard.delivery.poll-interval", "1h");
            properties.put("switchyard.queue.memory-size", "150");
            SwitchyardConfig config = ConfigTest.map(properties);
            readiness.update(ClusterName.BLUE, true);
            readiness.update(ClusterName.GREEN, true);
            QueueMetrics metrics = QueueMetricsTest.create(registry, config, own);
            deliverer = new Deliverer(vertx, config, own, mapper, new ClusterVersions(), tracing, metrics,
                    new org.keycloak.switchyard.proxy.queue.ParkedKeyResync(vertx, config, own, readiness, mapper));
            worker = new DeliveryWorker(vertx, config, own, readiness, deliverer);
            worker.start();
            ingestion = new Ingestion(own, readiness, deliverer, worker, cutover, vertx, config, new InMemoryStateStore(mode, Clock.systemUTC()), tracing, metrics,
                    spillDirectory == null ? new SpillDirectory("", 0, 1024) : new SpillDirectory(spillDirectory.toString(), 1L << 30, 1024));
        }

        IngestResponse ingest(ClusterName source) throws Exception {
            return ingestion.ingest(mapper.readValue(envelope(source), SwitchyardBatch.class), 100).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        IngestResponse ingest(SwitchyardBatch batch) throws Exception {
            return ingestion.ingest(batch, 100).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        long delivered(ClusterName target) {
            return own.stats(target).delivered();
        }

        @Override
        public void close() throws Exception {
            own.close();
            worker.close();
            deliverer.close();
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static void await(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(2)).until(condition);
    }

    @Test
    void answersOnceQueuedInTheModesBlueAndGreenAndDeliversInTheBackground() throws Exception {
        for (Mode mode : List.of(Mode.BLUE, Mode.GREEN)) {
            try (Harness harness = new Harness(mode, "10s")) {
                harness.gate = Promise.promise();
                long start = System.nanoTime();

                IngestResponse response = harness.ingest(mode == Mode.BLUE ? ClusterName.BLUE : ClusterName.GREEN);

                assertEquals(DeliveryOutcome.QUEUED, response.outcome(), mode.name());
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "the answer must not wait for the target");
                assertEquals(1, harness.ingestion.backlog(mode == Mode.BLUE ? ClusterName.GREEN : ClusterName.BLUE), "a batch answered before its delivery is backlog");
                await(() -> harness.arrivals.get() == 1);
                harness.gate.complete();
                ClusterName target = mode == Mode.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
                await(() -> harness.delivered(target) == 1);
            }
        }
    }

    @Test
    void theBacklogCountsPendingInFlightAndSpilledBatchesButNotThoseUnderSynchronousDelivery(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            harness.gate = Promise.promise();
            for (int i = 0; i < 4; i++) {
                harness.ingest(ClusterName.BLUE);
            }
            await(() -> harness.arrivals.get() >= 1);
            assertEquals(4, harness.ingestion.backlog(ClusterName.GREEN));
            assertEquals(4, harness.own.stats(ClusterName.GREEN).pending() + harness.own.stats(ClusterName.GREEN).inFlight());
            assertEquals(0, harness.ingestion.backlog(ClusterName.BLUE));
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 4);
            assertEquals(0, harness.ingestion.backlog(ClusterName.GREEN));
        }
        try (Harness harness = new Harness(Mode.DRAINING_TO_GREEN, "100ms")) {
            harness.gate = Promise.promise();
            harness.ingest(ClusterName.BLUE);
            assertEquals(1, harness.own.stats(ClusterName.GREEN).inFlight());
            assertEquals(0, harness.ingestion.backlog(ClusterName.GREEN), "a batch under synchronous delivery is no backlog");
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 1);
        }
    }

    @Test
    void deliversBeforeItAnswersWhileDraining() throws Exception {
        for (Mode mode : List.of(Mode.DRAINING_TO_GREEN, Mode.DRAINING_TO_BLUE)) {
            try (Harness harness = new Harness(mode, "10s")) {
                ClusterName target = mode == Mode.DRAINING_TO_GREEN ? ClusterName.GREEN : ClusterName.BLUE;

                IngestResponse response = harness.ingest(target.peer());

                assertEquals(DeliveryOutcome.APPLIED, response.outcome(), mode.name());
                assertEquals(1, harness.delivered(target));
            }
        }
    }

    @Test
    void answersQueuedOnceTheForwardTimeoutExpiresWhileDraining() throws Exception {
        try (Harness harness = new Harness(Mode.DRAINING_TO_GREEN, "100ms")) {
            harness.gate = Promise.promise();

            IngestResponse response = harness.ingest(ClusterName.BLUE);

            assertEquals(DeliveryOutcome.QUEUED, response.outcome());
            assertEquals(1, harness.arrivals.get());
            assertEquals(0, harness.ingestion.backlog(ClusterName.GREEN), "the attempt that outlived the forward timeout is still under synchronous delivery");
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 1);
        }
    }

    @Test
    void deliversBeforeItAnswersInTheEntryStepOnlyTowardItsTarget() throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s")) {
            assertTrue(cutover.beginEntry(ClusterName.GREEN));
            try {
                assertEquals(DeliveryOutcome.APPLIED, harness.ingest(ClusterName.BLUE).outcome());

                harness.gate = Promise.promise();
                IngestResponse other = harness.ingest(ClusterName.GREEN);
                assertEquals(DeliveryOutcome.QUEUED, other.outcome());
                assertEquals(1, harness.ingestion.backlog(ClusterName.BLUE), "a batch queued behind the step is no synchronous delivery");
                harness.gate.complete();
                await(() -> harness.delivered(ClusterName.BLUE) == 1);
            } finally {
                cutover.endEntry();
            }
            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome(), "back to answering after queueing once the entry step ends");
        }
    }

    @Test
    void answersAtTheHandOffNotAfterTheWriteAndRejectsWhenTheWriterIsBehind(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            var release = new java.util.concurrent.CountDownLatch(1);
            harness.own.channelWrite = (channel, buffer, position) -> {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return channel.write(buffer, position);
            };
            harness.own.maxHandoffs = 1;
            harness.gate = Promise.promise();

            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome());
            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome(), "answered while the write is blocked");
            var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class, () -> harness.ingest(ClusterName.BLUE));
            assertTrue(e.getCause() instanceof Ingestion.QueueFullException);
            assertTrue(e.getCause().getMessage().contains("spill's disk"), e.getCause().getMessage());
            assertEquals(1, harness.own.stats(ClusterName.GREEN).rejected());

            release.countDown();
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 2);
        }
    }

    @Test
    void answersWithoutASeqIdAndCountsParkedForABatchWhoseItemsAreAllParkedOrDropped(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            harness.gate = Promise.promise();
            for (int i = 0; i < 3; i++) {
                assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome());
            }
            assertTrue(harness.own.behindSpill(ClusterName.GREEN));
            SwitchyardBatch snapshots = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "0123456789abcdef",
                    "master", 1L, List.of("u1"), List.of(), null, InMemoryEventStoreTest.items(InMemoryEventStoreTest.upsert("u1")), null, null);

            assertEquals(null, harness.ingest(snapshots), "the answer without a seqId, which the route sends as 204");

            assertEquals(1, harness.registry.get("switchyard.queue.received").tags("target", "BLUE", "outcome", "parked").counter().count());
            assertEquals(0, harness.registry.get("switchyard.queue.received").tags("target", "BLUE", "outcome", "accepted").counter().count());
            assertEquals(0, harness.own.stats(ClusterName.BLUE).pending());
            assertEquals(1, harness.own.stats(ClusterName.GREEN).parkedKeys());
            harness.gate.complete();
        }
    }
}
