// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.ingestion.Ingestion;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;

/** Delivery against in-process Vert.x stubs of each cluster's apply endpoint and capture endpoint (R-DLV-1 … R-DLV-8). */
class DeliveryTest {

    private static final SpillDirectory SPILL_OFF = new SpillDirectory("", 0, 1024);
    private static final long BACKOFF_MS = 30;
    private static final long MAX_BACKOFF_MS = 60;

    private static Vertx vertx;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A stub cluster; {@code label} of a request is the session ID of its first item. */
    private static final class Stub {
        final HttpServer server;
        volatile boolean ready;
        final AtomicInteger probes = new AtomicInteger();
        final List<String> arrivals = new CopyOnWriteArrayList<>();
        final Map<String, List<Long>> arrivalTimes = new ConcurrentHashMap<>();
        final List<String> requestLines = new CopyOnWriteArrayList<>();
        final List<Integer> clientPorts = new CopyOnWriteArrayList<>();
        final List<String> authorizations = new CopyOnWriteArrayList<>();
        final List<String> traceparents = new CopyOnWriteArrayList<>();
        final List<String> applyBys = new CopyOnWriteArrayList<>();
        final List<String> resyncBodies = new CopyOnWriteArrayList<>();
        final Map<String, Promise<Integer>> gates = new ConcurrentHashMap<>();
        volatile Function<String, Integer> auto = label -> 204;
        volatile String body422 = "{\"error\":\"not_applicable\",\"item\":1,\"reason\":\"nope\"}";

        Stub() throws Exception {
            server = vertx.createHttpServer().requestHandler(request -> {
                if (request.path().equals("/realms/master/switchyard/capture")) {
                    probes.incrementAndGet();
                    if (ready) {
                        request.response().putHeader("Content-Type", "application/json").end(
                                "{\"cluster\":\"GREEN\",\"record\":{\"state\":\"SLEEPING\",\"storedAt\":1},"
                                        + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}");
                    } else {
                        request.response().setStatusCode(503).end();
                    }
                    return;
                }
                if (request.path().equals("/realms/my%20realm/switchyard/resync")) {
                    request.body().onSuccess(body -> {
                        resyncBodies.add(body.toString());
                        request.response().setStatusCode(202).end("{\"outcome\":\"outbox\",\"entries\":1}");
                    });
                    return;
                }
                request.body().onSuccess(body -> {
                    String label;
                    try {
                        label = MAPPER.readValue(body.getBytes(), SwitchyardBatch.class).items().stream()
                                .map(item -> item.clear().sessionId()).findFirst().orElseThrow();
                    } catch (Exception e) {
                        request.response().setStatusCode(400).end();
                        return;
                    }
                    requestLines.add(request.method() + " " + request.path());
                    clientPorts.add(request.connection().remoteAddress().port());
                    authorizations.add(request.getHeader("Authorization"));
                    traceparents.add(request.getHeader("traceparent"));
                    applyBys.add(request.getHeader(WireHeaders.APPLY_BY));
                    arrivalTimes.computeIfAbsent(label, k -> new CopyOnWriteArrayList<>()).add(System.nanoTime());
                    arrivals.add(label);
                    Integer status = auto == null ? null : auto.apply(label);
                    Future<Integer> answer = status != null ? Future.succeededFuture(status) : gate(label).future();
                    answer.onSuccess(code -> request.response().setStatusCode(code).end(code == 422 ? body422 : ""));
                });
            }).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        int port() {
            return server.actualPort();
        }

        Promise<Integer> gate(String label) {
            return gates.computeIfAbsent(label, k -> Promise.promise());
        }

        int arrivalsOf(String label) {
            return (int) arrivals.stream().filter(label::equals).count();
        }
    }

