// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A node's answer on its capture endpoint (R-WIRE-12, R-CAP-5).
 *
 * @param record                the record the node acts on, or {@code SLEEPING} without a stored time while the node sleeps
 * @param stored                whether the node records after a stored capture record; {@code false} while it sleeps (R-CAP-4)
 * @param ageMillis             how long ago the record was stored, by the node's clock; {@code null} without a record
 * @param refreshIntervalMillis how often the node reads the record again at the latest (R-CAP-2)
 * @param outbox                the counts of the cluster's outbox read for this report; {@code null} on Keycloak 26.6, which has no outbox
 *                              table (R-STA-28, R-SPI-93)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CaptureReport(ClusterName cluster, CaptureRecord record, boolean stored, Long ageMillis, long refreshIntervalMillis,
        @JsonInclude(JsonInclude.Include.NON_NULL) OutboxSummary outbox) {

    /** A local report without the outbox's counts. */
    public CaptureReport(ClusterName cluster, CaptureRecord record, boolean stored, Long ageMillis, long refreshIntervalMillis) {
        this(cluster, record, stored, ageMillis, refreshIntervalMillis, null);
    }
}
