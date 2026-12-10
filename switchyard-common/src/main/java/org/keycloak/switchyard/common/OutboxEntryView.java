// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An outbox entry as the administrator's list shows it, never with its payload (R-APL-33).
 *
 * @param entity the entity's owner key, such as {@code user:<id>}
 * @param type {@code snapshot} or the item type of a terminal item
 * @param reason the error of the last failed send, {@code null} before the first
 * @param createdAt when the entry was written or last requeued, in epoch milliseconds
 * @param nextAttemptAt when the relay sends it next, in epoch milliseconds; {@code null} for a dead letter
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutboxEntryView(String id, String realm, String entity, String type, Status status, int attempts, String reason, long createdAt,
        Long nextAttemptAt) {

    public enum Status {
        PENDING,
        DEAD_LETTER
    }
}
