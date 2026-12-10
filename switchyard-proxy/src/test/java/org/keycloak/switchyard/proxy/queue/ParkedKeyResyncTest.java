// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.sync;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.upsert;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.FakeCluster.ResyncAnswer;
import org.keycloak.switchyard.proxy.FakeCluster.ResyncCall;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.ParkedKeyResync.Outcome;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;

/** The resync of the parked keys of GREEN, as BLUE is served, against a stub of GREEN's extension (R-RSY-3, R-RSY-7, R-RSY-9, D-227). */
class ParkedKeyResyncTest {

    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final Limits THREE = new Limits(300, 16L * 1024 * 1024 + 100_000, true);
    private static final Limits FROM_BEHIND = new Limits(1_000_000, 1_000_000, false, true);
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final List<String> LOG_LINES = new CopyOnWriteArrayList<>();
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(ParkedKeyResync.class.getName());
    private static final Handler LOG_HANDLER = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
                LOG_LINES.add(new SimpleFormatter().formatMessage(record));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    private static Vertx vertx;

    @TempDir
    Path dir;

    private FakeCluster green;
    private InMemoryEventStore store;
    private ReadinessMonitor readiness;
    private ParkedKeyResync resync;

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
        LOG_LINES.clear();
        LOGGER.addHandler(LOG_HANDLER);
        green = new FakeCluster(vertx, GREEN, 0, CaptureState.SLEEPING, true);
        green.start();
        store = new InMemoryEventStore(new InMemorySequencer(), java.time.Clock.systemUTC(), dir, MAPPER);
        readiness = new ReadinessMonitor();
        readiness.update(GREEN, true);
    }

    @AfterEach
    void tearDown() throws Exception {
        LOGGER.removeHandler(LOG_HANDLER);
        if (resync != null) {
            resync.close();
        }
        store.close();
        green.stop();
    }

    private void startResync(String maxRetryTime) {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.clusters.green.url", "http://localhost:" + green.port());
        properties.put("switchyard.delivery.initial-backoff", "10ms");
        properties.put("switchyard.delivery.max-backoff", "20ms");
        properties.put("switchyard.delivery.poll-interval", "10ms");
        properties.put("switchyard.delivery.max-retry-time", maxRetryTime);
        resync = new ParkedKeyResync(vertx, ConfigTest.map(properties), store, readiness, MAPPER);
        resync.start();
    }

    private static void await(String what, Callable<Boolean> condition) {
        Awaitility.await(what).pollInterval(Duration.ofMillis(2)).until(condition);
    }

    /** GREEN spills: five batches from BLUE, of which three fit in memory. */
    private void spillGreen() {
        for (int i = 0; i < 5; i++) {
            store.store(batch(ClusterName.BLUE, "b" + i), 100, THREE, false);
        }
        assertTrue(store.behindSpill(GREEN));
    }

    private void catchUp() {
        await("GREEN's catch-up", () -> {
            for (QueuedBatch claimed : store.claimNext(GREEN, 10)) {
                store.complete(claimed.seqId(), DeliveryOutcome.APPLIED, null);
            }
            return !store.behindSpill(GREEN);
        });
    }

    private void park(String realm, SwitchyardPayload... items) {
        SwitchyardBatch b = itemBatch(GREEN, items);
        store.store(new SwitchyardBatch(b.schemaVersion(), b.batchId(), b.sourceCluster(), b.sourceVersion(), b.keyId(), realm, b.createdAt(), b.userIds(),
                b.sessionIds(), b.singleUseKeys(), b.items(), b.resync(), b.unguarded()), 1, FROM_BEHIND, false);
    }

    private void parkUsers(String realm, int count) {
        for (int i = 0; i < count; i++) {
            park(realm, upsert("u" + i));
        }
    }

    private boolean fileDeleted() throws Exception {
        try (Stream<Path> list = Files.list(dir)) {
            return list.noneMatch(p -> p.getFileName().toString().startsWith("keys-"));
        }
    }

    private static JsonNode json(ResyncCall call) throws Exception {
        return MAPPER.readTree(call.body());
    }

    private static List<String> users(ResyncCall call) throws Exception {
        List<String> users = new ArrayList<>();
        json(call).path("users").forEach(n -> users.add(n.asText()));
        return users;
    }

    private static int userCount(ResyncCall call) {
        try {
            return users(call).size();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> sessions(ResyncCall call) throws Exception {
        List<String> sessions = new ArrayList<>();
        json(call).path("sessions").forEach(n -> sessions.add(n.path("id").asText() + "/" + n.path("userId").asText()));
        return sessions;
    }

    @Test
    void sendsTheKeysPerRealmInOrderWithoutTheSameKeyTwiceAndDeletesTheKeyFileOnceAnswered() throws Exception {
        spillGreen();
        park("r1", upsert("u1"));
        park("r1", upsert("u2"));
        park("r1", upsert("u1"));
        park("r1", sync("s1", "u3", false));
        park("r2", upsert("u4"));
        park("r1", upsert("u5"));
        await("six keys written", () -> store.stats(GREEN).keyBytes() > 0 && store.stats(GREEN).parkedKeys() == 6);
        startResync("5s");
        Thread.sleep(50);
        assertTrue(green.resyncs.isEmpty(), "not while GREEN is behind its spill");
        assertFalse(resync.running(GREEN));

        catchUp();

        await("two requests", () -> green.resyncs.size() == 2);
        ResyncCall first = green.resyncs.get(0);
        ResyncCall second = green.resyncs.get(1);
        assertEquals("r1", first.realm());
        assertEquals(List.of("u1", "u2", "u5"), users(first));
        assertEquals(List.of("s1/u3"), sessions(first));
        assertEquals("Bearer " + ConfigTest.REQUIRED.get("switchyard.secret"), first.authorization());
        assertEquals("r2", second.realm());
        assertEquals(List.of("u4"), users(second));
        assertEquals(List.of(), sessions(second));
        await("the key file deleted", () -> {
            try {
                return fileDeleted() && store.stats(GREEN).parkedKeys() == 0;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        await("the run over", () -> !resync.running(GREEN));
        assertEquals(2, resync.resyncs(GREEN, Outcome.ACCEPTED));
        assertEquals(2, green.resyncs.size(), "no further request");
    }

    @Test
    void sendsOneRequestAtATimeInRequestsOfAtMostAHundredEntries() throws Exception {
        parkSpilling(250);
        CompletableFuture<ResyncAnswer> gate = new CompletableFuture<>();
        green.resyncAnswer = call -> gate;
        startResync("5s");
        catchUp();

        await("the first request", () -> green.resyncs.size() == 1);
        assertTrue(resync.running(GREEN));
        Thread.sleep(50);
        assertEquals(1, green.resyncs.size(), "the next request waits for the answer");
        assertEquals(100, users(green.resyncs.getFirst()).size());

        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(202, ""));
        gate.complete(new ResyncAnswer(202, ""));

        await("three requests", () -> green.resyncs.size() == 3);
        assertEquals(List.of(100, 100, 50), green.resyncs.stream().map(ParkedKeyResyncTest::userCount).toList());
        assertEquals("u100", users(green.resyncs.get(1)).getFirst(), "in the order the keys were parked");
        await("the keys answered", () -> store.stats(GREEN).parkedKeys() == 0);
    }

    /** Parks {@code count} users of GREEN while it is behind its spill. */
    private void parkSpilling(int count) {
        spillGreen();
        parkUsers("r1", count);
        await("the keys written", () -> store.stats(GREEN).parkedKeys() == count && store.stats(GREEN).keyBytes() > 0);
    }

    @Test
    void lowersTheRequestSizeToTheExtensionsMaximumAndSendsTheSameKeysAgain() throws Exception {
        parkSpilling(25);
        green.resyncAnswer = call -> CompletableFuture.completedFuture(userCount(call) > 10
                ? new ResyncAnswer(400, "{\"error\":\"too_many\",\"reason\":\"more than 10\",\"maxEntries\":10}")
                : new ResyncAnswer(202, ""));
        startResync("5s");
        catchUp();

        await("the keys answered", () -> store.stats(GREEN).parkedKeys() == 0);
        List<Integer> sizes = green.resyncs.stream().map(ParkedKeyResyncTest::userCount).toList();
        assertEquals(List.of(25, 10, 10, 5), sizes);
        assertEquals(List.of("u0", "u1", "u2", "u3", "u4", "u5", "u6", "u7", "u8", "u9"), users(green.resyncs.get(1)));
        assertEquals("u10", users(green.resyncs.get(2)).getFirst());
        assertEquals(3, resync.resyncs(GREEN, Outcome.ACCEPTED));
        assertEquals(0, resync.resyncs(GREEN, Outcome.RETRIED), "a too_many is no failure");
    }

    @Test
    void retriesAnErrorAndANetworkFailureAndKeepsTheKeysUntilAccepted() {
        parkSpilling(3);
        List<Integer> statuses = new CopyOnWriteArrayList<>(List.of(503, -1, 500));
        green.resyncAnswer = call -> {
            if (statuses.isEmpty()) {
                return CompletableFuture.completedFuture(new ResyncAnswer(202, ""));
            }
            int status = statuses.removeFirst();
            return status < 0 ? CompletableFuture.failedFuture(new RuntimeException("network")) : CompletableFuture.completedFuture(new ResyncAnswer(status, ""));
        };
        startResync("5s");
        catchUp();

        await("the keys answered", () -> store.stats(GREEN).parkedKeys() == 0);
        assertEquals(4, green.resyncs.size());
        assertEquals(green.resyncs.get(0).body(), green.resyncs.get(3).body(), "the same request");
        assertEquals(3, resync.resyncs(GREEN, Outcome.RETRIED));
        assertEquals(1, resync.resyncs(GREEN, Outcome.ACCEPTED));
        assertEquals(0, resync.resyncs(GREEN, Outcome.FAILED));
    }

    @Test
    void givesUpAfterTheMaximumRetryTimeLogsTheBodyAndDropsTheKeys() throws Exception {
        parkSpilling(2);
        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(500, ""));
        startResync("200ms");
        catchUp();

        await("the keys given up", () -> store.stats(GREEN).parkedKeys() == 0);
        await("the key file deleted", () -> {
            try {
                return fileDeleted();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(1, resync.resyncs(GREEN, Outcome.FAILED));
        assertTrue(resync.resyncs(GREEN, Outcome.RETRIED) >= 2);
        assertEquals(0, resync.resyncs(GREEN, Outcome.ACCEPTED));
        String line = LOG_LINES.stream().filter(l -> l.startsWith("Gave up resyncing")).findFirst().orElseThrow();
        assertTrue(line.contains(green.resyncs.getFirst().body()), line);
        assertTrue(line.contains("r1"), line);
        int requests = green.resyncs.size();
        Thread.sleep(50);
        assertEquals(requests, green.resyncs.size(), "the dropped keys are not sent again");
    }

    @Test
    void retriesARequestForOutboxEntriesAndGivesItUpWithItsBodyAfterTheMaximumRetryTime() throws Exception {
        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(500, ""));
        startResync("200ms");

        // R-DLV-20: tokens and events stay out of a request with the flag
        resync.requestOutbox(GREEN, "r1", new org.keycloak.switchyard.common.ResyncRequest(List.of("u1"), List.of(new org.keycloak.switchyard.common.ResyncRequest.Session("s1", "u1")),
                List.of(new org.keycloak.switchyard.common.ResyncRequest.RevokedToken("t1", 1L))));

        await("given up", () -> resync.resyncs(GREEN, Outcome.FAILED) == 1);
        assertTrue(resync.resyncs(GREEN, Outcome.RETRIED) >= 2);
        JsonNode body = json(green.resyncs.getFirst());
        assertEquals(MAPPER.readTree("{\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u1\"}],\"outbox\":true}"), body);
        assertTrue(LOG_LINES.stream().anyMatch(l -> l.startsWith("Gave up asking cluster GREEN for outbox entries") && l.contains("\"outbox\":true")), LOG_LINES.toString());
    }

    @Test
    void countsTheRetryTimeOnlyWhileTheClusterIsReady() throws Exception {
        parkSpilling(1);
        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(500, ""));
        startResync("300ms");
        catchUp();
        await("a first failure", () -> resync.resyncs(GREEN, Outcome.RETRIED) >= 1);

        readiness.update(GREEN, false);
        CompletableFuture<Void> waited = new CompletableFuture<>();
        vertx.setTimer(1000, id -> waited.complete(null));
        waited.get(5, TimeUnit.SECONDS);
        assertEquals(0, resync.resyncs(GREEN, Outcome.FAILED), "the time while not ready does not count");
        int requests = green.resyncs.size();
        CompletableFuture<Void> more = new CompletableFuture<>();
        vertx.setTimer(100, id -> more.complete(null));
        more.get(5, TimeUnit.SECONDS);
        assertEquals(requests, green.resyncs.size(), "nothing is sent while not ready");

        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(202, ""));
        readiness.update(GREEN, true);

        await("the key answered", () -> store.stats(GREEN).parkedKeys() == 0);
        assertEquals(0, resync.resyncs(GREEN, Outcome.FAILED));
        assertEquals(1, resync.resyncs(GREEN, Outcome.ACCEPTED));
    }

    @Test
    void pausesWhenTheClusterSpillsAgainAndResumesAfterItCaughtUp() throws Exception {
        parkSpilling(250);
        CompletableFuture<ResyncAnswer> gate = new CompletableFuture<>();
        green.resyncAnswer = call -> gate;
        startResync("5s");
        catchUp();
        await("the first request", () -> green.resyncs.size() == 1);

        for (int i = 0; i < 5; i++) {
            store.store(batch(ClusterName.BLUE, "again" + i), 100, THREE, false);
        }
        assertTrue(store.behindSpill(GREEN));
        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(202, ""));
        gate.complete(new ResyncAnswer(202, ""));

        await("the run paused", () -> !resync.running(GREEN));
        assertEquals(1, green.resyncs.size());
        assertEquals(150, store.stats(GREEN).parkedKeys());

        catchUp();

        await("the keys answered", () -> store.stats(GREEN).parkedKeys() == 0);
        assertEquals(3, green.resyncs.size());
        assertEquals("u100", users(green.resyncs.get(1)).getFirst(), "it goes on where it stopped");
    }

    @Test
    void aRunLastsFromTheFirstRequestToTheLastAnswerAndOnlyForItsCluster() {
        parkSpilling(1);
        CompletableFuture<ResyncAnswer> gate = new CompletableFuture<>();
        green.resyncAnswer = call -> gate;
        startResync("5s");
        assertFalse(resync.running(GREEN));
        assertFalse(resync.running(ClusterName.BLUE), "only the cluster whose keys it resyncs");

        catchUp();
        await("the run", () -> resync.running(GREEN));
        assertFalse(resync.running(ClusterName.BLUE));

        gate.complete(new ResyncAnswer(202, ""));
        await("the run over", () -> !resync.running(GREEN));
    }

    @Test
    void keysOfALostKeyFileAreDroppedAndTheirAnswerDoesNotTouchTheNewFile() throws Exception {
        parkSpilling(1100);
        CompletableFuture<ResyncAnswer> gate = new CompletableFuture<>();
        green.resyncAnswer = call -> gate;
        startResync("5s");
        catchUp();
        await("the first request", () -> green.resyncs.size() == 1);
        Path keyFile = dir.resolve("keys-GREEN.dat");
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(keyFile.toFile(), "rw")) {
            long offset = raf.length() - 3;
            raf.seek(offset);
            int b = raf.read();
            raf.seek(offset);
            raf.write(b ^ 0xff);
        }

        // the run's thread waits for the answer, so the test reads the unread record that fails
        assertEquals(List.of(), store.readParkedKeys(GREEN, 200).keys());
        await("the old file lost", () -> store.stats(GREEN).parkedKeys() == 0);
        spillGreen();
        park("r1", upsert("k1"));
        park("r1", upsert("k2"));
        await("the new keys written", () -> store.stats(GREEN).parkedKeys() == 2 && store.stats(GREEN).keyBytes() > 0);
        green.resyncAnswer = call -> CompletableFuture.completedFuture(new ResyncAnswer(202, ""));
        gate.complete(new ResyncAnswer(202, ""));

        await("the run paused", () -> !resync.running(GREEN));
        assertEquals(2, store.stats(GREEN).parkedKeys(), "the answer for the lost file does not count against the new one");
        catchUp();

        await("the new keys answered", () -> store.stats(GREEN).parkedKeys() == 0 && green.resyncs.size() == 2);
        assertEquals(List.of("k1", "k2"), users(green.resyncs.get(1)));
        assertEquals(2, resync.resyncs(GREEN, Outcome.ACCEPTED));
    }
}
