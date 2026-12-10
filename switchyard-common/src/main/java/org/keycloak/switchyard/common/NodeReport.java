// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * What a node sends to the proxy's management interface about itself (R-CAP-12, R-PRE-7, D-171).
 *
 * @param cluster                the cluster the node belongs to
 * @param nodeName               the node's name, unique in its cluster
 * @param captureState           the node's capture state (R-CAP-12)
 * @param route                  the route this node uses for captured changes (R-SPI-92)
 * @param peerConfigured         whether the node has a peer URL
 * @param peerReachable          whether this node reaches the other cluster's capture endpoint, or {@code null} until checked
 * @param peerCheckedAt          when this node last checked the other cluster, by its own clock
 * @param refreshIntervalMillis  how often the node sends its report and reads the capture record again; the proxy counts the node as not reporting after two of them (R-CAP-15)
 * @param cacheCluster           the name of the node's cache cluster; {@code null} without a transport
 * @param view                   the node's view of its cache cluster
 * @param sharedDatabase         the cache clusters that share the node's database, with their members
 * @param facts                  the facts the preflight compares (R-PRE-7)
 * @param sentAt                 the node's clock at sending, in epoch milliseconds
 * @param directSends            the node process's direct-send counts and report sequence (R-SPI-95)
 * @param departing              whether the process is shutting down (R-CAP-19)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, CaptureRoute route, boolean peerConfigured, Boolean peerReachable, Long peerCheckedAt,
        long refreshIntervalMillis, String cacheCluster, View view, List<CacheCluster> sharedDatabase, Facts facts, long sentAt, DirectSendCounts directSends,
        boolean departing) {

    public NodeReport {
        route = route == null ? CaptureRoute.PROXY : route;
        sharedDatabase = sharedDatabase == null ? List.of() : List.copyOf(sharedDatabase);
    }

    /** A report from before direct routing uses the proxy route and has no peer check yet. */
    public NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, long refreshIntervalMillis, String cacheCluster,
            View view, List<CacheCluster> sharedDatabase, Facts facts, long sentAt) {
        this(cluster, nodeName, captureState, CaptureRoute.PROXY, false, null, null, refreshIntervalMillis, cacheCluster, view, sharedDatabase, facts, sentAt, null, false);
    }

    public NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, CaptureRoute route, boolean peerConfigured,
            Boolean peerReachable, Long peerCheckedAt, long refreshIntervalMillis, String cacheCluster, View view,
            List<CacheCluster> sharedDatabase, Facts facts, long sentAt) {
        this(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view, sharedDatabase, facts,
                sentAt, null, false);
    }

    public NodeReport withSentAt(long sentAt) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, directSends, departing);
    }

    public NodeReport withPeerProbe(boolean reachable, long checkedAt) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, reachable, checkedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, directSends, departing);
    }

    public NodeReport withDirectSends(DirectSendCounts directSends) {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, directSends, departing);
    }

    public NodeReport asDeparture() {
        return new NodeReport(cluster, nodeName, captureState, route, peerConfigured, peerReachable, peerCheckedAt, refreshIntervalMillis, cacheCluster, view,
                sharedDatabase, facts, sentAt, directSends, true);
    }

    /**
     * A cache cluster's view.
     *
     * @param id      the view's ID; {@code null} without a transport
     * @param members the names of the members in the view
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record View(String id, List<String> members) {

        public View {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * A cache cluster that shares the node's database.
     *
     * @param name    the cache cluster's name
     * @param members the names of its members
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CacheCluster(String name, List<String> members) {

        public CacheCluster {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * The per-node facts of R-PRE-7, apart from the node's clock, which is {@code sentAt}.
     *
     * @param switchyardVersion     the version of the extension
     * @param keycloakVersion       the Keycloak version
     * @param keyId                 the ID of the encryption key, never the key
     * @param dispatchTimeoutMillis the dispatch timeout
     * @param providers             the loaded provider IDs of each SPI the extension wraps and of the realm and admin realm resource SPIs, by SPI ID
     * @param bypassedWrappers      the wrappers that an option bypasses (R-PRE-6)
     * @param directApplyWindowMillis the window within which a peer must apply a change on the direct route; 0 when the node does not report it (R-PRE-18)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Facts(String switchyardVersion, String keycloakVersion, String keyId, long dispatchTimeoutMillis,
            Map<String, List<String>> providers, List<String> bypassedWrappers, long directApplyWindowMillis) {

        public Facts {
            providers = providers == null ? Map.of() : Map.copyOf(providers);
            bypassedWrappers = bypassedWrappers == null ? List.of() : List.copyOf(bypassedWrappers);
        }

        /** Facts from a node that does not report its direct apply window. */
        public Facts(String switchyardVersion, String keycloakVersion, String keyId, long dispatchTimeoutMillis,
                Map<String, List<String>> providers, List<String> bypassedWrappers) {
            this(switchyardVersion, keycloakVersion, keyId, dispatchTimeoutMillis, providers, bypassedWrappers, 0);
        }
    }
}
