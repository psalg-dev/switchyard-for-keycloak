// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.hibernate.LockMode;
import org.hibernate.query.SelectionQuery;
import org.keycloak.common.util.Time;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.jpa.entities.OutboxEntryEntity;
import org.keycloak.models.jpa.entities.OutboxEntryStatus;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.common.OutboxSummary;

/**
 * The outbox on Keycloak's {@code OutboxEntryEntity} with the extension's own queries, on Keycloak 26.7 and later (D-301); its kind names
 * the cluster, so Keycloak's drainer and the other cluster's rows stay apart (R-SPI-86, A-86).
 */
final class JpaOutbox implements Outbox {

    static final String KIND_PREFIX = "switchyard:";
    /** The length of {@code LAST_ERROR}. */
    static final int MAX_ERROR_LENGTH = 2048;

    private final String kind;
    private final List<String> otherKinds;

    JpaOutbox(ClusterName cluster) {
        this.kind = kind(cluster);
        this.otherKinds = Arrays.stream(ClusterName.values()).filter(c -> c != cluster).map(JpaOutbox::kind).toList();
    }

    static String kind(ClusterName cluster) {
        return KIND_PREFIX + cluster.name();
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public Set<String> pendingOwners(KeycloakSession session, Collection<String> ownerKeys) {
        if (ownerKeys.isEmpty()) {
            return Set.of();
        }
        // one query on IDX_OUTBOX_OWNER (kind, owner, status)
        return new HashSet<>(em(session).createQuery("SELECT DISTINCT e.ownerId FROM OutboxEntryEntity e"
                        + " WHERE e.entryKind = :kind AND e.ownerId IN :owners AND e.status = :status", String.class)
                .setParameter("kind", kind)
                .setParameter("owners", Set.copyOf(ownerKeys))
                .setParameter("status", OutboxEntryStatus.PENDING)
                .getResultList());
    }

    @Override
    public void write(KeycloakSession session, List<OutboxEntry.New> entries) {
        EntityManager em = em(session);
        Instant now = Instant.ofEpochMilli(Time.currentTimeMillis());
        for (OutboxEntry.New entry : entries) {
            OutboxEntryEntity row = new OutboxEntryEntity();
            row.setId(UUID.randomUUID().toString());
            row.setEntryKind(kind);
            row.setRealmId(entry.realmId());
            row.setOwnerId(entry.ownerKey());
            row.setContainerId(entry.containerKey());
            // R-SPI-76: a row of its own, as the unique key spans kind, owner and correlation
            row.setCorrelationId(UUID.randomUUID().toString());
            row.setEntryType(entry.type());
            row.setPayload(entry.payload());
            row.setMetadata(entry.metadata());
            row.setStatus(OutboxEntryStatus.PENDING);
            row.setAttempts(0);
            row.setNextAttemptAt(entry.nextAttemptAt() == null ? now : entry.nextAttemptAt());
            row.setLastError(truncate(entry.lastError()));
            row.setCreatedAt(now);
            em.persist(row);
        }
        em.flush();
    }

    @Override
    public List<OutboxEntry> claim(KeycloakSession session, Instant now) {
        EntityManager em = em(session);
        List<OutboxEntryEntity> due = skipLocked(em.createQuery("SELECT e FROM OutboxEntryEntity e"
                        + " WHERE e.entryKind = :kind AND e.status = :status AND e.nextAttemptAt <= :now"
                        + " ORDER BY e.nextAttemptAt, e.createdAt", OutboxEntryEntity.class)
                .setParameter("kind", kind)
                .setParameter("status", OutboxEntryStatus.PENDING)
                .setParameter("now", now)
                .setMaxResults(1))
                .getResultList();
        if (due.isEmpty()) {
            return List.of();
        }
        OutboxEntryEntity first = due.getFirst();
        Set<String> owners = new HashSet<>();
        owners.add(first.getOwnerId());
        if (first.getContainerId() != null) {
            owners.add(first.getContainerId());
        }
        List<OutboxEntry> claimed = new ArrayList<>();
        claimed.add(entry(first));
        skipLocked(em.createQuery("SELECT e FROM OutboxEntryEntity e"
                        + " WHERE e.entryKind = :kind AND (e.ownerId IN :owners OR e.containerId = :owner) AND e.status = :status AND e.id <> :first"
                        + " ORDER BY e.createdAt", OutboxEntryEntity.class)
                .setParameter("kind", kind)
                .setParameter("owners", owners)
                .setParameter("owner", first.getOwnerId())
                .setParameter("status", OutboxEntryStatus.PENDING)
                .setParameter("first", first.getId()))
                .getResultList()
                .forEach(row -> claimed.add(entry(row)));
        return claimed;
    }

    @Override
    public void complete(KeycloakSession session, Collection<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        em(session).createQuery("DELETE FROM OutboxEntryEntity e WHERE e.entryKind = :kind AND e.id IN :ids")
                .setParameter("kind", kind)
                .setParameter("ids", Set.copyOf(ids))
                .executeUpdate();
    }

    @Override
    public void retryLater(KeycloakSession session, Collection<String> ids, Instant nextAttemptAt, String error) {
        if (ids.isEmpty()) {
            return;
        }
        em(session).createQuery("UPDATE OutboxEntryEntity e SET e.attempts = e.attempts + 1, e.nextAttemptAt = :next, e.lastError = :error"
                        + " WHERE e.entryKind = :kind AND e.id IN :ids")
                .setParameter("next", nextAttemptAt)
                .setParameter("error", truncate(error))
                .setParameter("kind", kind)
                .setParameter("ids", Set.copyOf(ids))
                .executeUpdate();
    }

    @Override
    public void deadLetter(KeycloakSession session, Collection<String> ids, String reason) {
        if (ids.isEmpty()) {
            return;
        }
        em(session).createQuery("UPDATE OutboxEntryEntity e SET e.status = :status, e.attempts = e.attempts + 1, e.lastError = :reason"
                        + " WHERE e.entryKind = :kind AND e.id IN :ids")
                .setParameter("status", OutboxEntryStatus.DEAD_LETTER)
                .setParameter("reason", truncate(reason))
                .setParameter("kind", kind)
                .setParameter("ids", Set.copyOf(ids))
                .executeUpdate();
    }

    @Override
    public OutboxSummary summary(KeycloakSession session) {
        long pending = 0;
        long deadLetters = 0;
        Instant oldest = null;
        Instant oldestPending = null;
        for (Object[] row : em(session).createQuery("SELECT e.status, COUNT(e), MIN(e.createdAt) FROM OutboxEntryEntity e"
                        + " WHERE e.entryKind = :kind GROUP BY e.status", Object[].class)
                .setParameter("kind", kind)
                .getResultList()) {
            long count = ((Number) row[1]).longValue();
            if (row[0] == OutboxEntryStatus.PENDING) {
                pending = count;
                oldestPending = (Instant) row[2];
            } else if (row[0] == OutboxEntryStatus.DEAD_LETTER) {
                deadLetters = count;
            } else {
                continue;
            }
            Instant created = (Instant) row[2];
            if (oldest == null || created.isBefore(oldest)) {
                oldest = created;
            }
        }
        return new OutboxSummary(pending, deadLetters, oldest == null ? null : oldest.toEpochMilli(),
                oldestPending == null ? null : oldestPending.toEpochMilli());
    }

    @Override
    public List<OutboxEntry> list(KeycloakSession session, String realmId, int max) {
        return em(session).createQuery("SELECT e FROM OutboxEntryEntity e WHERE e.entryKind = :kind AND e.realmId = :realm"
                        + " AND e.status IN :statuses ORDER BY e.createdAt", OutboxEntryEntity.class)
                .setParameter("kind", kind)
                .setParameter("realm", realmId)
                .setParameter("statuses", Set.of(OutboxEntryStatus.PENDING, OutboxEntryStatus.DEAD_LETTER))
                .setMaxResults(max)
                .getResultStream()
                .map(JpaOutbox::entry)
                .toList();
    }

    @Override
    public int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now) {
        if (ids != null && ids.isEmpty()) {
            return 0;
        }
        var query = em(session).createQuery("UPDATE OutboxEntryEntity e SET e.status = :pending, e.attempts = 0, e.nextAttemptAt = :now,"
                        + " e.createdAt = :now WHERE e.entryKind = :kind AND e.realmId = :realm AND "
                        + (ids == null ? "e.status = :deadLetter" : "e.id IN :ids AND e.status IN :statuses"))
                .setParameter("pending", OutboxEntryStatus.PENDING)
                .setParameter("now", now)
                .setParameter("kind", kind)
                .setParameter("realm", realmId);
        if (ids == null) {
            query.setParameter("deadLetter", OutboxEntryStatus.DEAD_LETTER);
        } else {
            query.setParameter("ids", Set.copyOf(ids)).setParameter("statuses", Set.of(OutboxEntryStatus.PENDING, OutboxEntryStatus.DEAD_LETTER));
        }
        return query.executeUpdate();
    }

