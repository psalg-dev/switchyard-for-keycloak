// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.OutboxStatus.State;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;

class ReplicationSectionTest {

    private static NodeReports.Entry node(String name, CaptureRoute route, boolean configured, Boolean reachable, boolean silent) {
        var report = new NodeReport(ClusterName.BLUE, name, CaptureState.RECORDING, route, configured, reachable, null, 10_000, null, null, List.of(),
                new NodeReport.Facts("1.0.0", "26.7.0", "key", 300L, Map.of(), List.of()), 1);
        return new NodeReports.Entry(report, Instant.now(), 5, silent);
    }

    private static ReplicationSection.Cluster cluster(List<NodeReports.Entry> nodes, OutboxStatus outbox, NodeReports.Incomplete... incomplete) {
        return new ReplicationSection.Cluster(nodes, List.of(), outbox, new NodeReports.DirectTotals(List.of(), List.of(incomplete)));
    }

    private static String render(ReplicationSection.Cluster blue) {
        var clusters = new EnumMap<ClusterName, ReplicationSection.Cluster>(ClusterName.class);
        clusters.put(ClusterName.BLUE, blue);
        return ReplicationSection.html(CaptureRoute.DIRECT, clusters, 100_000);
    }

    private static String row(String html, String header) {
        int start = html.indexOf("<tr><td>BLUE</td>", html.indexOf(header));
        return html.substring(start, html.indexOf("</tr>", start));
    }

    private static final OutboxStatus UNAVAILABLE = new OutboxStatus(State.UNAVAILABLE, null);

    // R-STA-30
    @Test
    void differingNodesShowTheirStatesInsteadOfOneThatIsTrueOfAll() {
        String html = render(cluster(List.of(node("secret-a", CaptureRoute.DIRECT, true, true, false), node("secret-b", CaptureRoute.PROXY, false, null, false),
                node("secret-c", CaptureRoute.DIRECT, true, false, false)), UNAVAILABLE));
        String row = row(html, "<th>Route of its nodes</th>");
        assertTrue(row.contains("<td>mixed: 2 direct, 1 proxy</td>"), row);
        assertTrue(row.contains("<td>mixed: 1 yes, 1 no, 1 not configured</td>"), row);
        assertTrue(html.contains("Chosen route: <strong>direct</strong>"), html);
        assertFalse(html.contains("secret-"), "no node ID");
    }

    @Test
    void oneStateForAllNodesIsShownOnce() {
        String row = row(render(cluster(List.of(node("a", CaptureRoute.PROXY, true, true, false), node("b", CaptureRoute.PROXY, true, true, false)), UNAVAILABLE)),
                "<th>Route of its nodes</th>");
        assertTrue(row.contains("<td>proxy</td><td>yes</td>"), row);
        assertFalse(row.contains("incomplete"), row);
    }

    // R-STA-30
    @Test
    void silentAndMissingNodesAndNoReportsMarkTheStateIncompleteAndNeverCountAStaleNode() {
        String silent = row(render(cluster(List.of(node("a", CaptureRoute.DIRECT, true, true, false), node("b", CaptureRoute.PROXY, true, false, true)), UNAVAILABLE)),
                "<th>Route of its nodes</th>");
        assertTrue(silent.contains("<td>direct<br>incomplete: a node stopped reporting</td><td>yes<br>incomplete: a node stopped reporting</td>"), silent);

        String allSilent = row(render(cluster(List.of(node("b", CaptureRoute.DIRECT, true, true, true)), UNAVAILABLE)), "<th>Route of its nodes</th>");
        assertTrue(allSilent.contains("<td>unknown<br>incomplete: a node stopped reporting</td>"), allSilent);

        String none = row(render(cluster(List.of(), UNAVAILABLE)), "<th>Route of its nodes</th>");
        assertTrue(none.contains("<td>unknown<br>incomplete: no node has reported</td><td>unknown<br>incomplete: no node has reported</td>"), none);

        var missing = new ReplicationSection.Cluster(List.of(node("a", CaptureRoute.DIRECT, true, null, false)),
                List.of(new CacheClusterSummary("kc", 2, 1, false, true, List.of(), List.of("secret-never-reported"), List.of())), UNAVAILABLE,
                new NodeReports.DirectTotals(List.of(), List.of()));
        String html = render(missing);
        assertTrue(row(html, "<th>Route of its nodes</th>").contains("direct<br>incomplete: a node has not reported</td><td>unknown<br>incomplete: a node has not reported"), html);
        assertFalse(html.contains("secret-never-reported"), html);
    }

