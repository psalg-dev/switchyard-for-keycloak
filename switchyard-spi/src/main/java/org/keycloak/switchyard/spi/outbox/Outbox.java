// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.OutboxSummary;

/**
 * The entries of the node's cluster in Keycloak's {@code OUTBOX_ENTRY} table, each method in the session's transaction (R-SPI-72 … R-SPI-87,
 * D-301); {@link NoOutbox} stands in on Keycloak 26.6, which has no table (R-SPI-84).
 */
public interface Outbox {

    /** The snapshot entry's type; a terminal item's entry has the item's type. */
    String SNAPSHOT = "snapshot";

    /** Whether entries are written; {@code false} on Keycloak 26.6, where the extension logs the resync body instead (R-SPI-84). */
    boolean durable();

    /** The owner keys among {@code ownerKeys} that have a pending entry; a dead letter does not count (R-SPI-76, R-SPI-83). */
    Set<String> pendingOwners(KeycloakSession session, Collection<String> ownerKeys);

    /** Inserts each entry as a row of its own and flushes, so a failed write shows here (R-SPI-76, R-SPI-84). */
    void write(KeycloakSession session, List<OutboxEntry.New> entries);

    /**
     * Locks the pending entry that is due first, and every other pending entry of its owner, for a session of its user, and for a user of
     * its sessions, skipping rows that another transaction holds; returns them with the due one first, or none (R-SPI-74, R-SPI-77, R-SPI-80,
     * D-302).
     */
    List<OutboxEntry> claim(KeycloakSession session, Instant now);

    /** Deletes the entries after an acknowledged send (R-SPI-77). */
    void complete(KeycloakSession session, Collection<String> ids);

    /** Counts a failed send and sets the next attempt (R-SPI-80). */
    void retryLater(KeycloakSession session, Collection<String> ids, Instant nextAttemptAt, String error);

    /** Marks the entries as dead letters with the reason (R-SPI-81, R-SPI-82). */
    void deadLetter(KeycloakSession session, Collection<String> ids, String reason);

    /** The counts over all realms (R-MET-27). */
    OutboxSummary summary(KeycloakSession session);

    /** The realm's entries, oldest first, up to {@code max} (R-APL-33). */
    List<OutboxEntry> list(KeycloakSession session, String realmId, int max);

    /**
     * Makes the realm's entries pending again, due at {@code now} and with their time restarted; {@code ids} {@code null} takes every dead
     * letter of the realm; returns the number of entries (R-APL-33).
     */
    int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now);

    /** Deletes the realm's entries; {@code ids} {@code null} takes every dead letter of the realm; returns the number (R-APL-33). */
    int remove(KeycloakSession session, String realmId, Collection<String> ids);

    /** Deletes every entry of the node's cluster, dead letters included, as the capture state becomes {@code SLEEPING} (R-SPI-85). */
    int purge(KeycloakSession session);

    /** Deletes the entries of every other cluster, which a clone inherits, as the node starts (R-SPI-87). */
    int purgeOtherClusters(KeycloakSession session);
}
