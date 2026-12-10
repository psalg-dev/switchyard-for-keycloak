// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.ObservedCapture;

/** What the entry step needs as positive evidence that every node uses the proxy route (R-PRX-111). */
class RouteHandoverTest {

    private static ObservedCapture proxy(ClusterName cluster) {
        return new ObservedCapture(new CaptureReport(cluster, new CaptureRecord(CaptureState.RECORDING, 1L, CaptureRoute.PROXY), true, 5L, 60_000,
                OutboxSummary.EMPTY), true, null);
    }

    private static ObservedCapture unreachable(ClusterName cluster) {
        return new ObservedCapture(new CaptureReport(cluster, new CaptureRecord(CaptureState.RECORDING, 1L, CaptureRoute.PROXY), true, 5L, 60_000,
                OutboxSummary.EMPTY), false, "unreachable");
    }

    private static NodeReports.Entry node(ClusterName cluster, String name, boolean silent) {
        var report = new NodeReport(cluster, name, CaptureState.RECORDING, CaptureRoute.PROXY, true, true, 1L, 1_000L, "kc", null, List.of(), null, 1L);
        return new NodeReports.Entry(report, Instant.EPOCH, 0, silent);
    }

    private static RouteHandover.Unmet unmet(Map<ClusterName, List<NodeReports.Entry>> nodes) {
        return RouteHandover.unmet(RouteHandoverTest::proxy, cluster -> nodes.get(cluster));
    }

    private static RouteHandover.Unmet unmet(Map<ClusterName, ObservedCapture> captures, Map<ClusterName, List<NodeReports.Entry>> nodes) {
        return RouteHandover.unmet(captures::get, cluster -> nodes.get(cluster));
    }

    @Test
    void isMetOnlyWithLiveNodesOnTheProxyRoute() {
        assertTrue(unmet(Map.of(ClusterName.BLUE, List.of(node(ClusterName.BLUE, "b1", false)),
                ClusterName.GREEN, List.of(node(ClusterName.GREEN, "g1", false)))).isEmpty());
    }

    @Test
    void aSilentNodeCannotProveItsRoute() {
        var unmet = unmet(Map.of(ClusterName.BLUE, List.of(node(ClusterName.BLUE, "b1", true)), ClusterName.GREEN, List.of(node(ClusterName.GREEN, "g1", false))));
        assertEquals(List.of("node b1 of cluster BLUE does not report, so its route is unknown"), unmet.routes());
    }

    @Test
    void aClusterWithoutNodeReportsCannotProveItsRoute() {
        var unmet = unmet(Map.of(ClusterName.BLUE, List.of(node(ClusterName.BLUE, "b1", false)), ClusterName.GREEN, List.of()));
        assertEquals(List.of("no node of cluster GREEN has reported, so the route of its nodes is unknown"), unmet.routes());
    }

    @Test
    void anUnreachableCaptureCannotProveItsRouteOrOutboxIsSafe() {
        var captures = Map.of(ClusterName.BLUE, unreachable(ClusterName.BLUE), ClusterName.GREEN, proxy(ClusterName.GREEN));
        var nodes = Map.of(ClusterName.BLUE, List.of(node(ClusterName.BLUE, "b1", false)), ClusterName.GREEN, List.of(node(ClusterName.GREEN, "g1", false)));
        var unmet = unmet(captures, nodes);
        assertEquals(List.of("the capture report of cluster BLUE is not reachable, so its route and outbox are unknown"), unmet.routes());
        assertTrue(unmet.outboxes().isEmpty());
    }
}
