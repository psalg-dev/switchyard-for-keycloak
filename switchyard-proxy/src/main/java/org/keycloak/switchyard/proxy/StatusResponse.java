// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.freeze.WriteRules;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.routing.Cutover;
import org.keycloak.switchyard.proxy.routing.ForcedCutover;
import org.keycloak.switchyard.proxy.state.Timeline;

/**
 * Body of {@code GET /q/switchyard/status} (R-STA-1); it never carries item contents.
 * {@code route} is the route of replication that the operator chose, {@code proxy} or {@code direct} (R-PRX-110, R-STA-28).
 * {@code capture} is the desired capture state, absent while it is unknown (R-PRX-29); {@code proxyVersion} is the proxy's release (R-STA-7).
 * {@code captureSince} is when the capture state last changed, absent while it is unknown (R-CAP-18), and {@code timeline} the latest changes (R-STA-16).
 * {@code cutover} describes the drain or the closing step in progress and is absent otherwise (R-PRX-42, R-PRX-45).
 * {@code forcedCutover} is the latest forced cutover with the resync body of its pending batches, kept until the next cutover that is not forced or a restart (R-PRX-46).
 * {@code advice} lists the next steps with what blocks each and its command (R-STA-11, D-174).
 * {@code preflight} is the result of the last preflight check with its time, absent until one ran (R-PRE-1).
 * {@code writes} counts the writes that the proxy refused or did not know, and shows the operator's rules (R-STA-18).
 * {@code schemaVersion} is the version of this body (R-STA-15): added fields and codes keep it, a removed field or a changed meaning raises it.
 */
