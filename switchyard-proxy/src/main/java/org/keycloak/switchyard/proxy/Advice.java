// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Blocker;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.CutoverCheck;
import org.keycloak.switchyard.proxy.routing.Routing;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/**
 * What the operator can do next, from the proxy's state, what blocks each step and the command to run (R-STA-11, R-CAP-18, D-174).
 * It returns codes; the status JSON and the page render the same list.
 * What blocks a switch is the check of the cutover endpoint itself, so the advice never promises a step that the proxy refuses.
 */
public final class Advice {

    /** Keycloak's default login timeout, a realm setting (R-CAP-18). */
    static final Duration LOGIN_TIMEOUT = Duration.ofMinutes(30);

    static final String STATUS_COMMAND = curl("", "/q/switchyard/status");

    static final String PREFLIGHT_COMMAND = curl("-X POST ", "/q/switchyard/preflight");

    /** What the proxy knows of one cluster. */
    record ClusterInput(boolean ready, ObservedCapture observed, TargetStats stats, long backlog, List<CacheClusterSummary> nodes,
            boolean versionMismatch, long requestsInFlight, boolean resyncRunning, boolean clockDiffers) {
        ClusterInput(boolean ready, ObservedCapture observed, TargetStats stats, long backlog, List<CacheClusterSummary> nodes,
                boolean versionMismatch, long requestsInFlight, boolean resyncRunning) {
            this(ready, observed, stats, backlog, nodes, versionMismatch, requestsInFlight, resyncRunning, false);
        }

        ClusterInput(boolean ready, ObservedCapture observed, TargetStats stats, long backlog, List<CacheClusterSummary> nodes,
                boolean versionMismatch, long requestsInFlight) {
            this(ready, observed, stats, backlog, nodes, versionMismatch, requestsInFlight, false);
        }

        ClusterInput(boolean ready, ObservedCapture observed, TargetStats stats, long backlog, List<CacheClusterSummary> nodes,
                boolean versionMismatch) {
            this(ready, observed, stats, backlog, nodes, versionMismatch, 0);
        }

        ClusterInput(boolean ready, ObservedCapture observed, TargetStats stats, long backlog, List<CacheClusterSummary> nodes) {
            this(ready, observed, stats, backlog, nodes, false);
        }

        ClusterInput(boolean ready, ObservedCapture observed, TargetStats stats, long backlog) {
            this(ready, observed, stats, backlog, List.of());
        }
    }