    private static final List<String> LOG_LINES = new CopyOnWriteArrayList<>();
    private static final java.util.logging.Logger DELIVERER_LOGGER = java.util.logging.Logger.getLogger(Deliverer.class.getName());
    private static final java.util.logging.Handler LOG_HANDLER = new java.util.logging.Handler() {
        @Override
        public void publish(java.util.logging.LogRecord record) {
            if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
                LOG_LINES.add(new java.util.logging.SimpleFormatter().formatMessage(record));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    private Stub blueStub;
    private Stub greenStub;
    @TempDir
    java.nio.file.Path spillDirectory;

    private InMemoryEventStore store;
    private final List<Long> releaseBackoffs = new CopyOnWriteArrayList<>();
    private ReadinessMonitor readiness;
    private CaptureMonitor captureMonitor;
    private Deliverer deliverer;
    private ParkedKeyResync outbox;
    private DeliveryWorker worker;
    private Ingestion ingestion;
    private InMemorySpanExporter spans;
    private Tracing tracing;
    private SimpleMeterRegistry registry;
    private QueueMetrics metrics;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void setUp() throws Exception {
        blueStub = new Stub();
        greenStub = new Stub();
        LOG_LINES.clear();
        releaseBackoffs.clear();
        DELIVERER_LOGGER.addHandler(LOG_HANDLER);
        start(Map.of());
    }

    private void restart(Map<String, String> extra) {
        store.close();
        worker.close();
        captureMonitor.close();
        deliverer.close();
        outbox.close();
        start(extra);
    }

    private void start(Map<String, String> extra) {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret");
        properties.put("switchyard.clusters.blue.url", "http://localhost:" + blueStub.port());
        properties.put("switchyard.clusters.green.url", "http://localhost:" + greenStub.port());
        properties.put("switchyard.forward-timeout", "1s");
        properties.put("switchyard.delivery.concurrency", "3");
        properties.put("switchyard.delivery.initial-backoff", BACKOFF_MS + "ms");
        properties.put("switchyard.delivery.max-backoff", MAX_BACKOFF_MS + "ms");
        properties.put("switchyard.delivery.poll-interval", "20ms");
        properties.put("switchyard.readiness.interval", "10ms");
        properties.putAll(extra);
        SwitchyardConfig config = ConfigTest.map(properties);

        store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), spillDirectory, MAPPER);
        readiness = new ReadinessMonitor();
        captureMonitor = new CaptureMonitor(vertx, config, new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), readiness, MAPPER, new ClusterVersions());
        spans = InMemorySpanExporter.create();
        tracing = new Tracing(OpenTelemetrySdk.builder().setTracerProvider(
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build()).build(), false);
        registry = new SimpleMeterRegistry();
        metrics = QueueMetricsTest.create(registry, config, store);
        outbox = new ParkedKeyResync(vertx, config, store, readiness, MAPPER);
        outbox.start();
        deliverer = new Deliverer(vertx, config, recording(store), MAPPER, new ClusterVersions(), tracing, metrics, outbox);
        worker = new DeliveryWorker(vertx, config, store, readiness, deliverer);
        ingestion = new Ingestion(store, readiness, deliverer, worker, new CutoverRun(), vertx, config, new InMemoryStateStore(Mode.DRAINING_TO_GREEN, java.time.Clock.systemUTC()), tracing, metrics, SPILL_OFF);
        captureMonitor.start();
        worker.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        DELIVERER_LOGGER.removeHandler(LOG_HANDLER);
        store.close();
        worker.close();
        captureMonitor.close();
        deliverer.close();
        outbox.close();
        blueStub.server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        greenStub.server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** The store, passing every call on and recording the backoff of each {@code release}. */
    private SwitchyardEventStore recording(InMemoryEventStore delegate) {
        return (SwitchyardEventStore) java.lang.reflect.Proxy.newProxyInstance(SwitchyardEventStore.class.getClassLoader(), new Class<?>[] {SwitchyardEventStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("release")) {
                        releaseBackoffs.add(((Duration) args[1]).toMillis());
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static SwitchyardBatch batch(ClusterName source, String user, String label) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4", "0123456789abcdef", "my realm", 1L, List.of(user),
                List.of(label), null, List.of(SwitchyardItem.of(new SessionLogout(label, user), NONCE, BODY)), null, null);
    }

    private Future<IngestResponse> toGreen(String user, String label, String session) {
        return ingestion.ingest(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "my realm",
                1L, List.of(user), List.of(session), null, List.of(SwitchyardItem.of(new SessionLogout(label, user), NONCE, BODY)), null, null), 100);
    }

    private Future<IngestResponse> toGreenWithKey(String user, String label, String hash) {
        return ingestion.ingest(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "my realm",
                1L, List.of(user), List.of(), List.of(hash), List.of(SwitchyardItem.of(new SessionLogout(label, user), NONCE, BODY)), null, null), 100);
    }

    private Future<IngestResponse> toGreen(String user, String label) {
        return ingestion.ingest(batch(ClusterName.BLUE, user, label), 100);
    }

    private Future<IngestResponse> toBlue(String user, String label) {
        return ingestion.ingest(batch(ClusterName.GREEN, user, label), 100);
    }

    private static void await(String what, Callable<Boolean> condition) {
        Awaitility.await(what).pollInterval(Duration.ofMillis(2)).until(condition);
    }

