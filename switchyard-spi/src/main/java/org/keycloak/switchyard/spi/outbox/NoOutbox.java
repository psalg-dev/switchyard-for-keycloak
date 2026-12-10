// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.OutboxSummary;

/** The outbox of Keycloak 26.6, which has no {@code OUTBOX_ENTRY} table: it holds nothing, and the extension logs instead (R-SPI-84). */
public final class NoOutbox implements Outbox {

    public static final NoOutbox INSTANCE = new NoOutbox();

    private NoOutbox() {
    }

    @Override
    public boolean durable() {
        return false;
    }

    @Override
    public Set<String> pendingOwners(KeycloakSession session, Collection<String> ownerKeys) {
        return Set.of();
    }

    @Override
    public void write(KeycloakSession session, List<OutboxEntry.New> entries) {
        throw new UnsupportedOperationException("this Keycloak version has no outbox table");
    }

    @Override
    public List<OutboxEntry> claim(KeycloakSession session, Instant now) {
        return List.of();
    }

    @Override
    public void complete(KeycloakSession session, Collection<String> ids) {
    }

    @Override
    public void retryLater(KeycloakSession session, Collection<String> ids, Instant nextAttemptAt, String error) {
    }

    @Override
    public void deadLetter(KeycloakSession session, Collection<String> ids, String reason) {
    }

    @Override
    public OutboxSummary summary(KeycloakSession session) {
        return OutboxSummary.EMPTY;
    }

    @Override
    public List<OutboxEntry> list(KeycloakSession session, String realmId, int max) {
        return List.of();
    }

    @Override
    public int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now) {
        return 0;
    }

    @Override
    public int remove(KeycloakSession session, String realmId, Collection<String> ids) {
        return 0;
    }

    @Override
    public int purge(KeycloakSession session) {
        return 0;
    }

    @Override
    public int purgeOtherClusters(KeycloakSession session) {
        return 0;
    }
}