    /**
     * One step.
     * {@code blockedBy} is empty and {@code notBefore} null or past when the step can be done now.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Step(StatusCode code, ClusterName cluster, String command, List<Blocker> blockedBy, Instant notBefore) {
        boolean doableAt(Instant now) {
            return blockedBy.isEmpty() && (notBefore == null || !notBefore.isAfter(now));
        }
    }

    private Advice() {
    }

    static List<Step> of(StateStore.State state, Map<ClusterName, ClusterInput> clusters, Instant now) {
        var steps = new ArrayList<Step>();
        Mode mode = state.mode();
        boolean draining = mode.draining();
        CaptureState desired = state.capture() == null ? CaptureState.SLEEPING : state.capture();
        Instant changedAt = state.captureChangedAt();

        for (ClusterName cluster : ClusterName.values()) {
            TargetStats stats = clusters.get(cluster).stats();
            if (stats.failedOpen() > 0 || stats.rejected() > 0) {
                steps.add(new Step(StatusCode.RESYNC, cluster, STATUS_COMMAND, List.of(), null));
            }
        }

        ClusterName served = Routing.defaultCluster(mode);
        ClusterName other = other(served);
        ClusterInput servedInput = clusters.get(served);
        ClusterInput otherInput = clusters.get(other);

        if (desired == CaptureState.SLEEPING) {
            var wakeBlockers = new ArrayList<Blocker>();
            if (draining) {
                wakeBlockers.add(new Blocker(StatusCode.CAPTURE_CHANGE_WHILE_DRAINING, null));
            }
            wakeBlockers.addAll(versionBlockers(clusters));
            steps.add(new Step(StatusCode.WAKE, null, capture(CaptureState.RECORDING), List.copyOf(wakeBlockers), null));
            if (!draining && !otherInput.ready() && otherInput.stats().pending() > 0) {
                steps.add(new Step(StatusCode.PURGE_QUEUE, other, purge(other), List.of(), null));
            }
            if (!draining && changedAt != null) {
                steps.add(new Step(StatusCode.REMOVE_PROXY, null, null,
                        otherInput.stats().pending() > 0 ? List.of(new Blocker(StatusCode.PENDING_BATCHES, other)) : List.of(), changedAt.plus(LOGIN_TIMEOUT)));
            }
            return steps;
        }

        if (draining) {
            ClusterName origin = other;
            Mode finish = Mode.valueOf(served.name());
            boolean closing = state.closing(now);
            var waits = new ArrayList<>(blockers(mode, finish, clusters));
            if (closing) {
                if (otherInput.requestsInFlight() > 0) {
                    waits.add(new Blocker(StatusCode.REQUESTS_IN_FLIGHT, origin));
                }
                if (servedInput.stats().pending() + servedInput.stats().inFlight() > 0) {
                    waits.add(new Blocker(StatusCode.PENDING_BATCHES, served));
                }
                for (ClusterName cluster : ClusterName.values()) {
                    if (clusters.get(cluster).observed().outboxNotEmpty()) {
                        waits.add(new Blocker(StatusCode.OUTBOX_NOT_EMPTY, cluster));
                    }
                }
            }
            steps.add(new Step(StatusCode.FINISH_SWITCH, served, closing ? null : cutover(finish, "0s"), List.copyOf(waits), null));
            steps.add(new Step(StatusCode.RETURN, origin, cutover(Mode.valueOf(origin.name()), null),
                    blockers(mode, Mode.valueOf(origin.name()), clusters), null));
            return steps;
        }

        if (!otherInput.ready()) {
            var report = servedInput.observed().report();
            boolean views = servedInput.nodes().stream().anyMatch(CacheClusterSummary::hasViews);
            Instant notBefore = views || changedAt == null || report == null ? null : changedAt.plusMillis(report.refreshIntervalMillis());
            var cloneBlockers = new ArrayList<Blocker>();
            if (!recording(servedInput)) {
                cloneBlockers.add(new Blocker(StatusCode.CLUSTER_NOT_RECORDING, served));
            }
            if (servedInput.nodes().stream().anyMatch(CacheClusterSummary::hasNodesNotRecording)) {
                cloneBlockers.add(new Blocker(StatusCode.NODE_NOT_RECORDING, served));
            }
            if (servedInput.nodes().stream().anyMatch(CacheClusterSummary::split)) {
                cloneBlockers.add(new Blocker(StatusCode.SPLIT_VIEW, served));
            }
            steps.add(new Step(StatusCode.CLONE_DATABASE, served, null, List.copyOf(cloneBlockers), notBefore));
        }
        Mode switchTo = Mode.valueOf(other.name());
        var blockedBy = new ArrayList<>(blockers(mode, switchTo, clusters));
        blockedBy.addAll(0, versionBlockers(clusters));
        if (otherInput.stats().failedOpen() > 0) {
            blockedBy.add(new Blocker(StatusCode.FAILED_BATCHES, other));
        }
        for (ClusterName cluster : ClusterName.values()) {
            if (clusters.get(cluster).nodes().stream().anyMatch(CacheClusterSummary::split)) {
                blockedBy.add(new Blocker(StatusCode.SPLIT_VIEW, cluster));
            }
        }
        steps.add(new Step(StatusCode.SWITCH, other, cutover(switchTo, null), List.copyOf(blockedBy), null));
        if (switchedSince(state, changedAt)) {
            steps.add(new Step(StatusCode.SLEEP, null, capture(CaptureState.SLEEPING), List.of(), null));
        }
        return steps;
    }

    /** The reasons the proxy refuses the request for {@code requested} now. */
    static List<Blocker> blockers(Mode current, Mode requested, Map<ClusterName, ClusterInput> clusters) {
        return CutoverCheck.refusals(current, requested, c -> clusters.get(c).ready(), c -> clusters.get(c).observed(),
                c -> clusters.get(c).nodes(), c -> CutoverCheck.backlogSpilled(clusters.get(c).stats(), clusters.get(c).resyncRunning()));
    }

    /** An extension of another Switchyard version (R-STA-10) or a node whose clock differs from the proxy's (R-PRE-17) blocks a wake and the start of a cutover. */
    private static List<Blocker> versionBlockers(Map<ClusterName, ClusterInput> clusters) {
        var blockers = new ArrayList<Blocker>();
        Arrays.stream(ClusterName.values()).filter(c -> clusters.get(c).versionMismatch()).forEach(c -> blockers.add(new Blocker(StatusCode.VERSION_MISMATCH, c)));
        Arrays.stream(ClusterName.values()).filter(c -> clusters.get(c).clockDiffers()).forEach(c -> blockers.add(new Blocker(StatusCode.CLOCK_DIFFERS, c)));
        return blockers;
    }

    private static boolean recording(ClusterInput input) {
        return input.observed().recording();
    }

    /** Whether a switch completed since the capture state last changed, so a rollback exists that sleeping would end. */
    private static boolean switchedSince(StateStore.State state, Instant changedAt) {
        if (changedAt == null) {
            return false;
        }
        return state.timeline().entries().stream().anyMatch(e -> e.kind() == Timeline.Kind.MODE && state.mode().name().equals(e.to())
                && !e.at().isBefore(changedAt));
    }

