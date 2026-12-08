// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Limits;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Rejection;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore.Stored;

/** The queue's spill in the store, with a memory size of a few batches of 100 bytes (R-PRX-68 … R-PRX-70, R-PRX-78, R-PRX-79, R-PRX-86, R-DLV-10, R-TST-7). */
class SpillTest {

    /** The room the admission keeps for a read-back while a target may spill (D-273). */
    private static final long HEADROOM = 16L * 1024 * 1024;
    private static final ClusterName TARGET = ClusterName.GREEN;
    private static final Limits THREE = new Limits(300, HEADROOM + 100_000, true);

    @TempDir
    Path dir;

    private InMemoryEventStore store;
    /** The spill threads of other stores in this JVM, such as the application's of a Quarkus test, which no test here starts or stops. */
    private java.util.Set<Thread> foreign;

    @BeforeEach
    void open() {
        foreign = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("switchyard-spill-")).collect(java.util.stream.Collectors.toSet());
        store = new InMemoryEventStore(new InMemorySequencer(), java.time.Clock.systemUTC(), dir, new ObjectMapper().findAndRegisterModules());
    }

    @AfterEach
    void close() {
        store.close();
    }

    private Stored put(String user, Limits limits) {
        return store.store(batch(ClusterName.BLUE, user), 100, limits, false);
    }

    private long putOk(String user, Limits limits) {
        return put(user, limits).seqIdOrThrow();
    }

    private TargetStats stats() {
        return store.stats(TARGET);
    }

    private static void await(String what, Callable<Boolean> condition) {
        Awaitility.await(what).pollInterval(Duration.ofMillis(2)).until(condition);
    }

    private void complete(long seqId) {
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
    }

    /** Claims and completes the target's batches until at least {@code expected} are delivered, and returns them in order. */
    private List<QueuedBatch> deliver(ClusterName target, int expected) {
        List<QueuedBatch> delivered = new ArrayList<>();
        Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(1)).untilAsserted(() -> {
            for (QueuedBatch claimed : store.claimNext(target, 10)) {
                delivered.add(claimed);
                complete(claimed.seqId());
            }
            assertTrue(delivered.size() >= expected, () -> "delivered " + delivered.stream().map(QueuedBatch::seqId).toList());
        });
        return delivered;
    }

    private long deliverOne() {
        AtomicReference<Long> seqId = new AtomicReference<>();
        Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(1)).until(() -> {
            List<QueuedBatch> claimed = store.claimNext(TARGET, 1);
            claimed.forEach(batch -> seqId.set(batch.seqId()));
            return !claimed.isEmpty();
        });
        complete(seqId.get());
        return seqId.get();
    }

    private List<String> files() throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private boolean threadRuns(String name) {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals(name) && t.isAlive() && !foreign.contains(t));
    }

    @Test
    void deliversInSeqIdOrderAcrossMemorySpillAndBackAndSwitchesBackToMemory() throws Exception {
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            stored.add(putOk("u" + i, THREE));
        }

        TargetStats spilled = stats();
        assertEquals(300, spilled.memoryBytes());
        assertEquals(700, spilled.spilledBytes());
        assertEquals(7, spilled.spilledBatches());
        assertEquals(10, spilled.pending(), "a spilled batch is queued");
        assertEquals(1000 + 7 * SpillCipher.OVERHEAD, spilled.openBytes(), "a spilled batch counts with the bytes its record adds");
        assertEquals(stored.getFirst(), spilled.oldestPendingSeqId().getAsLong());

        List<Long> delivered = deliver(TARGET, 10).stream().map(QueuedBatch::seqId).toList();

        assertEquals(stored, delivered);
        assertEquals(0, stats().spilledBatches());
        // the reader deletes a segment when it next looks past its end, on its own thread
        await("the segments are deleted once read back", () -> files().isEmpty());
        putOk("after", THREE);
        assertEquals(100, stats().memoryBytes(), "the target queues in memory again");
        assertEquals(0, stats().spilledBatches());
    }

    // R-TST-15
    @Test
    void eachBatchOfAUserIsDeliveredOnceAndInOrderThroughTheReadBack() {
        String[] users = {"ua", "ub", "uc", "ud"};
        Map<Long, String> userOf = new HashMap<>();
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            String user = users[(i * 3 + i / 4) % users.length];
            long seqId = putOk(user, THREE);
            userOf.put(seqId, user);
            stored.add(seqId);
        }
        assertEquals(13, stats().spilledBatches());

        List<Long> delivered = new ArrayList<>();
        Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(1)).untilAsserted(() -> {
            List<QueuedBatch> round = store.claimNext(TARGET, 16);
            List<String> inRound = round.stream().map(q -> userOf.get(q.seqId())).toList();
            assertEquals(inRound.stream().distinct().toList(), inRound, "a user's next batch waits until the one before it is applied");
            round.forEach(q -> {
                delivered.add(q.seqId());
                complete(q.seqId());
            });
            assertTrue(delivered.size() >= 16, () -> "delivered " + delivered);
        });

        assertEquals(16, delivered.size(), "no batch is delivered twice");
        assertEquals(stored, delivered.stream().sorted().toList(), "every stored batch is delivered");
        for (String user : users) {
            List<Long> expected = stored.stream().filter(id -> userOf.get(id).equals(user)).toList();
            assertEquals(expected, delivered.stream().filter(id -> userOf.get(id).equals(user)).toList(), "the order of " + user);
        }
    }

    // R-TRC-7
    @Test
    void aBatchReadBackKeepsTheTraceContextOfItsIngest() {
        SpanContext ingest = SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", TraceFlags.getSampled(),
                TraceState.builder().put("vendor", "value").build());
        for (int i = 0; i < 3; i++) {
            putOk("u" + i, THREE);
        }
        long traced = store.store(batch(ClusterName.BLUE, "traced"), 100, THREE, false, Context.root().with(Span.wrap(ingest))).seqIdOrThrow();
        long untraced = putOk("untraced", THREE);
        assertEquals(2, stats().spilledBatches());

        Map<Long, Context> contexts = new HashMap<>();
        deliver(TARGET, 5).forEach(claimed -> contexts.put(claimed.seqId(), claimed.context()));

        SpanContext readBack = Span.fromContext(contexts.get(traced)).getSpanContext();
        assertEquals(ingest.getTraceId(), readBack.getTraceId());
        assertEquals(ingest.getSpanId(), readBack.getSpanId());
        assertEquals(ingest.getTraceFlags(), readBack.getTraceFlags());
        assertEquals("value", readBack.getTraceState().get("vendor"));
        assertFalse(Span.fromContext(contexts.get(untraced)).getSpanContext().isValid(), "a batch spilled without a trace is read back without one");
    }

    @Test
    void readsBackOnlyOnceMemoryIsBelowHalfAndThenUpToTheMemorySize() {
        Limits four = new Limits(400, HEADROOM + 100_000, true);
        for (int i = 0; i < 8; i++) {
            putOk("u" + i, four);
        }
        await("the writes", () -> bytesOnDisk() > 4 * 100);

        complete(store.claimNext(TARGET, 1).getFirst().seqId());
        complete(store.claimNext(TARGET, 1).getFirst().seqId());
        Awaitility.await("half of the memory size is not below half").during(Duration.ofMillis(150))
                .until(() -> stats().memoryBytes() == 200 && stats().spilledBatches() == 4);

        complete(store.claimNext(TARGET, 1).getFirst().seqId());
        await("the refill up to the memory size", () -> stats().memoryBytes() == 400);
        assertEquals(1, stats().spilledBatches());
        assertEquals(100, stats().spilledBytes());
    }

    // R-PRX-105, D-273: the admission keeps room for a read-back, so memory and files stay within the maximum while the spill is read back
    @Test
    void aFullSpillIsReadBackWithoutTheCountedBytesPassingTheMaximum() throws Exception {
        int size = 1_000_000;
        long max = HEADROOM + 6L * size;
        Limits limits = new Limits(2L * size, max, true);
        int accepted = 0;
        while (store.store(batch(ClusterName.BLUE, "u" + accepted + "x".repeat(size - 10)), size, limits, false).accepted()) {
            accepted++;
        }
        int total = accepted;
        assertTrue(total > 3, "the spill holds batches beyond memory");
        await("the writes", () -> stats().unreadBytes() >= (total - 2L) * size);
        assertTrue(stats().openBytes() + HEADROOM <= max, "the admission keeps room for one batch of the read-back");

        long highest = stats().openBytes();
        int delivered = 0;
        while (delivered < total) {
            for (QueuedBatch claimed : store.claimNext(TARGET, 2)) {
                complete(claimed.seqId());
                delivered++;
            }
            // the reader refills in the background, and a refill counts the batches twice until their segment is deleted
            Thread.sleep(50);
            highest = Math.max(highest, stats().openBytes());
        }
        assertTrue(highest <= max, "the counted bytes reached " + highest + " of " + max);
    }

    // R-PRX-105: a refill can take more memory than the batches delivered freed, so the reader loads a record only while it fits within the maximum
    @Test
    void theReaderLoadsNoSpilledRecordThatWouldTakeTheQueuePastTheMaximum() throws Exception {
        long mib = 1024 * 1024;
        long first = 15 * mib;
        long large = 16 * mib;
        long max = first + 2 * large + 2 * SpillCipher.OVERHEAD + HEADROOM + 4096;
        Limits limits = new Limits(30 * mib, max, true);
        assertTrue(store.store(batch(ClusterName.BLUE, "a" + "x".repeat((int) first - 300)), first, limits, false).accepted());
        assertTrue(store.store(batch(ClusterName.BLUE, "b" + "x".repeat((int) large - 300)), large, limits, false).accepted());
        assertTrue(store.store(batch(ClusterName.BLUE, "c" + "x".repeat((int) large - 300)), large, limits, false).accepted());
        await("the writes", () -> stats().unreadBytes() >= 2 * (large - 300));
        assertEquals(2, stats().spilledBatches());

        complete(store.claimNext(TARGET, 1).getFirst().seqId());
        long highest = 0;
        for (int i = 0; i < 20; i++) {
            Thread.sleep(25);
            highest = Math.max(highest, stats().openBytes());
        }
        assertTrue(highest <= max, "the counted bytes reached " + highest + " of " + max);
        deliver(TARGET, 2);
        assertEquals(0, stats().spilledBatches());
    }

    private long bytesOnDisk() throws IOException {
        long sum = 0;
        for (String file : files()) {
            sum += Files.size(dir.resolve(file));
        }
        return sum;
    }

    @Test
    void aKeyClaimedInMemoryHoldsASpilledBatchOfTheSameKeyOnceItIsReadBack() {
        long a1 = putOk("a", THREE);
        long f1 = putOk("f1", THREE);
        long f2 = putOk("f2", THREE);
        long a2 = putOk("a", THREE);
        long f3 = putOk("f3", THREE);
        assertEquals(List.of(a1, f1, f2), store.claimNext(TARGET, 10).stream().map(QueuedBatch::seqId).toList());

        complete(f1);
        complete(f2);
        await("the read back", () -> stats().spilledBatches() == 0);

        assertEquals(List.of(f3), store.claimNext(TARGET, 10).stream().map(QueuedBatch::seqId).toList(), "a2 waits for a1");
        assertTrue(store.blocking(TARGET, java.util.Set.of("u:a")).isPresent());
        complete(a1);
        assertEquals(List.of(a2), store.claimNext(TARGET, 10).stream().map(QueuedBatch::seqId).toList());
    }

    @Test
    void theLimitInForceDependsOnWhetherTheTargetMaySpill() {
        Limits noSpill = new Limits(300, 500, false);
        for (int i = 0; i < 3; i++) {
            putOk("u" + i, noSpill);
        }
        Stored full = put("x", noSpill);
        assertEquals(Rejection.QUEUE_FULL, full.rejection(), "the memory size bounds a target that may not spill, the maximum is ignored");
        assertEquals(1, stats().rejected());
        assertEquals(0, stats().spilledBatches());
        assertTrue(store.store(batch(ClusterName.GREEN, "y"), 100, noSpill, false).accepted(), "each target has its own limit");

        Limits spill = new Limits(300, HEADROOM + 700 + 4 * SpillCipher.OVERHEAD, true);
        putOk("s1", spill);
        assertEquals(1, stats().spilledBatches(), "the memory is full, so the batch spills");
        // the call that says the target may not spill is bounded by the memory size, over all queued bytes
        assertEquals(Rejection.QUEUE_FULL, put("s2", noSpill).rejection());
        assertEquals(2, stats().rejected());
        putOk("s3", spill);
        putOk("s4", spill);
        assertEquals(3, stats().spilledBatches());
        assertEquals(600 + 3 * SpillCipher.OVERHEAD, stats().openBytes());
        putOk("s5", spill);
        assertEquals(Rejection.QUEUE_FULL, put("s6", spill).rejection(), "memory and spill together would pass the maximum");
        assertEquals(3, stats().rejected());
    }

    @Test
    void answersAtTheHandOffWithoutWaitingForTheWriteAndRejectsBeyondTheBound() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        store.channelWrite = (channel, buffer, position) -> {
            entered.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return channel.write(buffer, position);
        };
        store.maxHandoffs = 3;

        for (int i = 0; i < 3; i++) {
            putOk("m" + i, THREE);
        }
        long first = putOk("h1", THREE);
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        long second = putOk("h2", THREE);
        long third = putOk("h3", THREE);
        assertTrue(first < second && second < third);
        assertEquals(3, stats().spilledBatches(), "the batch is queued while its write is blocked");

        Stored behind = put("h4", THREE);
        assertEquals(Rejection.WRITER_BEHIND, behind.rejection());
        assertEquals(1, stats().rejected());
        assertEquals(300, stats().spilledBytes());
        assertTrue(store.store(batch(ClusterName.GREEN, "other"), 100, THREE, false).accepted(), "the bound is per target");

        gate.countDown();
        await("the hand-offs written", () -> put("h5", THREE).accepted());
    }

    // R-DLV-10: admission reserves the ingested size, but the writer bounds the files by what it writes
    @Test
    void theWriterWritesNoRecordThatWouldPassTheMaximumEvenWhenAdmissionReservedLess() throws Exception {
        List<FailedBatch> reported = new CopyOnWriteArrayList<>();
        store.onWriteFailed((target, failed) -> reported.add(failed));
        Limits limits = new Limits(0, HEADROOM + 100, true);
        long seqId = store.store(batch(ClusterName.BLUE, "u".repeat((int) HEADROOM + 200)), 1, limits, false).seqIdOrThrow();

        await("the failure", () -> !reported.isEmpty());
        assertEquals(seqId, reported.getFirst().seqId());
        assertTrue(reported.getFirst().reason().contains("switchyard.queue.max-size"), reported.getFirst().reason());
        long onDisk = 0;
        try (Stream<Path> list = Files.list(dir)) {
            for (Path file : list.toList()) {
                onDisk += Files.size(file);
            }
        }
        assertEquals(0, onDisk);
    }

    // R-STA-25
    @Test
    void theBatchesWhoseWriteFailedAreKeptInTheBoundedListOfFailedBatches() throws Exception {
        List<FailedBatch> reported = new CopyOnWriteArrayList<>();
        store.onWriteFailed((target, failed) -> reported.add(failed));
        store.channelWrite = (channel, buffer, position) -> {
            throw new IOException("No space left on device");
        };
        Limits limits = new Limits(0, HEADROOM + 100_000, true);
        var small = batch(ClusterName.BLUE, "u");
        for (int i = 0; i < 105; i++) {
            int expected = i + 1;
            store.store(small, 1, limits, false).seqIdOrThrow();
            await("the failure " + expected, () -> reported.size() == expected);
        }

        TargetStats stats = stats();
        assertEquals(105, stats.failed());
        assertEquals(5, stats.failedOmitted());
        assertEquals(reported.subList(5, 105).stream().map(FailedBatch::seqId).toList(), store.failed(ClusterName.GREEN).stream().map(FailedBatch::seqId).toList());
    }

    @Test
    void aFailedWriteIsCountedAsFailedFreesItsAccountingAndReportsTheResyncBody() {
        AtomicInteger writes = new AtomicInteger();
        CountDownLatch fail = new CountDownLatch(1);
        store.channelWrite = (channel, buffer, position) -> {
            if (writes.incrementAndGet() == 1) {
                try {
                    fail.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                throw new IOException("No space left on device");
            }
            return channel.write(buffer, position);
        };
        List<FailedBatch> reported = new CopyOnWriteArrayList<>();
        store.onWriteFailed((target, failed) -> reported.add(failed));
        // the real records are larger than their nominal 100 bytes, so the writes get room, and admission is checked against a tight maximum
        Limits limits = new Limits(300, HEADROOM + 100_000, true);
        Limits tight = new Limits(300, HEADROOM + 500 + 2 * SpillCipher.OVERHEAD, true);
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            stored.add(putOk("u" + i, limits));
        }
        assertEquals(Rejection.QUEUE_FULL, put("full", tight).rejection());
        fail.countDown();

        await("the failure", () -> !reported.isEmpty());

        FailedBatch failed = reported.getFirst();
        assertEquals(stored.get(3), failed.seqId());
        assertTrue(failed.reason().contains("No space left on device"), failed.reason());
        assertNotNull(failed.resync());
        assertEquals("realm", failed.realm());
        TargetStats stats = stats();
        assertEquals(1, stats.failed());
        assertEquals(1, stats.spilledBatches());
        assertEquals(100, stats.spilledBytes());
        assertEquals(400 + SpillCipher.OVERHEAD, stats.openBytes());
        assertTrue(stats.lastError().contains("No space left on device"));
        assertEquals(List.of(failed), store.failed(TARGET));
        assertTrue(put("fits", limits).accepted(), "the accounting of the failed batch is free");

        List<Long> delivered = deliver(TARGET, 5).stream().map(QueuedBatch::seqId).toList();
        assertEquals(List.of(stored.get(0), stored.get(1), stored.get(2), stored.get(4)), delivered.subList(0, 4), "the rest keeps its order");
    }

    @Test
    void anUnreadableRecordLosesTheUnreadBatchesDeletesTheFilesAndTheTargetSpillsAgain() throws Exception {
        long writtenFirst = putOk("u0", THREE);
        for (int i = 1; i < 6; i++) {
            putOk("u" + i, THREE);
        }
        Path segment = dir.resolve("spill-GREEN-0.seg");
        await("the records written", () -> files().contains(segment.getFileName().toString()) && Files.size(segment) > 3 * 100);
        try (RandomAccessFile file = new RandomAccessFile(segment.toFile(), "rw")) {
            file.seek(SpillCipher.HEADER_BYTES + SpillCipher.NONCE_BYTES + 3);
            int b = file.read();
            file.seek(SpillCipher.HEADER_BYTES + SpillCipher.NONCE_BYTES + 3);
            file.write(b ^ 0xff);
        }

        List<QueuedBatch> inMemory = store.claimNext(TARGET, 10);
        assertEquals(3, inMemory.size());
        assertEquals(writtenFirst, inMemory.getFirst().seqId());
        inMemory.forEach(q -> complete(q.seqId()));

        await("the loss", () -> stats().lostBatches() == 3);
        assertEquals(0, stats().spilledBatches());
        assertEquals(0, stats().spilledBytes());
        await("the files deleted", () -> files().isEmpty());
        long again = putOk("u9", new Limits(100, HEADROOM + 100_000, true));
        long spilledAgain = putOk("u10", new Limits(100, HEADROOM + 100_000, true));
        assertEquals(List.of(again), store.claimNext(TARGET, 10).stream().map(QueuedBatch::seqId).toList());
        complete(again);
        await("the next episode reads back", () -> store.claimNext(TARGET, 10).stream().anyMatch(q -> q.seqId() == spilledAgain));
    }

    /** Spills five of six batches' worth, corrupts the first record and delivers the batches in memory, so the reader loses the spill. */
    private void loseTheSpill() throws Exception {
        for (int i = 0; i < 6; i++) {
            putOk("u" + i, THREE);
        }
        Path segment = dir.resolve("spill-GREEN-0.seg");
        await("the records written", () -> files().contains(segment.getFileName().toString()) && Files.size(segment) > 3 * 100);
        try (RandomAccessFile file = new RandomAccessFile(segment.toFile(), "rw")) {
            file.seek(SpillCipher.HEADER_BYTES + SpillCipher.NONCE_BYTES + 3);
            int b = file.read();
            file.seek(SpillCipher.HEADER_BYTES + SpillCipher.NONCE_BYTES + 3);
            file.write(b ^ 0xff);
        }
        store.claimNext(TARGET, 10).forEach(q -> complete(q.seqId()));
        await("the loss", () -> stats().lostBatches() == 3);
    }

    // R-PRX-80
    @Test
    void aLostSpillKeepsTheClusterBehindItAndNeedingAnewCloneUntilASleepClearsIt() throws Exception {
        loseTheSpill();

        TargetStats lost = stats();
        assertTrue(lost.spillLost());
        assertTrue(lost.behindSpill(), "whatever the queue holds");
        assertFalse(lost.spilling());
        assertEquals(0, lost.spilledBatches());

        store.clearLostSpill(TARGET);

        assertFalse(stats().spillLost());
        assertFalse(stats().behindSpill());
        assertEquals(3, stats().lostBatches(), "the count stays");
    }

    // R-PRX-37, R-PRX-80
    @Test
    void aPurgeRemovesTheSpilledBatchesAndDeletesTheFiles() {
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            stored.add(putOk("u" + i, THREE));
        }
        await("the writes", () -> files().size() == 1);
        long inFlight = store.claimNext(TARGET, 1).getFirst().seqId();
        assertTrue(stats().spilling());
        await("the segment bytes", () -> stats().diskBytes() > 0);

        var purged = store.purge(TARGET);

        assertEquals(7, purged.count(), "two in memory and five spilled");
        assertEquals(stored.get(1), purged.fromSeqId());
        assertEquals(stored.getLast(), purged.toSeqId());
        TargetStats after = stats();
        assertEquals(0, after.spilledBatches());
        assertEquals(0, after.spilledBytes());
        assertFalse(after.spilling());
        assertEquals(0, after.diskBytes());
        assertEquals(100, after.memoryBytes(), "the batch in flight stays");
        assertEquals(1, after.pending() + after.inFlight());
        await("the files deleted by the writer", () -> files().isEmpty());
        complete(inFlight);
        assertFalse(stats().behindSpill());
        long next = putOk("after", THREE);
        assertEquals(List.of(next), store.claimNext(TARGET, 10).stream().map(QueuedBatch::seqId).toList());
        assertEquals(0, stats().spilledBatches());
    }

    // R-PRX-80, R-PRX-37
    @Test
    void aPurgeClearsALostSpill() throws Exception {
        loseTheSpill();
        assertTrue(stats().spillLost());

        var purged = store.purge(TARGET);

        assertEquals(0, purged.count());
        assertFalse(stats().spillLost());
        assertFalse(stats().behindSpill());
    }

    /** A clock that stands where a test sets it, so the time of acceptance of each batch is known. */
    private static final class SetClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    // R-PRX-106: the counts, the oldest batch and its age come from the summary and stay exact while the target spills and reads back
    @Test
    void theSummaryKeepsTheStatsAndThePurgeExactWhileSpillingAndReadingBack() {
        store.close();
        SetClock clock = new SetClock();
        Instant base = clock.now.get();
        store = new InMemoryEventStore(new InMemorySequencer(), clock, dir, new ObjectMapper().findAndRegisterModules());
        List<Long> undelivered = new ArrayList<>();
        List<Instant> accepted = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            clock.now.set(base.plusSeconds(i));
            undelivered.add(putOk("u" + i, THREE));
            accepted.add(base.plusSeconds(i));
        }
        for (int round = 0; round < 12; round++) {
            TargetStats stats = stats();
            assertEquals(undelivered.size(), stats.pending());
            assertEquals(undelivered.getFirst(), stats.oldestPendingSeqId().getAsLong());
            assertEquals(accepted.getFirst(), stats.oldestPendingAcceptedAt().orElseThrow());
            if (round == 5) {
                for (int i = 12; i < 15; i++) {
                    clock.now.set(base.plusSeconds(i));
                    undelivered.add(putOk("u" + i, THREE));
                    accepted.add(base.plusSeconds(i));
                }
            }
            long delivered = deliverOne();
            assertEquals(undelivered.removeFirst(), delivered);
            accepted.removeFirst();
        }
        await("the spill is read back", () -> stats().spilledBatches() == 0 || undelivered.size() == stats().pending());

        var purged = store.purge(TARGET);

        assertEquals(undelivered.size(), purged.count());
        assertEquals(undelivered.isEmpty() ? null : undelivered.getFirst(), purged.fromSeqId());
        assertEquals(undelivered.isEmpty() ? null : undelivered.getLast(), purged.toSeqId());
    }

    // R-PRX-106: the purge's count and range cover the spilled batches that are written, unread and waiting for the writer
    @Test
    void thePurgeAndTheReportCoverTheBatchesInTheSpillAtAnyStage() {
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            stored.add(putOk("u" + i, THREE));
        }
        deliverOne();
        deliverOne();
        await("the reader refills", () -> stats().memoryBytes() >= 200);
        var report = store.discardReport(TARGET).orElseThrow();
        long spilledNow = stats().spilledBatches();
        assertEquals(spilledNow, report.spilled());
        assertEquals(stats().pending() + stats().inFlight() - spilledNow, report.inMemory());
        assertEquals(stored.getLast(), report.toSeqId());
        assertEquals(stored.get(2), report.fromSeqId());
        assertNotNull(report.oldestQueuedAt());

        var purged = store.purge(TARGET);

        assertEquals(7, purged.count());
        assertEquals(stored.get(2), purged.fromSeqId());
        assertEquals(stored.getLast(), purged.toSeqId());
    }

    // D-279: a record written between the reader's peek and its lock becomes the first record that is not read back
    @Test
    void aRecordWrittenAfterThePeekBecomesTheFirstUnreadRecord() throws Exception {
        CountDownLatch[] reached = {new CountDownLatch(1), new CountDownLatch(1)};
        CountDownLatch[] release = {new CountDownLatch(1), new CountDownLatch(1)};
        AtomicInteger peeks = new AtomicInteger();
        store.afterPeek = () -> {
            int n = peeks.incrementAndGet();
            if (n <= 2) {
                reached[n - 1].countDown();
                try {
                    release[n - 1].await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            stored.add(putOk("u" + i, THREE));
        }
        await("the fourth batch is written", () -> store.unreadRecords(TARGET) == 1);
        deliverOne();
        deliverOne();
        assertTrue(reached[0].await(10, TimeUnit.SECONDS), "the reader read the fourth batch and peeked: there is no record after it");
        assertEquals(1, store.discardReport(TARGET).orElseThrow().spilled());
        assertEquals(stored.get(3), store.discardReport(TARGET).orElseThrow().toSeqId());

        long fifth = putOk("u4", THREE);
        await("the fifth batch is written while the reader is between its peek and its lock", () -> store.unreadRecords(TARGET) == 2);
        release[0].countDown();

        assertTrue(reached[1].await(10, TimeUnit.SECONDS), "the reader read the fifth batch");
        var report = store.discardReport(TARGET).orElseThrow();
        assertEquals(1, report.spilled());
        assertEquals(fifth, report.toSeqId(), "the only unread record is the one written after the peek");
        release[1].countDown();

        await("the fifth batch is read back", () -> stats().spilledBatches() == 0);
        assertFalse(stats().spillLost());
        assertEquals(List.of(stored.get(2), stored.get(3), fifth), deliver(TARGET, 3).stream().map(QueuedBatch::seqId).toList());
    }

    // R-DLV-9
    @Test
    void theDiscardReportCountsTheBatchesInMemoryInDeliveryAndSpilledWithoutReadingTheFiles() {
        assertTrue(store.discardReport(TARGET).isEmpty());
        List<Long> stored = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            stored.add(putOk("u" + i, THREE));
        }
        store.claim(TARGET, stored.getFirst());

        var report = store.discardReport(TARGET).orElseThrow();

        assertEquals(3, report.inMemory());
        assertEquals(1, report.inDelivery());
        assertEquals(2, report.spilled());
        assertEquals(500, report.bytes());
        assertEquals(stored.getFirst(), report.fromSeqId());
        assertEquals(stored.get(4), report.toSeqId());
        assertNotNull(report.oldestQueuedAt());
        assertEquals(0, report.parkedKeys());
        assertTrue(store.discardReport(ClusterName.BLUE).isEmpty());
    }

    @Test
    void theThreadsStartAtTheFirstSpillAndStopWhenTheStoreCloses() throws Exception {
        assertFalse(threadRuns("switchyard-spill-writer-GREEN"));
        for (int i = 0; i < 4; i++) {
            putOk("u" + i, THREE);
        }
        assertTrue(threadRuns("switchyard-spill-writer-GREEN"));
        assertTrue(threadRuns("switchyard-spill-reader-GREEN"));
        assertFalse(threadRuns("switchyard-spill-writer-BLUE"), "only the target that spills has threads");

        store.close();

        assertFalse(threadRuns("switchyard-spill-writer-GREEN"));
        assertFalse(threadRuns("switchyard-spill-reader-GREEN"));
        assertEquals(List.of(), files());
    }

    @Test
    void anEchoBehindASpillingOriginGoesThroughTheSpillAndNeverPassesAnOlderBatchOfItsKey() {
        CountDownLatch gate = new CountDownLatch(1);
        store.channelWrite = (channel, buffer, position) -> {
            try {
                gate.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return channel.write(buffer, position);
        };
        Limits two = new Limits(200, HEADROOM + 100_000, true);
        List<Long> expected = new ArrayList<>();
        for (String user : List.of("a", "b", "u")) {
            expected.add(store.store(batch(ClusterName.GREEN, user), 100, two, false).seqIdOrThrow());
        }
        TargetStats origin = store.stats(ClusterName.BLUE);
        assertEquals(1, origin.spilledBatches());

        long original = store.store(InMemoryEventStoreTest.itemBatch(ClusterName.BLUE, new SessionLogout("s1", "u")), 100, THREE, true).seqIdOrThrow();
        TargetStats afterEcho = store.stats(ClusterName.BLUE);
        assertEquals(2, afterEcho.spilledBatches(), "the echo waits behind the spilled batch");
        assertEquals(100, afterEcho.spilledBytes(), "an echo has no size, in memory or in the spill");
        assertEquals(1, afterEcho.echoedLogouts());
        assertEquals(List.of(expected.get(0), expected.get(1)), store.claimNext(ClusterName.BLUE, 10).stream().map(QueuedBatch::seqId).toList());

        gate.countDown();
        List<Long> delivered = new ArrayList<>(List.of(expected.get(0), expected.get(1)));
        store.complete(expected.get(0), DeliveryOutcome.APPLIED, null);
        store.complete(expected.get(1), DeliveryOutcome.APPLIED, null);
        deliver(ClusterName.BLUE, 2).forEach(claimed -> delivered.add(claimed.seqId()));
        assertEquals(expected.get(2), delivered.get(2));
        assertTrue(delivered.get(3) > original, "the echo comes after the batch of its key");
    }

    @Test
    void aNewEpisodeNumbersItsSegmentsAfterTheLastOneSoItNeverMeetsFilesNotYetDeleted() throws Exception {
        for (int i = 0; i < 4; i++) {
            putOk("u" + i, THREE);
        }
        await("the first episode is read back", () -> {
            for (QueuedBatch claimed : store.claimNext(TARGET, 10)) {
                complete(claimed.seqId());
            }
            return stats().pending() == 0 && stats().spilledBatches() == 0;
        });
        await("its files are deleted", () -> files().isEmpty());
        for (int i = 0; i < 4; i++) {
            putOk("v" + i, THREE);
        }
        await("the second episode writes", () -> !files().isEmpty());
        assertFalse(files().contains("spill-GREEN-0.seg"), files().toString());
    }

    @Test
    void aWriteBlockedPastTheShutdownStillCleansItsFilesWhenItReturns() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        store.channelWrite = (channel, buffer, position) -> {
            entered.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return channel.write(buffer, position);
        };
        for (int i = 0; i < 4; i++) {
            putOk("u" + i, THREE);
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        long start = System.nanoTime();
        store.close();
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(8), "the shutdown does not wait for the write");
        assertTrue(threadRuns("switchyard-spill-writer-GREEN"));

        gate.countDown();
        await("the writer stops", () -> !threadRuns("switchyard-spill-writer-GREEN"));
        await("its files are deleted", () -> files().isEmpty());
    }
}
