// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.OutboxSummary;

/**
 * The last report that a cluster answered with, whether its last read succeeded and, when it did not, why, in words an operator can act on.
 */
public record ObservedCapture(CaptureReport report, boolean reachable, String problem) {
    public boolean recording() {
        return reachable && report != null && report.record() != null && report.record().state() == CaptureState.RECORDING;
    }

    /** The last reported counts of the cluster's outbox, {@code null} on Keycloak 26.6 or until the first count (R-PRX-112). */
    public OutboxSummary outbox() {
        return report == null ? null : report.outbox();
    }

    /** Whether the cluster answered and its outbox has an entry, a dead letter included; an outbox that is not reported blocks nothing (R-PRX-112). */
    public boolean outboxNotEmpty() {
        OutboxSummary outbox = outbox();
        return outbox != null && !outbox.isEmpty();
    }
}