    /**
     * The sentence of a step for the page: fixed English built only from cluster names, counts and times, never an ID, reason or error (R-STA-13).
     * {@code pendingOf} gives the number of batches queued for a cluster.
     */
    static String sentence(Step step, ToLongFunction<ClusterName> pendingOf, Instant now) {
        String cluster = step.cluster() == null ? "" : step.cluster().name();
        long pending = step.cluster() == null ? 0 : pendingOf.applyAsLong(step.cluster());
        String batches = pending + (pending == 1 ? " batch is" : " batches are");
        String text = switch (step.code()) {
            case RESYNC -> "Batches for " + cluster + " failed or were rejected: read the authenticated status JSON at /q/switchyard/status, fix the cause and resync.";
            case WAKE -> "Wake Switchyard before an upgrade.";
            case PURGE_QUEUE -> cluster + " is not ready and " + batches + " queued for it: if it will not return, purge its queue.";
            case REMOVE_PROXY -> "Removing the proxy is safe once Keycloak's login timeout, 30 minutes by default, has passed since Switchyard went to sleep.";
            case CLONE_DATABASE -> "Clone the database of " + cluster + " and start the other cluster on it, once "
                    + (step.notBefore() == null ? "all its nodes record." : "one capture refresh interval has passed since the wake.");
            case SWITCH -> step.blockedBy().isEmpty()
                    ? cluster + " is ready and " + batches + " pending: you can switch to " + cluster + "."
                    : "Switch to " + cluster + ".";
            case SLEEP -> "When you no longer need the rollback, put Switchyard to sleep.";
            case FINISH_SWITCH -> step.command() == null
                    ? "The drain ended and the switch to " + cluster + " finishes by itself once the requests in flight and the queued batches are done."
                    : "The drain ends by itself; to finish the switch to " + cluster + " now, request " + cluster + " with \"drain\": \"0s\".";
            case RETURN -> "Or return to " + cluster + ".";
            default -> throw new IllegalArgumentException(step.code() + " is not an advice code");
        };
        var waits = new ArrayList<String>();
        for (Blocker blocker : step.blockedBy()) {
            String name = blocker.cluster() == null ? "" : blocker.cluster().name();
            long queued = blocker.cluster() == null ? 0 : pendingOf.applyAsLong(blocker.cluster());
            waits.add(switch (blocker.code()) {
                case CLUSTER_NOT_READY -> name + " is not ready";
                case CLUSTER_NOT_RECORDING -> name + " does not record";
                case BACKLOG, PENDING_BATCHES -> queued > 0 ? queued + (queued == 1 ? " batch is" : " batches are") + " queued for " + name
                        : "batches are queued for " + name;
                case BACKLOG_SPILLED -> "the queue or the parked keys of " + name + " are spilled to disk";
                case OUTBOX_NOT_EMPTY -> "the outbox of " + name + " has entries";
                case NODE_NOT_RECORDING -> "not all nodes of " + name + " record";
                case SPLIT_VIEW -> "the cache cluster of " + name + " is split";
                case FAILED_BATCHES -> "batches for " + name + " failed";
                case CAPTURE_CHANGE_WHILE_DRAINING -> "a switch is draining";
                case REQUESTS_IN_FLIGHT -> "requests are in flight to " + name;
                case TRANSITION_NOT_ALLOWED -> "the transition is not allowed";
                case VERSION_MISMATCH -> "the extension of " + name + " runs another Switchyard version than the proxy";
                case CLOCK_DIFFERS -> "the clock of a node of " + name + " differs from the proxy's";
                default -> "the proxy refuses it";
            });
        }
        if (!waits.isEmpty()) {
            text += " Not yet: " + String.join(", ", waits) + ".";
        }
        if (step.notBefore() != null && step.notBefore().isAfter(now)) {
            text += " Not before " + step.notBefore().truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + ".";
        }
        return text;
    }

    private static ClusterName other(ClusterName cluster) {
        return cluster == ClusterName.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
    }

    private static String cutover(Mode mode, String drain) {
        return post(ManagementRoutes.cutoverBody(mode, drain, false), "/q/switchyard/cutover");
    }

    private static String capture(CaptureState state) {
        return post("{\"state\":\"" + state.name() + "\"}", "/q/switchyard/capture");
    }

    private static String purge(ClusterName target) {
        return post("{\"target\":\"" + target.name() + "\"}", "/q/switchyard/queue/purge");
    }

    private static String post(String json, String path) {
        return "curl -sS --fail-with-body -X POST -H \"Authorization: Bearer $SWITCHYARD_SECRET\" -H 'Content-Type: application/json' --data '"
                + json + "' \"$MANAGEMENT_URL" + path + "\"";
    }

    private static String curl(String flags, String path) {
        return "curl -sS --fail-with-body " + flags + "-H \"Authorization: Bearer $SWITCHYARD_SECRET\" \"$MANAGEMENT_URL" + path + "\"";
    }
}
