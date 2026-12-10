// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * A {@link StateStore} that persists every change to a state file before it publishes the change (R-PRX-31).
 * The file holds the mode, the desired capture state, the last change, the time of the last capture change, the drain's deadline and the timeline,
 * and no queue data, no {@code seqId} and no secret (R-PRX-33).
 * It also holds {@code running}, true from a start to a graceful stop, so the next start knows whether the last stop was graceful (D-199),
 * and {@code route}, the route of replication that the operator chose, which a file without it reads as {@code proxy} (R-PRX-110).
 * Format version 1, which has none of the last three, is read with an empty timeline and written as version 2 at the next change (R-PRX-42).
 */
public final class FileStateStore implements StateStore {

    static final String FILE_NAME = "switchyard-state.json";
    static final int FORMAT_VERSION = 2;

    private static final Logger LOG = Logger.getLogger(FileStateStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path file;
    private final Path temp;
    private final Clock clock;
    private final boolean lastStopGraceful;
    private volatile State state;
    private volatile boolean running;

    private FileStateStore(Path directory, State state, Clock clock, UUID instance, boolean lastStopGraceful) {
        this.file = directory.resolve(FILE_NAME);
        this.temp = directory.resolve(tempName(instance));
        this.state = state;
        this.clock = clock;
        this.lastStopGraceful = lastStopGraceful;
    }

    private static String tempName(UUID instance) {
        return FILE_NAME + "." + instance + ".tmp";
    }

    /**
     * Prepares the state directory, probes that it is writable, and reads the state file if there is one (R-PRX-28 … R-PRX-30, R-PRX-34).
     *
     * @throws IllegalStateException with the file or directory and the cause if the proxy must not start
     */
    public static FileStateStore open(Path directory, Mode initialMode, Clock clock) {
        Path dir = directory.toAbsolutePath();
        UUID instance = UUID.randomUUID();
        Path temp = dir.resolve(tempName(instance));
        try {
            Files.createDirectories(dir);
            Files.writeString(temp, "probe");
            Files.delete(temp);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot use the state directory " + dir + ": " + e, e);
        }
        Path file = dir.resolve(FILE_NAME);
        State state;
        boolean gracefulStop = true;
        if (Files.exists(file)) {
            try {
                state = read(file);
                // A file without the field comes from a release before it; that start must not claim a crash
                gracefulStop = !MAPPER.readTree(Files.readAllBytes(file)).path("running").asBoolean(false);
            } catch (IOException | RuntimeException e) {
                throw new IllegalStateException("Cannot read the state file " + file + ": " + e, e);
            }
        } else {
            state = new State(initialMode, null, null, null);
        }
        if (state.capture() == CaptureState.RECORDING) {
            LOG.warnf("The state file %s says that a cluster records; this is expected only after a restart of the single proxy instance, "
                    + "so check that no other proxy instance runs on the same clusters", file);
        }
        return new FileStateStore(dir, state, clock, instance, gracefulStop);
    }

    private static State read(Path file) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
        if (root == null || !root.isObject()) {
            throw new IOException("not a JSON object");
        }
        JsonNode version = root.get("formatVersion");
        if (version == null || !version.isInt() || version.intValue() < 1 || version.intValue() > FORMAT_VERSION) {
            throw new IOException("unknown format version " + version);
        }
        CaptureState capture = optional(root, "capture") == null ? null : CaptureState.valueOf(optional(root, "capture"));
        String changedAt = optional(root, "changedAt");
        String captureChangedAt = optional(root, "captureChangedAt");
        if (version.intValue() == 1 && capture != null) {
            // Version 1 did not keep it; the last change is the best known time, at worst a later one than the capture change
            captureChangedAt = changedAt;
        }
        String deadline = optional(root, "drainDeadline");
        return new State(
                Mode.valueOf(requiredText(root, "mode")),
                capture,
                changedAt == null ? null : Instant.parse(changedAt),
                optional(root, "changedBy"),
                captureChangedAt == null ? null : Instant.parse(captureChangedAt),
                deadline == null ? null : Instant.parse(deadline),
                readTimeline(root.get("timeline")),
                false,
                CaptureRoute.fromWireValue(optional(root, "route")));
    }

    private static String optional(JsonNode root, String name) {
        JsonNode node = root.get(name);
        return node == null || node.isNull() ? null : node.asText();
    }

    private static Timeline readTimeline(JsonNode node) throws IOException {
        if (node == null || node.isNull()) {
            return Timeline.empty();
        }
        var entries = new ArrayList<Timeline.Entry>();
        for (JsonNode e : node.path("entries")) {
            Map<ClusterName, Timeline.Counters> counters = null;
            if (e.hasNonNull("counters")) {
                counters = new EnumMap<>(ClusterName.class);
                for (ClusterName cluster : ClusterName.values()) {
                    JsonNode c = e.get("counters").get(cluster.name());
                    if (c != null) {
                        counters.put(cluster, new Timeline.Counters(c.path("pending").asLong(), c.path("delivered").asLong(),
                                c.path("failed").asLong(), c.path("rejected").asLong()));
                    }
                }
            }
            entries.add(new Timeline.Entry(Instant.parse(requiredText(e, "at")), Timeline.Kind.valueOf(requiredText(e, "kind")),
                    optional(e, "from"), optional(e, "to"), optional(e, "by"),
                    e.hasNonNull("drainMillis") ? e.get("drainMillis").asLong() : null, counters,
                    optional(e, "deadline") == null ? null : Instant.parse(optional(e, "deadline")),
                    e.hasNonNull("forcedPending") ? e.get("forcedPending").asLong() : null,
                    e.hasNonNull("pendingBatches") ? e.get("pendingBatches").asLong() : null,
                    optional(e, "rulesHash"), optional(e, "version"),
                    e.hasNonNull("lastStopGraceful") ? e.get("lastStopGraceful").asBoolean() : null));
        }
        return new Timeline(entries, node.path("dropped").asLong());
    }

