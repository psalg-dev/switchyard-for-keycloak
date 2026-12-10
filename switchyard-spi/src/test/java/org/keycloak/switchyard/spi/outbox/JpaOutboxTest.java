// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.jpa.entities.OutboxEntryEntity;
import org.keycloak.models.jpa.entities.OutboxEntryStatus;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.common.OutboxSummary;

/** {@link JpaOutbox} on H2, with the stub mapped as Keycloak 26.8.2 maps its entity; the end-to-end tests run it on PostgreSQL. */
class JpaOutboxTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static SessionFactory factory;

    private final Outbox outbox = new JpaOutbox(ClusterName.GREEN);

    @BeforeAll
    static void start() {
        factory = new Configuration()
                .addResource("org/keycloak/switchyard/spi/outbox/outbox-orm.xml")
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:outbox;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop")
                .buildSessionFactory();
    }

    @AfterAll
    static void stop() {
        factory.close();
    }

    @BeforeEach
    void empty() {
        inTransaction(em -> em.createQuery("DELETE FROM OutboxEntryEntity").executeUpdate());
    }

    @Test
    void pendingOwnersCountsOnlyPendingEntriesOfTheCluster() {
        write(entry("r", OwnerKeys.user("a"), null), entry("r", OwnerKeys.user("a"), null), entry("r", OwnerKeys.user("b"), null));
        deadLetter(OwnerKeys.user("b"));
        row("switchyard:BLUE", OwnerKeys.user("c"), OutboxEntryStatus.PENDING, T0);
        Set<String> pending = inSession(session -> outbox.pendingOwners(session,
                List.of(OwnerKeys.user("a"), OwnerKeys.user("b"), OwnerKeys.user("c"), OwnerKeys.user("d"))));
        assertEquals(Set.of(OwnerKeys.user("a")), pending);
        assertEquals(Set.of(), inSession(session -> outbox.pendingOwners(session, List.of())));
    }

    @Test
    void writeStoresEachEntryAsARowOfItsOwn() {
        write(new OutboxEntry.New("r", OwnerKeys.session("s"), OwnerKeys.user("u"), Outbox.SNAPSHOT, "{\"id\":\"s\"}", "{\"traceparent\":\"x\"}", T0,
                "x".repeat(3000)), entry("r", OwnerKeys.session("s"), OwnerKeys.user("u")));
        List<OutboxEntry> entries = inSession(session -> outbox.list(session, "r", 10));
        assertEquals(2, entries.size());
        OutboxEntry first = entries.stream().filter(e -> e.payload().contains("\"s\"")).findFirst().orElseThrow();
        assertEquals(OwnerKeys.user("u"), first.containerKey());
        assertEquals("{\"traceparent\":\"x\"}", first.metadata());
        assertEquals(T0, first.nextAttemptAt());
        assertEquals(JpaOutbox.MAX_ERROR_LENGTH, first.lastError().length());
        assertEquals(OutboxEntryView.Status.PENDING, first.status());
        assertEquals(0, first.attempts());
    }

    @Test
    void claimTakesTheEntryDueFirstWithTheOthersOfItsOwnerAndOfASessionsUser() {
        String user = OwnerKeys.user("u");
        String session = OwnerKeys.session("s");
        String sessionEntry = row("switchyard:GREEN", session, OutboxEntryStatus.PENDING, T0, user);
        String userEntry = row("switchyard:GREEN", user, OutboxEntryStatus.PENDING, T0.plus(1, ChronoUnit.HOURS));
        String later = row("switchyard:GREEN", session, OutboxEntryStatus.PENDING, T0.plus(2, ChronoUnit.HOURS), user);
        row("switchyard:GREEN", session, OutboxEntryStatus.DEAD_LETTER, T0.minusSeconds(60), user);
        row("switchyard:GREEN", OwnerKeys.user("other"), OutboxEntryStatus.PENDING, T0.plusSeconds(1));
        row("switchyard:BLUE", session, OutboxEntryStatus.PENDING, T0.minusSeconds(60));
        List<OutboxEntry> claimed = inSession(s -> outbox.claim(s, T0.plusSeconds(30)));
        assertEquals(List.of(sessionEntry, userEntry, later), claimed.stream().map(OutboxEntry::id).toList());
        assertEquals(List.of(), inSession(s -> outbox.claim(s, T0.minusSeconds(1))), "nothing due yet");
    }

    // R-SPI-74: a user's entry due first takes its sessions' entries along, so both go in one batch
    @Test
    void claimOfAUsersEntryTakesTheEntriesOfItsSessions() {
        String user = OwnerKeys.user("u");
        String userEntry = row("switchyard:GREEN", user, OutboxEntryStatus.PENDING, T0);
        String sessionEntry = row("switchyard:GREEN", OwnerKeys.session("s"), OutboxEntryStatus.PENDING, T0.plusSeconds(60), user);
        row("switchyard:GREEN", OwnerKeys.session("t"), OutboxEntryStatus.PENDING, T0.plusSeconds(30), OwnerKeys.user("other"));
        List<OutboxEntry> claimed = inSession(s -> outbox.claim(s, T0.plusSeconds(1)));
        assertEquals(List.of(userEntry, sessionEntry), claimed.stream().map(OutboxEntry::id).toList());
    }

    @Test
    void claimSkipsEntriesThatAnotherTransactionHolds() {
        String held = row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.PENDING, T0);
        String free = row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.PENDING, T0.plusSeconds(1));
        EntityManager holder = factory.createEntityManager();
        holder.getTransaction().begin();
        try {
            holder.find(OutboxEntryEntity.class, held, LockModeType.PESSIMISTIC_WRITE);
            assertEquals(List.of(free), inSession(s -> outbox.claim(s, T0.plusSeconds(10))).stream().map(OutboxEntry::id).toList());
        } finally {
            holder.getTransaction().rollback();
            holder.close();
        }
    }

    @Test
    void completeRetryLaterAndDeadLetterChangeOnlyTheGivenEntries() {
        String done = row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.PENDING, T0);
        String retried = row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.PENDING, T0);
        String dead = row("switchyard:GREEN", OwnerKeys.user("c"), OutboxEntryStatus.PENDING, T0);
        inSession(s -> {
            outbox.complete(s, List.of(done));
            outbox.retryLater(s, List.of(retried), T0.plusSeconds(5), "503");
            outbox.deadLetter(s, List.of(dead), "422 invalid");
            return null;
        });
        List<OutboxEntry> entries = inSession(s -> outbox.list(s, "r", 10));
        assertEquals(Set.of(retried, dead), Set.copyOf(entries.stream().map(OutboxEntry::id).toList()));
        OutboxEntry retry = entries.stream().filter(e -> e.id().equals(retried)).findFirst().orElseThrow();
        assertEquals(1, retry.attempts());
        assertEquals(T0.plusSeconds(5), retry.nextAttemptAt());
        assertEquals("503", retry.lastError());
        OutboxEntry letter = entries.stream().filter(e -> e.id().equals(dead)).findFirst().orElseThrow();
        assertEquals(OutboxEntryView.Status.DEAD_LETTER, letter.status());
        assertEquals("422 invalid", letter.lastError());
        assertNull(letter.nextAttemptAt());
        assertNull(letter.view().nextAttemptAt());
    }

    @Test
    void summaryCountsTheClustersEntriesOverAllRealms() {
        assertEquals(OutboxSummary.EMPTY, inSession(outbox::summary));
        row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.PENDING, T0, null, "r", T0.plusSeconds(10));
        row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.PENDING, T0, null, "other", T0.plusSeconds(20));
        row("switchyard:GREEN", OwnerKeys.user("c"), OutboxEntryStatus.DEAD_LETTER, T0, null, "r", T0);
        row("switchyard:BLUE", OwnerKeys.user("d"), OutboxEntryStatus.PENDING, T0, null, "r", T0.minusSeconds(60));
        row("ssf-push", "client", OutboxEntryStatus.PENDING, T0, null, "r", T0.minusSeconds(60));
        assertEquals(new OutboxSummary(2, 1, T0.toEpochMilli(), T0.plusSeconds(10).toEpochMilli()), inSession(outbox::summary));
    }

    @Test
    void summaryFindsPendingMinimumIndependentlyOfDeadLetters() {
        row("switchyard:GREEN", OwnerKeys.user("dead"), OutboxEntryStatus.DEAD_LETTER, T0);
        assertEquals(new OutboxSummary(0, 1, T0.toEpochMilli(), null), inSession(outbox::summary));
        row("switchyard:GREEN", OwnerKeys.user("pending"), OutboxEntryStatus.PENDING, T0.minusSeconds(10));
        assertEquals(new OutboxSummary(1, 1, T0.minusSeconds(10).toEpochMilli(), T0.minusSeconds(10).toEpochMilli()), inSession(outbox::summary));
    }

    @Test
    void listShowsTheRealmsEntriesOldestFirstUpToTheMaximum() {
        String second = row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.PENDING, T0, null, "r", T0.plusSeconds(2));
        String first = row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.DEAD_LETTER, T0, null, "r", T0.plusSeconds(1));
        row("switchyard:GREEN", OwnerKeys.user("c"), OutboxEntryStatus.PENDING, T0, null, "r", T0.plusSeconds(3));
        row("switchyard:GREEN", OwnerKeys.user("d"), OutboxEntryStatus.PENDING, T0, null, "other", T0);
        row("switchyard:BLUE", OwnerKeys.user("e"), OutboxEntryStatus.PENDING, T0, null, "r", T0);
        assertEquals(List.of(first, second), inSession(s -> outbox.list(s, "r", 2)).stream().map(OutboxEntry::id).toList());
    }

    @Test
    void requeueRestartsTheTimeOfTheGivenEntriesOrOfEveryDeadLetter() {
        String a = row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.DEAD_LETTER, T0);
        String b = row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.DEAD_LETTER, T0);
        String pending = row("switchyard:GREEN", OwnerKeys.user("c"), OutboxEntryStatus.PENDING, T0.plusSeconds(600));
        String otherRealm = row("switchyard:GREEN", OwnerKeys.user("d"), OutboxEntryStatus.DEAD_LETTER, T0, null, "other", T0);
        Instant now = T0.plusSeconds(60);
        assertEquals(1, (int) inSession(s -> outbox.requeue(s, "r", List.of(a), now)));
        OutboxEntry requeued = find(a);
        assertEquals(OutboxEntryView.Status.PENDING, requeued.status());
        assertEquals(0, requeued.attempts());
        assertEquals(now, requeued.createdAt());
        assertEquals(now, requeued.nextAttemptAt());
        assertEquals(1, (int) inSession(s -> outbox.requeue(s, "r", null, now)), "every dead letter of the realm, not the pending one");
        assertEquals(OutboxEntryView.Status.PENDING, find(b).status());
        assertEquals(T0.plusSeconds(600), find(pending).nextAttemptAt());
        assertEquals(OutboxEntryView.Status.DEAD_LETTER, inSession(s -> outbox.list(s, "other", 10)).getFirst().status());
        assertEquals(0, (int) inSession(s -> outbox.requeue(s, "r", List.of(), now)));
        assertEquals(otherRealm, inSession(s -> outbox.list(s, "other", 10)).getFirst().id());
    }

    @Test
    void removeDeletesTheGivenEntriesOrEveryDeadLetter() {
        String a = row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.PENDING, T0);
        row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.DEAD_LETTER, T0);
        String pending = row("switchyard:GREEN", OwnerKeys.user("c"), OutboxEntryStatus.PENDING, T0);
        row("switchyard:GREEN", OwnerKeys.user("d"), OutboxEntryStatus.DEAD_LETTER, T0, null, "other", T0);
        assertEquals(1, (int) inSession(s -> outbox.remove(s, "r", List.of(a))));
        assertEquals(1, (int) inSession(s -> outbox.remove(s, "r", null)));
        assertEquals(List.of(pending), inSession(s -> outbox.list(s, "r", 10)).stream().map(OutboxEntry::id).toList());
        assertEquals(1, inSession(s -> outbox.list(s, "other", 10)).size());
    }

    @Test
    void purgeDeletesTheClustersEntriesAndPurgeOtherClustersTheOtherKind() {
        row("switchyard:GREEN", OwnerKeys.user("a"), OutboxEntryStatus.PENDING, T0);
        row("switchyard:GREEN", OwnerKeys.user("b"), OutboxEntryStatus.DEAD_LETTER, T0);
        row("switchyard:BLUE", OwnerKeys.user("c"), OutboxEntryStatus.PENDING, T0);
        row("ssf-push", "client", OutboxEntryStatus.PENDING, T0);
        assertEquals(1, (int) inSession(outbox::purgeOtherClusters));
        assertEquals(2, (int) inSession(outbox::purge));
        assertEquals(List.of("ssf-push"), inTransaction(em -> em.createQuery("SELECT e.entryKind FROM OutboxEntryEntity e", String.class).getResultList()));
    }

    private static OutboxEntry.New entry(String realm, String owner, String container) {
        return new OutboxEntry.New(realm, owner, container, Outbox.SNAPSHOT, "{}", null, null, null);
    }

    private void write(OutboxEntry.New... entries) {
        inSession(session -> {
            outbox.write(session, List.of(entries));
            return null;
        });
    }

    private void deadLetter(String owner) {
        inTransaction(em -> em.createQuery("UPDATE OutboxEntryEntity e SET e.status = :status WHERE e.ownerId = :owner")
                .setParameter("status", OutboxEntryStatus.DEAD_LETTER).setParameter("owner", owner).executeUpdate());
    }

    private OutboxEntry find(String id) {
        return inSession(s -> outbox.list(s, "r", 100)).stream().filter(e -> e.id().equals(id)).findFirst().orElseThrow();
    }

    private static String row(String kind, String owner, OutboxEntryStatus status, Instant next) {
        return row(kind, owner, status, next, null);
    }

    private static String row(String kind, String owner, OutboxEntryStatus status, Instant next, String container) {
        return row(kind, owner, status, next, container, "r", next);
    }

    private static String row(String kind, String owner, OutboxEntryStatus status, Instant next, String container, String realm, Instant created) {
        OutboxEntryEntity row = new OutboxEntryEntity();
        row.setId(UUID.randomUUID().toString());
        row.setEntryKind(kind);
        row.setRealmId(realm);
        row.setOwnerId(owner);
        row.setContainerId(container);
        row.setCorrelationId(UUID.randomUUID().toString());
        row.setEntryType(Outbox.SNAPSHOT);
        row.setPayload("{}");
        row.setStatus(status);
        row.setNextAttemptAt(next);
        row.setCreatedAt(created);
        inTransaction(em -> {
            em.persist(row);
            return null;
        });
        return row.getId();
    }

    private static <T> T inSession(Function<KeycloakSession, T> work) {
        return inTransaction(em -> work.apply(session(em)));
    }

    private static <T> T inTransaction(Function<EntityManager, T> work) {
        EntityManager em = factory.createEntityManager();
        try {
            em.getTransaction().begin();
            T result = work.apply(em);
            em.getTransaction().commit();
            return result;
        } finally {
            if (em.getTransaction().isActive()) {
                em.getTransaction().rollback();
            }
            em.close();
        }
    }

    private static KeycloakSession session(EntityManager em) {
        JpaConnectionProvider jpa = (JpaConnectionProvider) Proxy.newProxyInstance(JpaConnectionProvider.class.getClassLoader(),
                new Class<?>[] {JpaConnectionProvider.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getEntityManager")) {
                        return em;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return (KeycloakSession) Proxy.newProxyInstance(KeycloakSession.class.getClassLoader(), new Class<?>[] {KeycloakSession.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getProvider") && args.length == 1 && args[0] == JpaConnectionProvider.class) {
                        return jpa;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