    private static IngestResponse get(Future<IngestResponse> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLER_SPAN_ID = "00f067aa0ba902b7";

    private static Context caller() {
        return Context.root().with(io.opentelemetry.api.trace.Span.wrap(
                SpanContext.createFromRemoteParent(TRACE_ID, CALLER_SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault())));
    }

    /** Waits for the span, because a span may end just after the future that the test awaits completes. */
    private SpanData span(String name) {
        await("the span " + name, () -> spans.getFinishedSpanItems().stream().anyMatch(s -> s.getName().equals(name)));
        return spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void replacesAConnectionOnceItsMaximumLifetimeEnded() throws Exception {
        restart(Map.of("switchyard.connection.max-lifetime", "300ms"));
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        get(toGreen("u1", "lt1"));
        get(toGreen("u2", "lt2"));
        assertEquals(2, greenStub.clientPorts.size());
        assertEquals(greenStub.clientPorts.get(0), greenStub.clientPorts.get(1), "quick deliveries reuse a connection");

        Thread.sleep(700);
        get(toGreen("u3", "lt3"));
        assertEquals(3, greenStub.clientPorts.size());
        assertNotEquals(greenStub.clientPorts.get(1), greenStub.clientPorts.get(2), "a connection past its lifetime is replaced");
    }

    @Test
    void tracesTheIngestAndTheDeliveryUnderTheReceivedContext() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "my realm", 1L,
                List.of("secret-user"), List.of("secret-session"), null,
                List.of(SwitchyardItem.of(new SessionLogout("secret-session", "secret-user"), NONCE, BODY), SwitchyardItem.of(new SessionLogout("s2", "secret-user"), NONCE, BODY)), null, Boolean.TRUE);

        IngestResponse response = get(ingestion.ingest(batch, 100, caller()));

        assertEquals(DeliveryOutcome.APPLIED, response.outcome());
        // The response can complete before the spans end
        await("the spans", () -> spans.getFinishedSpanItems().stream().map(SpanData::getName).distinct()
                .filter(n -> n.equals("switchyard ingest") || n.equals("switchyard deliver")).count() == 2);
        SpanData ingest = span("switchyard ingest");
        SpanData deliver = span("switchyard deliver");
        assertEquals(TRACE_ID, ingest.getTraceId());
        assertEquals(CALLER_SPAN_ID, ingest.getParentSpanId());
        assertEquals(ingest.getSpanId(), deliver.getParentSpanId());
        assertEquals(TRACE_ID, deliver.getTraceId());
        assertEquals("00-" + TRACE_ID + "-" + deliver.getSpanId() + "-01", greenStub.traceparents.getFirst());
        assertEquals("applied", ingest.getAttributes().get(Tracing.OUTCOME));
        assertEquals("applied", deliver.getAttributes().get(Tracing.OUTCOME));
        for (SpanData data : List.of(ingest, deliver)) {
            var attributes = data.getAttributes();
            assertEquals(batch.batchId().toString(), attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("switchyard.batch.id")));
            assertEquals(response.seqId(), attributes.get(Tracing.SEQ_ID));
            assertEquals("my realm", attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("switchyard.realm")));
            assertEquals("BLUE", attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("switchyard.source")));
            assertEquals("GREEN", attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("switchyard.target")));
            assertEquals("26.6.4", attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("switchyard.source_version")));
            assertEquals("SESSION_LOGOUT=2", attributes.get(io.opentelemetry.api.common.AttributeKey.stringKey("switchyard.items")));
            assertEquals(Boolean.FALSE, attributes.get(io.opentelemetry.api.common.AttributeKey.booleanKey("switchyard.guarded")));
            assertFalse(attributes.toString().contains("secret"), "no user or session ID in an attribute");
        }
    }

    @Test
    void keepsTheIngestContextForEachDeliveryAttemptAndMarksARetry() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        AtomicInteger calls = new AtomicInteger();
        greenStub.auto = label -> calls.incrementAndGet() == 1 ? 503 : 204;

        IngestResponse response = get(ingestion.ingest(batch(ClusterName.BLUE, "u", "x"), 100, caller()));

        assertEquals(DeliveryOutcome.QUEUED, response.outcome());
        await("the retry", () -> store.stats(ClusterName.GREEN).delivered() == 1);
        await("both attempts' spans", () -> spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard deliver")).count() == 2);
        SpanData ingest = span("switchyard ingest");
        var delivers = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard deliver")).toList();
        assertEquals(List.of("retry", "applied"), delivers.stream().map(s -> s.getAttributes().get(Tracing.OUTCOME)).toList());
        assertTrue(delivers.stream().allMatch(s -> s.getParentSpanId().equals(ingest.getSpanId())));
        assertEquals(delivers.stream().map(s -> "00-" + TRACE_ID + "-" + s.getSpanId() + "-01").toList(), greenStub.traceparents);
    }

    @Test
    void tellsTheTargetTheTimeAfterWhichItMustNotApply() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        long before = System.currentTimeMillis();

        assertEquals(DeliveryOutcome.APPLIED, get(toGreen("u", "x")).outcome());

        long applyBy = Long.parseLong(greenStub.applyBys.getFirst());
        // the default request timeout of 30 s, less the margin of 5 s
        assertTrue(applyBy >= before + 25_000 && applyBy <= System.currentTimeMillis() + 25_000, "apply by " + (applyBy - before) + " ms after the send");
        assertEquals(2_000, Deliverer.applyBy(0, Duration.ofSeconds(4)), "half of a request timeout shorter than 10 s");
    }

    @Test
    void recordsTheOutcomeOfARejectedDelivery() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        greenStub.auto = label -> 422;
        assertEquals(DeliveryOutcome.FAILED, get(toGreen("u", "x")).outcome());
        assertEquals("failed", span("switchyard deliver").getAttributes().get(Tracing.OUTCOME));
        assertEquals("failed", span("switchyard ingest").getAttributes().get(Tracing.OUTCOME));
    }

    @Test
    void recordsNoSpanAndSendsNoTraceparentWhileTracingIsDisabled() throws Exception {
        Tracing off = new Tracing(OpenTelemetry.noop(), true);
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret");
        properties.put("switchyard.forward-timeout", "2s");
        properties.put("switchyard.clusters.green.url", "http://localhost:" + greenStub.port());
        SwitchyardConfig config = ConfigTest.map(properties);
        // A store of its own, so the shared worker, which delivers through the traced deliverer, never claims this batch
        InMemoryEventStore own = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        Deliverer plain = new Deliverer(vertx, config, own, MAPPER, new ClusterVersions(), off, metrics, outbox);
        Ingestion untraced = new Ingestion(own, readiness, plain, worker, new CutoverRun(), vertx, config, new InMemoryStateStore(Mode.DRAINING_TO_GREEN, java.time.Clock.systemUTC()), off, metrics, SPILL_OFF);
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        Context received = off.extract(name -> name.equals("traceparent") ? "00-" + TRACE_ID + "-" + CALLER_SPAN_ID + "-01" : null);
        IngestResponse response = get(untraced.ingest(batch(ClusterName.BLUE, "u", "x"), 100, received));
        plain.close();

        assertEquals(DeliveryOutcome.APPLIED, response.outcome());
        assertEquals(1, greenStub.traceparents.size());
        assertNull(greenStub.traceparents.getFirst());
        assertTrue(spans.getFinishedSpanItems().isEmpty());
    }

    @Test
    void rejectsABatchWhenTheTargetsQueueIsFull() throws Exception {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.queue.memory-size", "200");
        Ingestion limited = new Ingestion(store, readiness, deliverer, worker, new CutoverRun(), vertx, ConfigTest.map(properties), new InMemoryStateStore(Mode.BLUE, java.time.Clock.systemUTC()), tracing, metrics, SPILL_OFF);

        limited.ingest(batch(ClusterName.BLUE, "user-1", "a"), 100).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        limited.ingest(batch(ClusterName.BLUE, "user-2", "b"), 100).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        Future<IngestResponse> rejected = limited.ingest(batch(ClusterName.BLUE, "user-3", "c"), 100);

        assertTrue(rejected.failed());
        assertInstanceOf(Ingestion.QueueFullException.class, rejected.cause());
        assertEquals(2, store.stats(ClusterName.GREEN).pending());
        assertEquals(1, store.stats(ClusterName.GREEN).rejected());
        assertEquals(2, count("switchyard.queue.received", "GREEN", "accepted"));
        assertEquals(1, count("switchyard.queue.received", "GREEN", "rejected"));
        assertEquals(1, spans.getFinishedSpanItems().stream().filter(s -> "rejected".equals(s.getAttributes().get(Tracing.OUTCOME))).count());
    }

    @Test
    void holdsBatchesWhileNotReadyAndDeliversThemInOrderOnceReady() throws Exception {
        int probes = greenStub.probes.get();
        List<Long> seqIds = new ArrayList<>();
        for (String label : List.of("a1", "a2", "b1")) {
            IngestResponse response = get(toGreen(label.substring(0, 1), label));
            assertEquals(DeliveryOutcome.QUEUED, response.outcome());
            seqIds.add(response.seqId());
        }
        await("further readiness probes", () -> greenStub.probes.get() >= probes + 3);
        assertTrue(greenStub.arrivals.isEmpty(), "nothing may be sent to a cluster that is not ready");
        assertEquals(3, store.stats(ClusterName.GREEN).pending());

        greenStub.ready = true;
        await("catch-up", () -> store.stats(ClusterName.GREEN).delivered() == 3);

        assertEquals(3, greenStub.arrivals.size());
        assertTrue(greenStub.arrivals.indexOf("a1") < greenStub.arrivals.indexOf("a2"));
        assertEquals(0, store.stats(ClusterName.GREEN).pending());
        assertEquals(List.of("POST /realms/my%20realm/switchyard/apply"), greenStub.requestLines.stream().distinct().toList());
        assertEquals(List.of("Bearer s3cret-s3cret-s3cret-s3cret-s3cret"), greenStub.authorizations.stream().distinct().toList());
    }

    @Test
    void deliversSynchronouslyWhenTheTargetIsReady() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        IngestResponse response = get(toGreen("u", "x"));

        assertEquals(DeliveryOutcome.APPLIED, response.outcome());
        assertEquals(1, store.stats(ClusterName.GREEN).delivered());
        assertEquals(0, ingestion.backlog(ClusterName.GREEN));
    }

    @Test
    void deliversOneUsersBatchesInOrderAndOtherUsersConcurrently() {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        toGreen("a", "a1");
        toGreen("a", "a2");
        toGreen("a", "a3");
        toGreen("b", "b1");
        toGreen("c", "c1");
        toGreen("d", "d1");

        await("three users in flight", () -> greenStub.arrivals.containsAll(List.of("a1", "b1", "c1")));
        assertFalse(greenStub.arrivals.contains("a2"), "a user's next batch waits for the previous one");
        assertFalse(greenStub.arrivals.contains("d1"), "the concurrency limit is 3");

        greenStub.gate("b1").complete(204);
        await("d1 takes the free slot", () -> greenStub.arrivals.contains("d1"));
        assertFalse(greenStub.arrivals.contains("a2"));

        greenStub.gate("a1").complete(204);
        await("a2", () -> greenStub.arrivals.contains("a2"));
        assertFalse(greenStub.arrivals.contains("a3"));
        greenStub.gate("a2").complete(204);
        await("a3", () -> greenStub.arrivals.contains("a3"));
        greenStub.gate("a3").complete(204);
        greenStub.gate("c1").complete(204);
        greenStub.gate("d1").complete(204);
        await("all delivered", () -> store.stats(ClusterName.GREEN).delivered() == 6);
    }

    @Test
    void deliversBatchesThatShareOnlyASessionInOrder() {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        toGreen("a", "a1", "s");
        toGreen("b", "b1", "s");
        toGreen("c", "c1", "t");

        await("a1 and c1 in flight", () -> greenStub.arrivals.containsAll(List.of("a1", "c1")));
        assertFalse(greenStub.arrivals.contains("b1"), "a session's next batch waits for the previous one");

        greenStub.gate("a1").complete(204);
        await("b1", () -> greenStub.arrivals.contains("b1"));
        greenStub.gate("b1").complete(204);
        greenStub.gate("c1").complete(204);
        await("all delivered", () -> store.stats(ClusterName.GREEN).delivered() == 3);
    }

    @Test
    void deliversBatchesThatShareOnlyASingleUseKeyInOrder() {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        toGreenWithKey("a", "a1", "h");
        toGreenWithKey("b", "b1", "h");
        toGreenWithKey("c", "c1", "i");

        await("a1 and c1 in flight", () -> greenStub.arrivals.containsAll(List.of("a1", "c1")));
        assertFalse(greenStub.arrivals.contains("b1"), "a key's next batch waits for the previous one");

        greenStub.gate("a1").complete(204);
        await("b1", () -> greenStub.arrivals.contains("b1"));
        greenStub.gate("b1").complete(204);
        greenStub.gate("c1").complete(204);
        await("all delivered", () -> store.stats(ClusterName.GREEN).delivered() == 3);
    }

    @Test
    void marksRejectedBatchesFailedAndContinues() throws Exception {
        greenStub.ready = true;
        greenStub.auto = label -> label.equals("r1") ? 422 : 204;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        assertEquals(DeliveryOutcome.FAILED, get(toGreen("u", "r1")).outcome());
        assertEquals(DeliveryOutcome.APPLIED, get(toGreen("u", "r2")).outcome());

        assertEquals(1, greenStub.arrivalsOf("r1"), "a rejection is final");
        List<FailedBatch> failed = store.failed(ClusterName.GREEN);
        assertEquals(1, failed.size());
        assertEquals("item 1: nope", failed.get(0).reason());
        assertEquals(1, store.stats(ClusterName.GREEN).delivered());
    }

    @Test
    void keepsAsManyDeliveriesInFlightAsTheConcurrencyAllows() {
        restart(Map.of("switchyard.delivery.concurrency", "8"));
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        for (int i = 0; i < 9; i++) {
            toGreen("u" + i, "s" + i);
        }

        await("eight deliveries in flight", () -> greenStub.arrivals.size() == 8);
        Awaitility.await("the ninth waits for a free slot").during(Duration.ofMillis(100)).until(() -> greenStub.arrivals.size() == 8);
        await("all delivered", () -> {
            greenStub.gates.values().forEach(g -> g.tryComplete(204));
            return store.stats(ClusterName.GREEN).delivered() == 9;
        });
    }

    @Test
    void logsTheResyncBodyOfARejectedBatchAndKeepsItInTheStatus() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        greenStub.auto = label -> 422;
        assertEquals(DeliveryOutcome.FAILED, get(toGreen("the-user", "the-session")).outcome());

        String expected = MAPPER.writeValueAsString(MAPPER.readTree("{\"users\":[],\"sessions\":[{\"id\":\"the-session\",\"userId\":\"the-user\"}]}"));
        assertTrue(LOG_LINES.stream().anyMatch(l -> l.startsWith("Cluster GREEN rejected batch ") && l.contains(": item 1: nope; to resync, send ")
                && l.endsWith(expected)), LOG_LINES.toString());
        FailedBatch failed = store.failed(ClusterName.GREEN).get(0);
        assertEquals(MAPPER.readTree(expected), MAPPER.valueToTree(failed.resync()));
    }

    @Test
    void logsAFailedDeliveryOncePerClusterAndStatusPerMinute() {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        greenStub.auto = label -> 500;
        toGreen("a", "w1");
        await("first attempt", () -> greenStub.arrivalsOf("w1") >= 3);
        toGreen("b", "w2");
        await("second batch", () -> greenStub.arrivalsOf("w2") >= 2);
        assertEquals(1, warnings("Delivery to cluster GREEN failed with 500 ").size(), LOG_LINES.toString());

        greenStub.auto = label -> 503;
        await("another status", () -> warnings("Delivery to cluster GREEN failed with 503 ").size() == 1);
        assertTrue(warnings("Delivery to cluster GREEN failed with 500 ").get(0).contains("(seqId "));
        assertTrue(warnings("Delivery to cluster BLUE").isEmpty());
    }

    private double count(String name, String target, String outcome) {
        return registry.get(name).tags("target", target, "outcome", outcome).counter().count();
    }

    @Test
    void countsTheAttemptsOfEachOutcome() throws Exception {
        greenStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));
        AtomicInteger flaky = new AtomicInteger();
        greenStub.auto = label -> switch (label) {
            case "bad" -> 422;
            case "flaky" -> flaky.getAndIncrement() == 0 ? 500 : 204;
            default -> 204;
        };

        get(toGreen("a", "ok"));
        get(toGreen("b", "bad"));
        get(toGreen("c", "flaky"));
        await("the retry", () -> count("switchyard.delivery.attempts", "GREEN", "delivered") == 2);

        assertEquals(2, count("switchyard.delivery.attempts", "GREEN", "delivered"));
        assertEquals(1, count("switchyard.delivery.attempts", "GREEN", "failed"));
        assertEquals(1, count("switchyard.delivery.attempts", "GREEN", "retried"));
        assertEquals(0, count("switchyard.delivery.attempts", "BLUE", "delivered"));
    }

    @Test
    void addsUpTheSlotSecondsOfOverlappingDeliveries() throws Exception {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        toGreen("a", "s1");
        toGreen("b", "s2");
        await("both in flight", () -> greenStub.arrivals.size() == 2);
        Thread.sleep(300);
        greenStub.gates.values().forEach(g -> g.tryComplete(204));
        await("both delivered", () -> store.stats(ClusterName.GREEN).delivered() == 2);

        double seconds = registry.get("switchyard.delivery.slot").tag("target", "GREEN").counter().count();
        assertTrue(seconds >= 0.55 && seconds < 3, "two slots held for about 0.3 s each: " + seconds);
        assertEquals(0, registry.get("switchyard.delivery.slot").tag("target", "BLUE").counter().count());
    }

    private io.micrometer.core.instrument.Timer lag(String draining) {
        return registry.get("switchyard.replication.lag").tags("target", "GREEN", "draining", draining).timer();
    }

    @Test
    void recordsTheReplicationLagWithBothValuesOfDraining() throws Exception {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        Future<IngestResponse> draining = toGreen("a", "d1");
        await("the apply", () -> greenStub.arrivals.size() == 1);
        Thread.sleep(150);
        greenStub.gates.values().forEach(g -> g.tryComplete(204));
        assertEquals(DeliveryOutcome.APPLIED, get(draining).outcome());

        assertEquals(1, lag("true").count());
        assertTrue(lag("true").totalTime(TimeUnit.MILLISECONDS) >= 150, "the wait for the apply counts");
        assertEquals(0, lag("false").count());

        greenStub.auto = label -> 204;
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.clusters.green.url", "http://localhost:" + greenStub.port());
        Ingestion idle = new Ingestion(store, readiness, deliverer, worker, new CutoverRun(), vertx, ConfigTest.map(properties),
                new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), tracing, metrics, SPILL_OFF);
        assertEquals(DeliveryOutcome.QUEUED, get(idle.ingest(batch(ClusterName.BLUE, "b", "b1"), 100)).outcome());
        await("the queued batch", () -> lag("false").count() == 1);
        assertEquals(1, lag("true").count());
    }

    private List<String> warnings(String prefix) {
        return LOG_LINES.stream().filter(l -> l.startsWith(prefix)).toList();
    }

    @Test
    void retriesWithBackoffAndBlocksOnlyTheAffectedUser() throws Exception {
        greenStub.ready = true;
        AtomicInteger attempts = new AtomicInteger();
        greenStub.auto = label -> label.equals("a1") && attempts.incrementAndGet() <= 3 ? 500 : 204;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        assertEquals(DeliveryOutcome.QUEUED, get(toGreen("a", "a1")).outcome());
        toGreen("a", "a2");
        toGreen("b", "b1");

        await("everything delivered", () -> store.stats(ClusterName.GREEN).delivered() == 3);

        assertEquals(4, greenStub.arrivalsOf("a1"));
        assertTrue(greenStub.arrivals.indexOf("b1") < greenStub.arrivals.lastIndexOf("a1"), "b1 is not held back by a1's retries");
        assertTrue(greenStub.arrivals.lastIndexOf("a1") < greenStub.arrivals.indexOf("a2"), "a2 waits until a1 is applied");
        List<Long> times = greenStub.arrivalTimes.get("a1");
        long[] minimumGapMs = {BACKOFF_MS, 2 * BACKOFF_MS, MAX_BACKOFF_MS};
        for (int i = 1; i < times.size(); i++) {
            long gapMs = TimeUnit.NANOSECONDS.toMillis(times.get(i) - times.get(i - 1));
            assertTrue(gapMs >= minimumGapMs[i - 1], "gap " + i + " was " + gapMs + " ms");
        }
    }

    @Test
    void theBackoffDoublesWithEachFailedAttemptOfABatchAndANewBatchStartsAtTheInitialBackoff() throws Exception {
        restart(Map.of("switchyard.delivery.max-backoff", "1s"));
        releaseBackoffs.clear();
        greenStub.ready = true;
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        greenStub.auto = label -> label.equals("a1") ? (first.incrementAndGet() <= 3 ? 500 : 204) : (second.incrementAndGet() <= 1 ? 500 : 204);
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        toGreen("a", "a1");
        await("a1 delivered", () -> store.stats(ClusterName.GREEN).delivered() == 1);
        toGreen("b", "b1");
        await("b1 delivered", () -> store.stats(ClusterName.GREEN).delivered() == 2);

        assertEquals(List.of(BACKOFF_MS, 2 * BACKOFF_MS, 4 * BACKOFF_MS, BACKOFF_MS), releaseBackoffs);
    }

    @Test
    void aBlockedTargetDoesNotBlockTheOther() throws Exception {
        greenStub.ready = true;
        greenStub.auto = label -> 500;
        blueStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN) && readiness.isReady(ClusterName.BLUE));

        assertEquals(DeliveryOutcome.QUEUED, get(toGreen("u", "n1")).outcome());
        await("a retry", () -> greenStub.arrivalsOf("n1") >= 2);

        assertEquals(DeliveryOutcome.APPLIED, get(toBlue("u", "o1")).outcome());
        assertEquals(DeliveryOutcome.APPLIED, get(toBlue("u", "o2")).outcome());
        assertTrue(blueStub.arrivals.containsAll(List.of("o1", "o2")));
        assertEquals(0, store.stats(ClusterName.GREEN).delivered());
    }

    @Test
    void answersQueuedAfterTheForwardTimeoutAndTracksTheSynchronousDelivery() throws Exception {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        IngestResponse response = get(toGreen("u", "slow"));

        assertEquals(DeliveryOutcome.QUEUED, response.outcome());
        assertEquals(1, greenStub.arrivalsOf("slow"));
        assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
        assertEquals(0, ingestion.backlog(ClusterName.GREEN), "a batch under synchronous delivery is no backlog");

        greenStub.gate("slow").complete(204);
        await("the delivery to finish on its own", () -> store.stats(ClusterName.GREEN).delivered() == 1);
        assertEquals(0, ingestion.backlog(ClusterName.GREEN));
        assertEquals(1, greenStub.arrivalsOf("slow"));
    }

    @Test
    void aBatchBehindAnInFlightOneOfTheSameUserStaysQueuedAndIsNotTracked() throws Exception {
        greenStub.ready = true;
        greenStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        toGreen("u", "first");
        IngestResponse second = get(toGreen("u", "second"));

        assertEquals(DeliveryOutcome.QUEUED, second.outcome());
        assertEquals(1, ingestion.backlog(ClusterName.GREEN), "the queued second batch is backlog");
        greenStub.gate("first").complete(204);
        await("second to follow", () -> greenStub.arrivals.contains("second"));
        greenStub.gate("second").complete(204);
        await("both delivered", () -> store.stats(ClusterName.GREEN).delivered() == 2);
    }

    @Test
    void givesUpABatchAfterTheMaximumRetryTimeAndLetsTheNextOneOfItsUserThrough() throws Exception {
        restart(Map.of("switchyard.delivery.max-retry-time", "300ms"));
        blueStub.ready = true;
        greenStub.ready = true;
        greenStub.auto = label -> label.equals("a1") ? 500 : 204;
        await("readiness", () -> readiness.isReady(ClusterName.GREEN));

        assertEquals(DeliveryOutcome.QUEUED, get(toGreen("a", "a1")).outcome());
        toGreen("a", "a2");

        await("a1 given up", () -> store.stats(ClusterName.GREEN).failed() == 1);
        await("a2 delivered", () -> store.stats(ClusterName.GREEN).delivered() == 1);
        assertEquals(0, store.stats(ClusterName.GREEN).pending() + store.stats(ClusterName.GREEN).inFlight());
        String expected = MAPPER.writeValueAsString(MAPPER.readTree("{\"users\":[],\"sessions\":[{\"id\":\"a1\",\"userId\":\"a\"}]}"));
        assertTrue(LOG_LINES.stream().anyMatch(l -> l.startsWith("Gave up delivering batch ") && l.contains("to cluster GREEN: gave up after")
                && l.contains("HTTP 500") && l.endsWith(expected)), LOG_LINES.toString());
        assertEquals(MAPPER.readTree(expected), MAPPER.valueToTree(store.failed(ClusterName.GREEN).get(0).resync()));
        assertEquals(1, count("switchyard.delivery.attempts", "GREEN", "failed"), "a batch given up counts as failed");
        // R-DLV-20: the source's extension is asked to write outbox entries
        await("the outbox request", () -> blueStub.resyncBodies.size() == 1);
        assertEquals(MAPPER.readTree("{\"users\":[],\"sessions\":[{\"id\":\"a1\",\"userId\":\"a\"}],\"outbox\":true}"),
                MAPPER.readTree(blueStub.resyncBodies.getFirst()));
        assertTrue(greenStub.resyncBodies.isEmpty());
        assertTrue(greenStub.arrivals.indexOf("a2") > greenStub.arrivals.lastIndexOf("a1"));
    }

    @Test
    void countsTheRetryTimeOnlyWhileTheTargetIsReady() {
        var clock = new InMemoryEventStoreTest.TestClock();
        var timed = new InMemoryEventStore(new InMemorySequencer(), clock);
        var limit = java.time.Duration.ofMinutes(5);
        long seqId = timed.store(batch(ClusterName.BLUE, "a", "a1"));
        assertEquals(1, timed.claimNext(ClusterName.GREEN, 1).size());
        timed.release(seqId, java.time.Duration.ofMillis(100), "HTTP 500");

        assertTrue(timed.expire(ClusterName.GREEN, true, limit).isEmpty());
        clock.advance(java.time.Duration.ofMinutes(4));
        assertTrue(timed.expire(ClusterName.GREEN, true, limit).isEmpty());
        clock.advance(java.time.Duration.ofMinutes(10));
        assertTrue(timed.expire(ClusterName.GREEN, false, limit).isEmpty());
        clock.advance(java.time.Duration.ofMinutes(10));
        assertTrue(timed.expire(ClusterName.GREEN, false, limit).isEmpty());
        assertTrue(timed.expire(ClusterName.GREEN, true, limit).isEmpty(), "the time of the gap does not count");
        clock.advance(java.time.Duration.ofMinutes(2));

        var expired = timed.expire(ClusterName.GREEN, true, limit);
        assertEquals(1, expired.size());
        assertTrue(expired.get(0).reason().contains("HTTP 500"));
        assertEquals(1, timed.stats(ClusterName.GREEN).failed());
        assertEquals(0, timed.stats(ClusterName.GREEN).pending());
        assertTrue(timed.open(ClusterName.GREEN).isEmpty());
    }

    @Test
    void countsTheRetryTimeOfASpilledBatchFromItsFirstAttemptAfterItIsReadBack() throws Exception {
        var clock = new InMemoryEventStoreTest.TestClock();
        var limits = new SwitchyardEventStore.Limits(100, 16L * 1024 * 1024 + 10_000, true);
        var limit = java.time.Duration.ofMinutes(5);
        var timed = new InMemoryEventStore(new InMemorySequencer(), clock, java.nio.file.Files.createDirectory(spillDirectory.resolve("timed")), MAPPER);
        try {
            long first = timed.store(batch(ClusterName.BLUE, "a", "a1"), 100, limits, false).seqIdOrThrow();
            long second = timed.store(batch(ClusterName.BLUE, "b", "b1"), 100, limits, false).seqIdOrThrow();
            assertEquals(1, timed.stats(ClusterName.GREEN).spilledBatches());

            clock.advance(java.time.Duration.ofHours(1));
            assertTrue(timed.expire(ClusterName.GREEN, true, limit).isEmpty(), "no attempt yet, so nothing counts");
            assertEquals(first, timed.claimNext(ClusterName.GREEN, 1).getFirst().seqId());
            timed.complete(first, DeliveryOutcome.APPLIED, null);
            List<QueuedBatch> claimed = Awaitility.await("the spilled batch read back").pollInSameThread().pollInterval(Duration.ofMillis(2))
                    .until(() -> timed.claimNext(ClusterName.GREEN, 1), c -> !c.isEmpty());
            assertEquals(second, claimed.getFirst().seqId());
            timed.release(second, java.time.Duration.ofMillis(100), "HTTP 500");
            clock.advance(java.time.Duration.ofMinutes(4));
            assertTrue(timed.expire(ClusterName.GREEN, true, limit).isEmpty());
            clock.advance(java.time.Duration.ofMinutes(2));
            assertEquals(1, timed.expire(ClusterName.GREEN, true, limit).size());
        } finally {
            timed.close();
        }
    }

    @Test
    void answersAtTheHandOffAndLogsTheResyncBodyOfABatchWhoseWriteFails() throws Exception {
        store.channelWrite = (channel, buffer, position) -> {
            throw new java.io.IOException("No space left on device");
        };
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.queue.memory-size", "150");
        Ingestion spilling = new Ingestion(store, readiness, deliverer, worker, new CutoverRun(), vertx, ConfigTest.map(properties),
                new InMemoryStateStore(Mode.BLUE, Clock.systemUTC()), tracing, metrics, new SpillDirectory(spillDirectory.toString(), 1L << 30, 1024));
        blueStub.ready = true;
        greenStub.ready = false;

        assertEquals(DeliveryOutcome.QUEUED, get(spilling.ingest(batch(ClusterName.BLUE, "a", "a1"), 100)).outcome());
        assertEquals(DeliveryOutcome.QUEUED, get(spilling.ingest(batch(ClusterName.BLUE, "b", "b1"), 100)).outcome());

        await("the failed write", () -> store.stats(ClusterName.GREEN).failed() == 1);
        await("the line", () -> LOG_LINES.stream().anyMatch(l -> l.startsWith("Gave up spilling batch ")
                && l.contains("for cluster GREEN: the write to the spill failed: ") && l.contains("; to resync, send ") && l.contains("b1")));
        assertEquals(1, count("switchyard.delivery.attempts", "GREEN", "failed"));
        assertEquals(100, store.stats(ClusterName.GREEN).openBytes());
        // R-DLV-20
        await("the outbox request", () -> blueStub.resyncBodies.size() == 1);
        assertTrue(blueStub.resyncBodies.getFirst().contains("b1") && blueStub.resyncBodies.getFirst().contains("\"outbox\":true"));
    }
}
