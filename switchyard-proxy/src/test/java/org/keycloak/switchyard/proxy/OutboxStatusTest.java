// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.OutboxStatus.State;
import org.keycloak.switchyard.proxy.common.ObservedCapture;

class OutboxStatusTest {

    private static ObservedCapture observed(boolean reachable, OutboxSummary outbox) {
        return new ObservedCapture(new CaptureReport(ClusterName.BLUE, new CaptureRecord(CaptureState.RECORDING, 1L, null), true, 5L, 1000, outbox), reachable, null);
    }

    // R-STA-31, R-STA-33
    @Test
    void anEmptyOutboxIsNotUnavailableAndAnUnsupportedOneIsNotEmpty() {
        assertEquals(State.REPORTED, OutboxStatus.of(observed(true, OutboxSummary.EMPTY), "26.7.0").state());
        assertEquals(State.REPORTED, OutboxStatus.of(observed(true, new OutboxSummary(1, 0, 5L)), null).state());
        assertEquals(State.UNAVAILABLE, OutboxStatus.of(observed(true, null), "26.7.0").state(), "26.7 and later has an outbox that no node has counted yet");
        assertEquals(State.UNAVAILABLE, OutboxStatus.of(observed(true, null), null).state(), "an unknown release is not known to have none");
        assertEquals(State.UNAVAILABLE, OutboxStatus.of(new ObservedCapture(null, false, "no answer"), "26.8.1").state());
        assertEquals(State.UNSUPPORTED, OutboxStatus.of(observed(true, null), "26.6.4").state());
        assertNull(OutboxStatus.of(observed(true, null), "26.6.4").counts());
    }

    @Test
    void aClusterThatStopsAnsweringKeepsItsLastCountsAsStaleNotCurrent() {
        var stale = OutboxStatus.of(observed(false, new OutboxSummary(2, 1, 5L)), "26.7.0");
        assertEquals(State.STALE, stale.state());
        assertEquals(2, stale.counts().pending());
    }
}
