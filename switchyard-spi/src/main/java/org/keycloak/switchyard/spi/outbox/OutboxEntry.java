// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.time.Instant;

import org.keycloak.switchyard.common.OutboxEntryView;

/**
 * An outbox entry of the node's cluster as the relay and the administrator's calls read it.
 *
 * @param ownerKey the entity, from {@link OwnerKeys}
 * @param containerKey the owner key of a session's user, {@code null} for other entities
 * @param payload the entity's IDs for a snapshot, the sealed item for a terminal item (R-SPI-75)
 * @param metadata the trace context and the reason of the first failure (R-TRC-9)
 * @param nextAttemptAt {@code null} for a dead letter
 */
public record OutboxEntry(String id, String realmId, String ownerKey, String containerKey, String type, String payload, String metadata,
        OutboxEntryView.Status status, int attempts, String lastError, Instant createdAt, Instant nextAttemptAt) {

    /** The entry without its payload (R-APL-33). */
    public OutboxEntryView view() {
        return new OutboxEntryView(id, realmId, ownerKey, type, status, attempts, lastError, createdAt.toEpochMilli(),
                nextAttemptAt == null ? null : nextAttemptAt.toEpochMilli());
    }

    /**
     * An entry to write.
     *
     * @param nextAttemptAt when the relay may send it first
     * @param lastError why the send failed, {@code null} when the entity had a pending entry
     */
    public record New(String realmId, String ownerKey, String containerKey, String type, String payload, String metadata, Instant nextAttemptAt,
            String lastError) {
    }
}