public record StatusResponse(int schemaVersion, String proxyVersion, Mode mode, CaptureRoute route, @JsonInclude(JsonInclude.Include.NON_NULL) CaptureState capture,
        @JsonInclude(JsonInclude.Include.NON_NULL) Instant captureSince, @JsonInclude(JsonInclude.Include.NON_NULL) Cutover cutover,
        @JsonInclude(JsonInclude.Include.NON_NULL) ForcedCutover forcedCutover, Timeline timeline, Map<ClusterName, Target> targets,
        List<Advice.Step> advice, @JsonInclude(JsonInclude.Include.NON_NULL) Preflight.Result preflight, Writes writes) {

    public static final int SCHEMA_VERSION = 1;

    /**
     * {@code refused} counts the refused writes per code since {@code since}, the time Switchyard last woke, {@code null} while it has not since the proxy started;
     * {@code unknown} counts the unknown writes per key since the proxy started, the keys beyond the bound under {@code other}.
     * {@code rules} is absent when the option of the rules file is not set.
     */
    public record Writes(Map<StatusCode, Long> refused, @JsonInclude(JsonInclude.Include.ALWAYS) Instant since, Map<String, Long> unknown,
            @JsonInclude(JsonInclude.Include.NON_NULL) Rules rules) {
    }

    /** The operator's rules file in use: its path, SHA-256 hash, when it was loaded, at start or by the last valid reload, and its rules (R-STA-18). */
    public record Rules(String path, String sha256, Instant loadedAt, List<RuleView> rules) {
    }

    /** One rule of the file; {@code response} is absent when the rule sets none of its fields. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RuleView(String name, List<String> methods, List<String> pattern, WriteRules.Category category, ResponseView response) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResponseView(Integer status, String message, String mediaType, String body) {
    }

    /**
     * What a cluster reports on its capture endpoint (R-STA-1); {@code reachable} tells whether the last attempt succeeded,
     * and the report fields are present only while it does.
     * {@code outbox} is absent while the cluster reports none: on Keycloak 26.6, which has no outbox, and until a node has counted (R-STA-28);
     * while the cluster does not answer, it holds the counts it reported last, and {@code outboxState} says so (R-STA-31, R-STA-33).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Capture(boolean reachable, CaptureState state, Boolean stored, Long ageMillis, Long refreshIntervalMillis, Outbox outbox,
            @JsonInclude(JsonInclude.Include.ALWAYS) OutboxStatus.State outboxState) {
    }

    /**
     * The counts of a cluster's outbox, up to 10 seconds old (R-STA-28); {@code oldestAgeMillis} is the age of the oldest entry by the proxy's clock, absent while there is none.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Outbox(long pending, long deadLetters, Long oldestAgeMillis) {
    }

    /**
     * The state of one cluster and the queue towards it; {@code oldestPendingSeqId}, {@code oldestPendingAcceptedAt} and {@code lastError} are null when there are none,
     * and {@code keycloakVersion} and {@code switchyardVersion} until the cluster has reported them; {@code switchyardVersion} is the version
     * of the cluster's extension (R-STA-9).
     * {@code cacheClusters} tells per cache cluster how many nodes record and names those that do not (R-CAP-16, R-CAP-17).
     * {@code verdict} is OK, ATTENTION or PROBLEM, and {@code codes} the state codes behind it, empty when it is OK (R-STA-15).
     * {@code directSends} is what the nodes of this cluster sent directly to the other one (R-STA-34).
     */
    public record Target(
            @JsonInclude(JsonInclude.Include.ALWAYS) String keycloakVersion,
            @JsonInclude(JsonInclude.Include.ALWAYS) String switchyardVersion,
            boolean ready,
            String verdict,
            List<StatusCode> codes,
            long pending,
            long delivered,
            long failed,
            long rejected,
            long droppedItems,
            long echoedLogouts,
            long held,
            long holdTimeouts,
            long holdOverflows,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long oldestPendingSeqId,
            @JsonInclude(JsonInclude.Include.ALWAYS) Instant oldestPendingAcceptedAt,
            long inFlight,
            @JsonInclude(JsonInclude.Include.ALWAYS) String lastError,
            List<Failure> failedBatches,
            long failedBatchesOmitted,
            Capture capture,
            List<Node> nodes,
            List<CacheClusterSummary> cacheClusters,
            Spill spill,
            DirectSends directSends) {
    }

    /**
     * The direct send attempts that the nodes of the source cluster reported since the proxy started (R-STA-34): {@code counts} has one entry for each origin and outcome,
     * and {@code incomplete} names why the counts may miss attempts, empty when the reports are complete.
     */
    public record DirectSends(boolean complete, List<NodeReports.Incomplete> incomplete, List<DirectSendCounts.Count> counts) {
    }

    /**
     * The queue's spill of one target and its parked keys (R-STA-23, R-PRX-80): whether it spills, its spilled batches and their bytes, the bytes in memory, whether the cluster is behind its spill,
     * its parked keys, whether a resync of them runs, the keys lost, the batches lost to a spill that could not be read, and whether that loss still needs a new clone of the cluster.
     */
    public record Spill(boolean spilling, long spilledBatches, long spilledBytes, long diskBytes, long memoryBytes, boolean behindSpill, long parkedKeys, boolean resyncRunning,
            long lostKeys, long lostBatches, boolean needsClone) {
    }

    /**
     * The latest report of one node of the cluster (R-CAP-12, R-CAP-15): its name, capture state, the route it uses, whether its peer URL is configured
     * and whether it reaches the other cluster ({@code peerReachable}, absent until it checked),
     * its cache cluster and view, the cache clusters that share its database, when the proxy received the report, and whether the node has stopped reporting since (R-STA-28).
     */
    public record Node(String name, CaptureState captureState, CaptureRoute route, boolean peerConfigured, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean peerReachable,
            @JsonInclude(JsonInclude.Include.ALWAYS) String cacheCluster,
            NodeReport.View view, List<NodeReport.CacheCluster> sharedDatabase, Instant receivedAt, boolean silent) {
    }

    public record Failure(long seqId, UUID batchId, String realm, ClusterName sourceCluster, String reason, ResyncRequest resync) {
    }
}
