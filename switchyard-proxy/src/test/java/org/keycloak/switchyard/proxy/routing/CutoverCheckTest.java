// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.Blocker;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.StatusCode;

/** The route and the outbox that a cutover refuses for (R-PRX-111, R-PRX-112). */
class CutoverCheckTest {

    private static ObservedCapture observed(ClusterName cluster, CaptureRoute route, OutboxSummary outbox) {
        return new ObservedCapture(new CaptureReport(cluster, new CaptureRecord(CaptureState.RECORDING, 1L, route), true, 5L, 60_000, outbox), true, null);
    }

    private static List<Blocker> refusals(Mode current, Map<ClusterName, ObservedCapture> captures) {
        return CutoverCheck.refusals(current, Mode.GREEN, c -> true, captures::get, c -> List.of());
    }

    @Test
    void refusesACutoverWhileACaptureRecordNamesTheDirectRoute() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.PROXY, OutboxSummary.EMPTY),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.DIRECT, OutboxSummary.EMPTY));
        assertEquals(List.of(new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.GREEN)), refusals(Mode.BLUE, captures));
    }

    @Test
    void acceptsACutoverWhenBothRecordsNameTheProxyRoute() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.PROXY, OutboxSummary.EMPTY),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.PROXY, OutboxSummary.EMPTY));
        assertEquals(List.of(), refusals(Mode.BLUE, captures));
    }

    @Test
    void refusesTheRouteBeforeTheOutboxAndLeavesADrainAlone() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.DIRECT, new OutboxSummary(1, 0, 1L)),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.PROXY, new OutboxSummary(0, 2, 1L)));
        assertEquals(List.of(new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.BLUE), new Blocker(StatusCode.OUTBOX_NOT_EMPTY, ClusterName.BLUE),
                new Blocker(StatusCode.OUTBOX_NOT_EMPTY, ClusterName.GREEN)), refusals(Mode.BLUE, captures));
        assertEquals(List.of(), refusals(Mode.DRAINING_TO_BLUE, captures).stream().filter(b -> b.code() != StatusCode.TRANSITION_NOT_ALLOWED).toList());
    }
}