    @Override
    public int remove(KeycloakSession session, String realmId, Collection<String> ids) {
        if (ids != null && ids.isEmpty()) {
            return 0;
        }
        var query = em(session).createQuery("DELETE FROM OutboxEntryEntity e WHERE e.entryKind = :kind AND e.realmId = :realm AND "
                        + (ids == null ? "e.status = :deadLetter" : "e.id IN :ids"))
                .setParameter("kind", kind)
                .setParameter("realm", realmId);
        if (ids == null) {
            query.setParameter("deadLetter", OutboxEntryStatus.DEAD_LETTER);
        } else {
            query.setParameter("ids", Set.copyOf(ids));
        }
        return query.executeUpdate();
    }

    @Override
    public int purge(KeycloakSession session) {
        return em(session).createQuery("DELETE FROM OutboxEntryEntity e WHERE e.entryKind = :kind")
                .setParameter("kind", kind)
                .executeUpdate();
    }

    @Override
    public int purgeOtherClusters(KeycloakSession session) {
        return em(session).createQuery("DELETE FROM OutboxEntryEntity e WHERE e.entryKind IN :kinds")
                .setParameter("kinds", otherKinds)
                .executeUpdate();
    }

    // as Keycloak's OutboxStore claims rows; the spike of T-289 showed a held row skipped at once
    private static <T> TypedQuery<T> skipLocked(TypedQuery<T> query) {
        query.unwrap(SelectionQuery.class).setHibernateLockMode(LockMode.UPGRADE_SKIPLOCKED);
        return query;
    }

    private static OutboxEntry entry(OutboxEntryEntity row) {
        OutboxEntryView.Status status = row.getStatus() == OutboxEntryStatus.DEAD_LETTER ? OutboxEntryView.Status.DEAD_LETTER : OutboxEntryView.Status.PENDING;
        return new OutboxEntry(row.getId(), row.getRealmId(), row.getOwnerId(), row.getContainerId(), row.getEntryType(), row.getPayload(),
                row.getMetadata(), status, row.getAttempts(), row.getLastError(), row.getCreatedAt(),
                status == OutboxEntryView.Status.DEAD_LETTER ? null : row.getNextAttemptAt());
    }

    private static String truncate(String value) {
        return value == null || value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
    }

    private static EntityManager em(KeycloakSession session) {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }
}
