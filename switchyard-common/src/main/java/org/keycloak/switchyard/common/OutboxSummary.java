// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The counts of a cluster's outbox, over all its realms (R-MET-27, R-PRX-112).
 *
 * @param oldestCreatedAt when the oldest entry, pending or dead letter, was written, in epoch milliseconds; {@code null} when there is none
 * @param oldestPendingCreatedAt when the oldest pending entry was written, in epoch milliseconds; {@code null} when there is none
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutboxSummary(long pending, long deadLetters, Long oldestCreatedAt, Long oldestPendingCreatedAt) {

    public static final OutboxSummary EMPTY = new OutboxSummary(0, 0, null, null);

    public OutboxSummary(long pending, long deadLetters, Long oldestCreatedAt) {
        this(pending, deadLetters, oldestCreatedAt, null);
    }

    public boolean isEmpty() {
        return pending == 0 && deadLetters == 0;
    }
}