    private static String requiredText(JsonNode root, String name) throws IOException {
        JsonNode node = root.get(name);
        if (node == null || !node.isTextual()) {
            throw new IOException("missing " + name);
        }
        return node.asText();
    }

    @Override
    public State current() {
        return state;
    }

    @Override
    public synchronized boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters,
            Instant drainDeadline, Long forcedPending) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected)) {
            return false;
        }
        State after = before.withMode(Objects.requireNonNull(next), clock.instant(), source, by, counters, drainDeadline, forcedPending);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized boolean moveDrainDeadline(Mode expected, Instant deadline, String source, String by, Long forcedPending) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected) || !before.mode().draining()) {
            return false;
        }
        State after = before.withDeadline(clock.instant(), Objects.requireNonNull(deadline), source, by, forcedPending);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized boolean recordClosing(Mode expected, String by) {
        State before = state;
        if (before.mode() != Objects.requireNonNull(expected) || !before.mode().draining() || before.closingRecorded()) {
            return false;
        }
        State after = before.withClosing(clock.instant(), by);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized void recordRefusal(Mode requested, String by, long pendingBatches) {
        State after = state.withRefusal(clock.instant(), Objects.requireNonNull(requested), by, pendingBatches);
        write(after);
        state = after;
    }

    @Override
    public synchronized void setCapture(CaptureState next, String source, String by, String rulesHash) {
        State after = state.withCapture(Objects.requireNonNull(next), clock.instant(), source, by, rulesHash);
        write(after);
        state = after;
    }

    @Override
    public synchronized void setRoute(CaptureRoute next) {
        State after = state.withRoute(Objects.requireNonNull(next));
        write(after);
        state = after;
    }

    @Override
    public synchronized boolean recordRules(String hash, String by) {
        if (Objects.equals(state.lastRulesHash(), hash)) {
            return false;
        }
        State after = state.withRules(clock.instant(), hash, by);
        write(after);
        state = after;
        return true;
    }

    @Override
    public synchronized void recordStart(String version, String rulesHash) {
        running = true;
        State after = state.withStart(clock.instant(), version, rulesHash, lastStopGraceful);
        write(after);
        state = after;
    }

    @Override
    public synchronized void recordStop(Map<ClusterName, Timeline.Counters> counters) {
        running = false;
        State after = state.withStop(clock.instant(), counters);
        write(after);
        state = after;
    }

    @Override
    public boolean lastStopGraceful() {
        return lastStopGraceful;
    }

    @Override
    public synchronized boolean adoptCapture(CaptureState next, String source, String rulesHash) {
        if (state.capture() != null) {
            return false;
        }
        setCapture(next, source, source, rulesHash);
        return true;
    }

    @Override
    public synchronized void captureRoundDone() {
        state = state.withCaptureRoundDone();
    }

    @Override
    public synchronized void clearTimeline(String by) {
        State after = state.cleared(clock.instant(), by);
        write(after);
        state = after;
    }

    private void write(State value) {
        var node = MAPPER.createObjectNode();
        node.put("formatVersion", FORMAT_VERSION);
        node.put("mode", value.mode().name());
        node.put("capture", value.capture() == null ? null : value.capture().name());
        node.put("changedAt", value.changedAt() == null ? null : value.changedAt().toString());
        node.put("changedBy", value.changedBy());
        node.put("captureChangedAt", value.captureChangedAt() == null ? null : value.captureChangedAt().toString());
        node.put("drainDeadline", value.drainDeadline() == null ? null : value.drainDeadline().toString());
        node.put("running", running);
        node.put("route", value.route().wireValue());
        var timeline = node.putObject("timeline");
        var entries = timeline.putArray("entries");
        for (Timeline.Entry entry : value.timeline().entries()) {
            var e = entries.addObject();
            e.put("at", entry.at().toString());
            e.put("kind", entry.kind().name());
            if (entry.from() != null) {
                e.put("from", entry.from());
            }
            if (entry.to() != null) {
                e.put("to", entry.to());
            }
            if (entry.by() != null) {
                e.put("by", entry.by());
            }
            if (entry.drainMillis() != null) {
                e.put("drainMillis", entry.drainMillis());
            }
            if (entry.deadline() != null) {
                e.put("deadline", entry.deadline().toString());
            }
            if (entry.forcedPending() != null) {
                e.put("forcedPending", entry.forcedPending());
            }
            if (entry.pendingBatches() != null) {
                e.put("pendingBatches", entry.pendingBatches());
            }
            if (entry.rulesHash() != null) {
                e.put("rulesHash", entry.rulesHash());
            }
            if (entry.version() != null) {
                e.put("version", entry.version());
            }
            if (entry.lastStopGraceful() != null) {
                e.put("lastStopGraceful", entry.lastStopGraceful());
            }
            if (entry.counters() != null) {
                var counters = e.putObject("counters");
                entry.counters().forEach((cluster, c) -> counters.putObject(cluster.name())
                        .put("pending", c.pending()).put("delivered", c.delivered()).put("failed", c.failed()).put("rejected", c.rejected()));
            }
        }
        timeline.put("dropped", value.timeline().dropped());
        try {
            byte[] bytes = (MAPPER.writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            throw new StateWriteException("Cannot write the state file " + file + ": " + e, e);
        }
    }
}