    // R-STA-31, R-STA-33
    @Test
    void anEmptyUnavailableUnsupportedAndStaleOutboxLookDifferent() {
        String[] header = {"<th>Pending outbox entries</th>"};
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, OutboxSummary.EMPTY))), header[0]).contains("<td>0</td><td>0</td><td>none</td>"));
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, new OutboxSummary(2, 1, 95_000L)))), header[0]).contains("<td>2</td><td>1</td><td>5 s</td>"));
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, new OutboxSummary(2, 0, null)))), header[0]).contains("<td>2</td><td>0</td><td>unknown</td>"));
        assertTrue(row(render(cluster(List.of(), UNAVAILABLE)), header[0]).contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td>"));
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.UNSUPPORTED, null))), header[0]).contains("<td>not supported</td><td>not supported</td><td>not supported</td>"));
        String stale = row(render(cluster(List.of(), new OutboxStatus(State.STALE, new OutboxSummary(2, 1, 95_000L)))), header[0]);
        assertTrue(stale.contains("<td>unavailable, last reported 2</td><td>unavailable, last reported 1</td><td>unavailable, last reported 5 s</td>"), stale);
        String staleEmpty = row(render(cluster(List.of(), new OutboxStatus(State.STALE, OutboxSummary.EMPTY))), header[0]);
        assertTrue(staleEmpty.contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td>"), "a stale zero is not a current zero: " + staleEmpty);
    }

    // R-STA-34
    @Test
    void theDirectTotalsShowTheirCaveatsAndWhyTheyAreIncomplete() {
        var counts = List.of(new DirectSendCounts.Count(DirectSendCounts.Origin.OUTBOX_RELAY, DirectSendCounts.Outcome.TIMEOUT, 4));
        var totals = new NodeReports.DirectTotals(counts, List.of(NodeReports.Incomplete.SILENT_NODES, NodeReports.Incomplete.UNSUPPORTED_NODES,
                NodeReports.Incomplete.CHECKPOINT_LIMIT));
        var clusters = new EnumMap<ClusterName, ReplicationSection.Cluster>(ClusterName.class);
        clusters.put(ClusterName.BLUE, new ReplicationSection.Cluster(List.of(), List.of(), UNAVAILABLE, totals));
        String html = ReplicationSection.html(CaptureRoute.PROXY, clusters, 0);
        assertTrue(html.contains("<td>BLUE</td><td>outbox relay</td><td>0</td><td>0</td><td>4</td><td>0</td><td></td>"), html);
        assertTrue(html.contains("<td>incomplete: a node stopped reporting, a node does not count direct attempts, the proxy no longer tracks new nodes</td>"), html);
        assertTrue(html.contains("miss attempts before a node's first report and after its last one") && html.contains("start again at zero when the proxy restarts"), html);
        assertTrue(html.contains("a timeout does not say whether the peer applied the batch"), html);

        clusters.put(ClusterName.BLUE, new ReplicationSection.Cluster(List.of(), List.of(), UNAVAILABLE, new NodeReports.DirectTotals(counts, List.of())));
        assertTrue(ReplicationSection.html(CaptureRoute.PROXY, clusters, 0).contains("<td>as reported</td>"));
    }
}
