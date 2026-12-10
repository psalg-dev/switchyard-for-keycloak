// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.ObservedCapture;

/**
 * What the entry step of a cutover waits for while the route is {@code direct} (R-PRX-111): every capture record and every live node on the proxy route,
 * and the outbox of both clusters empty.
 */
public final class RouteHandover {

    /** What is still missing: the records and nodes not on the proxy route, and the outboxes with entries. */
    public record Unmet(List<String> routes, List<String> outboxes) {

        public boolean isEmpty() {
            return routes.isEmpty() && outboxes.isEmpty();
        }

        public String describe() {
            var parts = new ArrayList<String>(routes);
            parts.addAll(outboxes);
            return String.join("; ", parts);
        }
    }

    private RouteHandover() {
    }

    public static Unmet unmet(Function<ClusterName, ObservedCapture> captures, Function<ClusterName, List<NodeReports.Entry>> nodes) {
        return unmet(CaptureRoute.PROXY, false, captures, nodes);
    }

    /**
     * What is still missing until every capture record and every live node names {@code route}.
     * The entry step's handover ({@code liveOnly} false) also waits for the outboxes and for a silent node, whose route is unknown;
     * the switch between the routes ({@code liveOnly}) waits for the live nodes only, with at least one in each cluster (R-PRX-114).
     */
    public static Unmet unmet(CaptureRoute route, boolean liveOnly, Function<ClusterName, ObservedCapture> captures, Function<ClusterName, List<NodeReports.Entry>> nodes) {
        String wire = route.wireValue();
        var routes = new ArrayList<String>();
        var outboxes = new ArrayList<String>();
        for (ClusterName cluster : ClusterName.values()) {
            ObservedCapture observed = captures.apply(cluster);
            if (!observed.reachable()) {
                routes.add("the capture report of cluster " + cluster + " is not reachable, so its route and outbox are unknown");
            } else if (observed.report() == null || observed.report().record().route() != route) {
                routes.add("the capture record of cluster " + cluster + " does not name the route " + wire + " yet");
            }
            List<NodeReports.Entry> entries = nodes.apply(cluster);
            if (entries.isEmpty()) {
                routes.add("no node of cluster " + cluster + " has reported, so the route of its nodes is unknown");
            } else if (liveOnly && entries.stream().allMatch(NodeReports.Entry::silent)) {
                routes.add("no node of cluster " + cluster + " reports, so the route of its nodes is unknown");
            }
            for (NodeReports.Entry entry : entries) {
                if (entry.silent()) {
                    if (!liveOnly) {
                        routes.add("node " + entry.report().nodeName() + " of cluster " + cluster + " does not report, so its route is unknown");
                    }
                } else if (entry.report().route() != route) {
                    routes.add("node " + entry.report().nodeName() + " of cluster " + cluster + " still reports the route " + entry.report().route().wireValue());
                }
            }
            if (!liveOnly && observed.reachable() && observed.outboxNotEmpty()) {
                OutboxSummary outbox = observed.outbox();
                outboxes.add("the outbox of cluster " + cluster + " has " + outbox.pending() + " pending " + (outbox.pending() == 1 ? "entry" : "entries")
                        + " and " + outbox.deadLetters() + " dead " + (outbox.deadLetters() == 1 ? "letter" : "letters"));
            }
        }
        return new Unmet(routes, outboxes);
    }
}
