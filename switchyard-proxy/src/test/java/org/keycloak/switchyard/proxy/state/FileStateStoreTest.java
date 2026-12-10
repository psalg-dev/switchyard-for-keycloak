// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;

class FileStateStoreTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("switchyard-state.json");
    }

    private static List<Path> tempFiles(Path directory) {
        try (var files = Files.list(directory)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".tmp")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // R-PRX-51
    @Test
    void twoInstancesOnOneDirectoryNeitherOverwriteNorDeleteTheirTemporaryFiles() throws IOException {
        Path other = Files.writeString(dir.resolve("switchyard-state.json." + UUID.randomUUID() + ".tmp"), "in use by another instance");
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        var second = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertEquals("in use by another instance", Files.readString(other), "the startup probe leaves a foreign temporary file alone");
        assertTrue(first.compareAndSet(Mode.BLUE, Mode.GREEN, "first"));
        assertEquals("in use by another instance", Files.readString(other));
        assertTrue(second.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "second"));
        assertEquals("in use by another instance", Files.readString(other));
        assertEquals(List.of(other), tempFiles(dir));
        assertEquals(Mode.DRAINING_TO_GREEN, FileStateStore.open(dir, Mode.BLUE, CLOCK).current().mode(), "the last rename wins");
    }

    // R-PRX-52
    @Test
    void warnsAtStartWhenTheStateFileSaysAClusterRecords() throws IOException {
        var lines = new ArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(FileStateStore.class.getName());
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getLevel() + " " + new SimpleFormatter().formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            FileStateStore.open(dir, Mode.BLUE, CLOCK);
            assertTrue(lines.isEmpty(), lines.toString());
            Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"BLUE\",\"capture\":\"SLEEPING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
            FileStateStore.open(dir, Mode.BLUE, CLOCK);
            assertTrue(lines.isEmpty(), lines.toString());
            Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"BLUE\",\"capture\":\"RECORDING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
            FileStateStore.open(dir, Mode.BLUE, CLOCK);
        } finally {
            logger.removeHandler(handler);
        }
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("WARN ") && lines.get(0).contains("expected only after a restart of the single proxy instance"), lines.get(0));
    }

    private JsonNode fileJson() throws IOException {
        return new ObjectMapper().readTree(file().toFile());
    }

    // R-STA-21
    @Test
    void recordsTheRulesHashOnlyWhenItDiffersFromTheLastOneAndRecordingHoldsIt() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(store.recordRules("aaa", "start"));
        assertFalse(store.recordRules("aaa", "10.0.0.1"));
        store.setCapture(CaptureState.RECORDING, "capture", "10.0.0.1", "bbb");
        assertFalse(store.recordRules("bbb", "10.0.0.1"), "the entry that starts recording holds the hash");
        assertTrue(store.recordRules("aaa", "10.0.0.1"));
        store.setCapture(CaptureState.SLEEPING, "capture", "10.0.0.1", "ccc");

        var entries = FileStateStore.open(dir, Mode.BLUE, CLOCK).current().timeline().entries();
        assertEquals(List.of(Timeline.Kind.RULES, Timeline.Kind.CAPTURE, Timeline.Kind.RULES, Timeline.Kind.CAPTURE),
                entries.stream().map(Timeline.Entry::kind).toList());
        assertEquals(java.util.Arrays.asList("aaa", "bbb", "aaa", null), entries.stream().map(Timeline.Entry::rulesHash).toList());
        assertEquals("start", entries.get(0).by());
    }

    // R-STA-22, D-199
    @Test
    void recordsStartAndStopWhileRecordingAndKeepsRunningInTheFile() throws IOException {
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(first.lastStopGraceful(), "a first start does not claim a crash");
        first.recordStart("1.2.3", null);
        assertTrue(fileJson().path("running").asBoolean());
        first.recordStop(Map.of(ClusterName.BLUE, new Timeline.Counters(1, 2, 3, 4)));
        assertFalse(fileJson().path("running").asBoolean());
        assertTrue(first.current().timeline().entries().isEmpty(), "nothing is recorded while Switchyard sleeps");

        first.setCapture(CaptureState.RECORDING, "capture", "10.0.0.1", "h1");
        first.recordStart("1.2.3", "h1");
        first.recordStop(Map.of(ClusterName.BLUE, new Timeline.Counters(1, 2, 3, 4), ClusterName.GREEN, new Timeline.Counters(5, 6, 7, 8)));

        var second = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(second.lastStopGraceful());
        second.recordStart("1.2.4", "h2");
        var third = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertFalse(third.lastStopGraceful(), "the second proxy did not stop gracefully");
        third.recordStart("1.2.4", "h2");

        var entries = FileStateStore.open(dir, Mode.BLUE, CLOCK).current().timeline().entries();
        assertEquals(List.of(Timeline.Kind.CAPTURE, Timeline.Kind.START, Timeline.Kind.STOP, Timeline.Kind.START, Timeline.Kind.START),
                entries.stream().map(Timeline.Entry::kind).toList());
        var start = entries.get(1);
        assertEquals("1.2.3", start.version());
        assertEquals("h1", start.rulesHash());
        assertEquals(Boolean.TRUE, start.lastStopGraceful());
        assertEquals(new Timeline.Counters(5, 6, 7, 8), entries.get(2).counters().get(ClusterName.GREEN));
        assertEquals(Boolean.TRUE, entries.get(3).lastStopGraceful());
        assertEquals(Boolean.FALSE, entries.get(4).lastStopGraceful());
        assertEquals("h2", entries.get(4).rulesHash());
    }

    // R-STA-22
    @Test
    void recordsStartAndStopWhileADrainIsOpen() {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover"));
        store.recordStart("1.2.3", null);
        store.recordStop(Map.of());
        assertEquals(List.of(Timeline.Kind.MODE, Timeline.Kind.START, Timeline.Kind.STOP),
                store.current().timeline().entries().stream().map(Timeline.Entry::kind).toList());
    }

    // D-199
    @Test
    void aStateFileWithoutRunningIsNotACrash() throws IOException {
        Files.writeString(file(), "{\"formatVersion\":2,\"mode\":\"BLUE\",\"capture\":\"SLEEPING\",\"changedAt\":\"2026-01-02T03:04:05Z\"}");
        assertTrue(FileStateStore.open(dir, Mode.BLUE, CLOCK).lastStopGraceful());
    }

    @Test
    void missingFileStartsInTheInitialModeWithUnknownCapture() {
        Path nested = dir.resolve("a/b");
        var store = FileStateStore.open(nested, Mode.GREEN, CLOCK);
        assertEquals(new StateStore.State(Mode.GREEN, null, null, null), store.current());
        assertTrue(Files.isDirectory(nested));
        assertFalse(Files.exists(nested.resolve("switchyard-state.json")));
        assertTrue(tempFiles(nested).isEmpty());
    }

    // R-PRX-100, D-294
    @Test
    void keepsTheFirstCaptureRoundAcrossChangesButNotAcrossStarts() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertFalse(store.current().captureDecided());
        store.captureRoundDone();
        assertTrue(store.current().captureDecided(), "a round that adopted nothing still decides the freeze");
        assertNull(store.current().capture());
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover"));
        store.recordRules("hash", "rules");
        assertTrue(store.current().captureRoundDone(), "a change of the state keeps the round");
        assertFalse(new ObjectMapper().readTree(Files.readAllBytes(file())).has("captureRoundDone"));
        assertFalse(FileStateStore.open(dir, Mode.BLUE, CLOCK).current().captureRoundDone(), "a new start waits for a new round");
    }

    @Test
    void adoptsTheCaptureStateOnlyWhileUnknownAndKeepsItAcrossStarts() {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(store.adoptCapture(CaptureState.RECORDING, "adoption"));
        assertFalse(store.adoptCapture(CaptureState.SLEEPING, "adoption"));
        store.setCapture(CaptureState.SLEEPING, "capture");
        var restarted = FileStateStore.open(dir, Mode.GREEN, CLOCK);
        var state = restarted.current();
        assertEquals(Mode.BLUE, state.mode());
        assertEquals(CaptureState.SLEEPING, state.capture());
        assertEquals("capture", state.changedBy());
        assertEquals(CLOCK.instant(), state.captureChangedAt());
        assertEquals(List.of("RECORDING", "SLEEPING"), state.timeline().entries().stream().map(Timeline.Entry::to).toList());
        assertEquals(List.of("adoption", "capture"), state.timeline().entries().stream().map(Timeline.Entry::by).toList());
    }

    // R-STA-16
    @Test
    void keepsTheTimelineAcrossStartsWithTheDrainDurationAndTheCounters() {
        var clock = new MutableClock(Instant.parse("2026-01-02T03:04:05Z"));
        var store = FileStateStore.open(dir, Mode.BLUE, clock);
        var counters = Map.of(ClusterName.BLUE, new Timeline.Counters(1, 2, 3, 4), ClusterName.GREEN, new Timeline.Counters(0, 5, 0, 0));
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover", "10.0.0.1", counters));
        clock.advance(2500);
        assertTrue(store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover", "10.0.0.1", counters));

        var entries = FileStateStore.open(dir, Mode.BLUE, clock).current().timeline().entries();
        assertEquals(2, entries.size());
        assertNull(entries.get(0).drainMillis());
        assertEquals(Timeline.Kind.MODE, entries.get(1).kind());
        assertEquals("DRAINING_TO_GREEN", entries.get(1).from());
        assertEquals("GREEN", entries.get(1).to());
        assertEquals("10.0.0.1", entries.get(1).by());
        assertEquals(2500L, entries.get(1).drainMillis());
        assertEquals(counters, entries.get(1).counters());
    }

    // R-STA-16
    @Test
    void keepsAtMostTheLatest100EntriesAndCountsTheDroppedOnes() {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        for (int i = 0; i < 60; i++) {
            store.setCapture(CaptureState.RECORDING, "capture", "a");
            store.setCapture(CaptureState.SLEEPING, "capture", "b");
        }
        var timeline = FileStateStore.open(dir, Mode.BLUE, CLOCK).current().timeline();
        assertEquals(Timeline.LIMIT, timeline.entries().size());
        assertEquals(20, timeline.dropped());
        assertEquals("SLEEPING", timeline.entries().get(99).to());
    }

    // R-STA-17
    @Test
    void clearsTheTimelineOnlyOnRequestAndKeepsTheClearingAcrossStarts() {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        store.setCapture(CaptureState.RECORDING, "capture", "a");
        store.clearTimeline("10.0.0.2");
        store.compareAndSet(Mode.BLUE, Mode.GREEN, "cutover", "10.0.0.3", null);
        var timeline = FileStateStore.open(dir, Mode.BLUE, CLOCK).current().timeline();
        assertEquals(List.of(Timeline.Kind.CLEARED, Timeline.Kind.MODE), timeline.entries().stream().map(Timeline.Entry::kind).toList());
        assertEquals("10.0.0.2", timeline.entries().get(0).by());
        assertEquals(0, timeline.dropped());
    }

    // R-PRX-42
    @Test
    void readsFormatVersion1WithAnEmptyTimelineAndTrimsALongerOneOnRead() throws IOException {
        Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"GREEN\",\"capture\":\"RECORDING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
        var state = FileStateStore.open(dir, Mode.BLUE, CLOCK).current();
        assertTrue(state.timeline().entries().isEmpty());
        assertEquals(0, state.timeline().dropped());
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), state.captureChangedAt());
        assertNull(state.drainDeadline());

        var entries = new StringBuilder();
        for (int i = 0; i < 103; i++) {
            entries.append(i == 0 ? "" : ",").append("{\"at\":\"2026-01-02T03:04:05Z\",\"kind\":\"CAPTURE\",\"to\":\"SLEEPING\"}");
        }
        Files.writeString(file(), "{\"formatVersion\":2,\"mode\":\"GREEN\",\"capture\":null,\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"x\","
                + "\"timeline\":{\"entries\":[" + entries + "],\"dropped\":2}}");
        var trimmed = FileStateStore.open(dir, Mode.BLUE, CLOCK).current();
        assertEquals(Timeline.LIMIT, trimmed.timeline().entries().size());
        assertEquals(5, trimmed.timeline().dropped());
        assertNull(trimmed.captureChangedAt());
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(long millis) {
            now = now.plusMillis(millis);
        }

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
            return now;
        }
    }

    @Test
    void writesTheFileAtomicallyAndAnotherStartReadsItBack() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertFalse(store.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE, "cutover"));
        assertFalse(Files.exists(file()));
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover"));

        JsonNode json = new ObjectMapper().readTree(file().toFile());
        assertEquals(2, json.get("formatVersion").asInt());
        assertEquals("DRAINING_TO_GREEN", json.get("mode").asText());
        assertTrue(json.get("capture").isNull());
        assertEquals("2026-01-02T03:04:05Z", json.get("changedAt").asText());
        assertEquals("cutover", json.get("changedBy").asText());
        assertEquals(1, json.get("timeline").get("entries").size());
        assertEquals(10, json.size());
        assertEquals("proxy", json.get("route").asText());
        assertFalse(json.get("running").asBoolean());
        assertTrue(tempFiles(dir).isEmpty());

        var again = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertEquals(store.current(), again.current());
        assertEquals(Mode.DRAINING_TO_GREEN, again.current().mode());
    }

    @Test
    void keepsTheChosenRouteAcrossStartsAndReadsAFileWithoutOneAsProxy() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertEquals(CaptureRoute.PROXY, store.current().route());
        store.setRoute(CaptureRoute.DIRECT);
        assertEquals("direct", new ObjectMapper().readTree(file().toFile()).get("route").asText());
        assertEquals(CaptureRoute.DIRECT, FileStateStore.open(dir, Mode.BLUE, CLOCK).current().route());

        Files.writeString(file(), "{\"formatVersion\":2,\"mode\":\"BLUE\"}");
        assertEquals(CaptureRoute.PROXY, FileStateStore.open(dir, Mode.BLUE, CLOCK).current().route());
    }

    @Test
    void readsTheDocumentedFormat() throws IOException {
        Files.writeString(file(), "{\"formatVersion\":1,\"mode\":\"GREEN\",\"capture\":\"RECORDING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"capture\"}");
        var state = FileStateStore.open(dir, Mode.BLUE, CLOCK).current();
        assertEquals(new StateStore.State(Mode.GREEN, CaptureState.RECORDING, Instant.parse("2026-01-02T03:04:05Z"), "capture",
                Instant.parse("2026-01-02T03:04:05Z"), null, Timeline.empty()), state);
    }

    @Test
    void refusesAnUnreadableFile() throws IOException {
        Files.writeString(file(), "{not json");
        var e = assertThrows(IllegalStateException.class, () -> FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertTrue(e.getMessage().contains(file().toString()), e.getMessage());
    }

    @Test
    void refusesAnUnknownFormatVersion() throws IOException {
        Files.writeString(file(), "{\"formatVersion\":3,\"mode\":\"BLUE\"}");
        var e = assertThrows(IllegalStateException.class, () -> FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertTrue(e.getMessage().contains(file().toString()) && e.getMessage().contains("format version"), e.getMessage());
    }

    @Test
    void refusesAnUnwritableDirectory() throws IOException {
        Path blocker = Files.writeString(dir.resolve("blocker"), "a file");
        var e = assertThrows(IllegalStateException.class, () -> FileStateStore.open(blocker.resolve("data"), Mode.BLUE, CLOCK));
        assertTrue(e.getMessage().contains("state directory"), e.getMessage());
    }

    @Test
    void failedWriteKeepsThePreviousState() throws IOException {
        var store = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "cutover"));
        assumeTrue(dir.toFile().setWritable(false));
        try {
            assumeTrue(!Files.isWritable(dir));
            var e = assertThrows(StateStore.StateWriteException.class, () -> store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover"));
            assertTrue(e.getMessage().contains(file().toString()), e.getMessage());
        } finally {
            dir.toFile().setWritable(true);
        }
        assertEquals(Mode.DRAINING_TO_GREEN, store.current().mode());
        assertEquals("DRAINING_TO_GREEN", new ObjectMapper().readTree(file().toFile()).get("mode").asText());
        assertNull(store.current().capture());
    }
}
