// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;

/** What the status shows of the route (R-STA-28). */
class StatusResponseTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode node(CaptureRoute route, boolean peerConfigured, Boolean peerReachable) {
        return mapper.valueToTree(new StatusResponse.Node("a", CaptureState.RECORDING, route, peerConfigured, peerReachable, "kc", null, List.of(), null, false));
    }

    @Test
    void showsTheRouteOfANodeAndWhetherItReachesTheOtherCluster() {
        JsonNode node = node(CaptureRoute.DIRECT, true, true);
        assertEquals("direct", node.path("route").asText());
        assertEquals(true, node.path("peerConfigured").asBoolean());
        assertEquals(true, node.path("peerReachable").asBoolean());
    }

    @Test
    void leavesOutTheReachabilityUntilTheNodeChecked() {
        JsonNode node = node(CaptureRoute.PROXY, true, null);
        assertEquals("proxy", node.path("route").asText());
        assertEquals(true, node.path("peerConfigured").asBoolean());
        assertFalse(node.has("peerReachable"));
    }

    @Test
    void distinguishesAnUnconfiguredPeerFromAnUnreachableOne() {
        JsonNode unconfigured = node(CaptureRoute.PROXY, false, false);
        JsonNode unreachable = node(CaptureRoute.PROXY, true, false);
        assertFalse(unconfigured.path("peerConfigured").asBoolean());
        assertEquals(true, unreachable.path("peerConfigured").asBoolean());
        assertFalse(unconfigured.path("peerReachable").asBoolean());
        assertFalse(unreachable.path("peerReachable").asBoolean());
    }
}
