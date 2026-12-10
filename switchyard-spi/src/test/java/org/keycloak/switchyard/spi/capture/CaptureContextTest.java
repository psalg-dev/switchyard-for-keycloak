// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.common.Version;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.UserSessionProvider;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.storage.DatastoreProvider;
import org.keycloak.storage.datastore.DefaultDatastoreProvider;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.util.TokenUtil;

/**
 * A batch is dropped when the triggering transaction rolls back (R-SPI-11), the guard's retries, timeout and missing
 * rows decide the {@code unguarded} flag (R-SPI-29 … R-SPI-31), a user without a local copy gets no {@code USER_UPSERT}
 * (R-SPI-24), and a delete drops the user's other items (R-SPI-19).
 * Keycloak gives no way to roll back a successful login from outside, so this runs the transaction hooks directly, and the
 * guard runs in the triggering session with a lock that the test controls.
 */
class CaptureContextTest {

    private final AtomicInteger received = new AtomicInteger();
    private final AtomicReference<byte[]> lastBody = new AtomicReference<>();
    private final AtomicReference<String> applyBy = new AtomicReference<>();
    private final AtomicReference<String> requestPath = new AtomicReference<>();
    private final AtomicInteger lockFailures = new AtomicInteger();
    private final AtomicInteger lockedRows = new AtomicInteger(1);
    private final AtomicInteger attempts = new AtomicInteger();
    private volatile boolean sessionRowsGone;
    private final Set<String> federatedRows = new HashSet<>();
    private HttpServer ingestion;
    private Dispatcher dispatcher;
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger delayMillis = new AtomicInteger();
    private final AtomicBoolean rollbackOnly = new AtomicBoolean();
    private final FakeOutbox outbox = new FakeOutbox();

    // R-SPI-84: not durable unless a test says so, as on Keycloak 26.6
    private static final class FakeOutbox implements Outbox {
        volatile boolean durable;
        final Set<String> pending = new HashSet<>();
        final List<Set<String>> asked = new ArrayList<>();
        final List<OutboxEntry.New> written = new ArrayList<>();
        volatile RuntimeException failWrite;

        @Override
        public boolean durable() {
            return durable;
        }

        @Override
        public Set<String> pendingOwners(KeycloakSession session, Collection<String> ownerKeys) {
            asked.add(Set.copyOf(ownerKeys));
            return ownerKeys.stream().filter(pending::contains).collect(Collectors.toSet());
        }

        @Override
        public void write(KeycloakSession session, List<OutboxEntry.New> entries) {
            if (failWrite != null) {
                throw failWrite;
            }
            written.addAll(entries);
        }

        @Override
        public List<OutboxEntry> claim(KeycloakSession session, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void complete(KeycloakSession session, Collection<String> ids) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void retryLater(KeycloakSession session, Collection<String> ids, Instant nextAttemptAt, String error) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deadLetter(KeycloakSession session, Collection<String> ids, String reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutboxSummary summary(KeycloakSession session) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<OutboxEntry> list(KeycloakSession session, String realmId, int max) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int remove(KeycloakSession session, String realmId, Collection<String> ids) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int purge(KeycloakSession session) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int purgeOtherClusters(KeycloakSession session) {
            throw new UnsupportedOperationException();
        }
    }

    private final class FakeGuard extends Guard {

        @Override
        void transaction(KeycloakSession origin, String realmId, Job job) {
            job.run(origin, origin.realms().getRealm(realmId));
        }

        @Override
        boolean federatedUser(KeycloakSession session, String realmId, String userId) {
            return federatedRows.contains(userId);
        }

        @Override
        Rows lock(KeycloakSession session, List<String> users, List<String> sessions) {
            attempts.incrementAndGet();
            if (lockFailures.getAndDecrement() > 0) {
                throw new LockFailed(new IllegalStateException("held"));
            }
            if (lockedRows.get() == 0) {
                return new Rows(Set.of(), Set.of());
            }
            Set<String> sessionRows = new HashSet<>();
            if (!sessionRowsGone) {
                sessions.forEach(id -> {
                    sessionRows.add(Rows.key(id, false));
                    sessionRows.add(Rows.key(id, true));
                });
            }
            return new Rows(Set.copyOf(users), sessionRows);
        }
    }

    @BeforeEach
    void start() throws IOException {
        ingestion = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ingestion.createContext("/", exchange -> {
            lastBody.set(exchange.getRequestBody().readAllBytes());
            received.incrementAndGet();
            applyBy.set(exchange.getRequestHeaders().getFirst("Switchyard-Apply-By"));
            requestPath.set(exchange.getRequestURI().getPath());
            try {
                Thread.sleep(delayMillis.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(status.get(), -1);
            exchange.close();
        });
        ingestion.start();
        dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + ingestion.getAddress().getPort()), "a-shared-secret-of-at-least-32-bytes", Duration.ofMillis(500),
                SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME,
                URI.create("http://127.0.0.1:" + ingestion.getAddress().getPort()), SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW),
                new FakeGuard(), outbox);
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L));
        dispatcher.metrics(SwitchyardMetrics.of(registry));
    }

    @AfterEach
    void stop() {
        ingestion.stop(0);
    }

    @Test
    void rollbackDropsTheBatch() {
        Transaction rolledBack = logout();
        rolledBack.afterCompletion.forEach(KeycloakTransaction::rollback);
        assertEquals(0, received.get());
        assertEquals(0, attempts.get(), "no lock taken");
    }

    // D-62: the capture reads sessions only after Keycloak has written them in its own after-completion step
    @Test
    void captureCommitsAfterKeycloaksSessionWrites() {
        Transaction transaction = logout();
        assertEquals(2, transaction.afterCompletion.size());
        assertSame(SESSION_WRITES, transaction.afterCompletion.get(0));
    }

    @Test
    void commitSendsTheBatchUnderTheLock() throws IOException {
        Transaction committed = logout();
        committed.afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(1, received.get());
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of("user-1"), batch.userIds());
        assertEquals(List.of("session-1"), batch.sessionIds());
        assertNull(batch.unguarded());
        assertEquals(Version.VERSION, batch.sourceVersion(), "R-SPI-45, also for resync batches, which the same builder makes");
        // R-MET-3, R-MET-7
        assertEquals(batch.items().size(), registry.find("switchyard.capture.items").tag("state", "RECORDING").counters().stream()
                .mapToDouble(Counter::count).sum());
        assertEquals(1, registry.get("switchyard.capture.items").tag("type", "SESSION_LOGOUT").tag("state", "RECORDING").counter().count());
        assertEquals(1, registry.get("switchyard.guard.lock.wait").timer().count());
    }

    @Test
    void heldLockIsRetriedUntilItIsReleased() throws IOException {
        lockFailures.set(3);
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(4, attempts.get());
        assertNull(new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class).unguarded());
        assertEquals(0, dispatcher.guardTimeouts());
    }

    @Test
    void lockHeldPastTheDispatchTimeoutSendsUnguarded() throws IOException {
        lockFailures.set(Integer.MAX_VALUE);
        long start = System.nanoTime();
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofMillis(500)) >= 0, "retried until the timeout");
        assertTrue(attempts.get() > 2, "retried");
        assertEquals(1, received.get());
        assertEquals(true, new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class).unguarded());
        assertEquals(1, dispatcher.guardTimeouts());
        // R-MET-7: one wait over all attempts, until the deadline
        Timer wait = registry.get("switchyard.guard.lock.wait").timer();
        assertEquals(1, wait.count());
        assertTrue(wait.totalTime(TimeUnit.MILLISECONDS) >= 450, String.valueOf(wait.totalTime(TimeUnit.MILLISECONDS)));
    }

    @Test
    void batchWithoutStoredRowsIsSentUnguarded() throws IOException {
        lockedRows.set(0);
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(true, new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class).unguarded());
        assertEquals(1, dispatcher.sentWithoutRows());
        assertEquals(0, dispatcher.guardTimeouts());
    }

    // R-SPI-72: in the guard's transaction, one entry per entity, the terminal item sealed with its header
    @ParameterizedTest
    @ValueSource(strings = {"rejected", "failed", "timeout"})
    void failedSendWritesEntriesUnderTheLock(String failure) throws IOException {
        outbox.durable = true;
        switch (failure) {
            case "rejected" -> status.set(503);
            case "timeout" -> delayMillis.set(700);
            default -> ingestion.stop(0);
        }
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(1, attempts.get(), "under the lock");
        assertEquals(1, outbox.written.size());
        OutboxEntry.New entry = outbox.written.get(0);
        assertEquals("realm-1", entry.realmId());
        assertEquals(OwnerKeys.session("session-1"), entry.ownerKey());
        assertEquals(OwnerKeys.user("user-1"), entry.containerKey(), "R-SPI-74");
        assertEquals(SessionLogout.TYPE, entry.type());
        OutboxEntries.Sealed sealed = new ObjectMapper().readValue(entry.payload(), OutboxEntries.Sealed.class);
        assertEquals("test", sealed.realm());
        SwitchyardBatch batch = new SwitchyardBatch(sealed.schemaVersion(), UUID.randomUUID(), ClusterName.BLUE, sealed.sourceVersion(), sealed.keyId(),
                sealed.realm(), 0L, List.of("user-1"), List.of("session-1"), null, List.of(sealed.item()), null, null);
        assertEquals(List.of(new SessionLogout("session-1", "user-1")), items(batch), "R-SPI-75: opens with the header it keeps");
        assertNotNull(entry.lastError());
        assertTrue(entry.metadata().contains(entry.lastError().substring(0, 10)), entry.metadata());
        assertEquals(1, dispatcher.dispatchFailures());
        assertEquals(0, dispatcher.outboxFailures());
        assertFalse(rollbackOnly.get());
    }

    @Test
    void directTimeoutWritesTheEntryAfterApplyByAndItsFenceMargin() {
        outbox.durable = true;
        delayMillis.set(700);
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT));

        logout().afterCompletion.forEach(KeycloakTransaction::commit);

        OutboxEntry.New entry = outbox.written.getFirst();
        assertTrue(received.get() > 0);
        assertEquals("/realms/test/switchyard/apply", requestPath.get());
        assertEquals(Instant.ofEpochMilli(Long.parseLong(applyBy.get())).plus(Dispatcher.DIRECT_APPLY_FENCE_MARGIN), entry.nextAttemptAt());
        assertTrue(entry.nextAttemptAt().isAfter(Instant.ofEpochMilli(System.currentTimeMillis())));
    }

    @Test
    void sentBatchWritesNoEntryAndAsksForTheSessionsUser() {
        outbox.durable = true;
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(1, received.get());
        assertTrue(outbox.written.isEmpty());
        assertEquals(List.of(Set.of(OwnerKeys.session("session-1"), OwnerKeys.user("user-1"))), outbox.asked, "R-SPI-76");
    }

    // R-SPI-76: the user of a session holds the session's batch back
    @Test
    void pendingEntryOfTheSessionsUserTurnsTheBatchIntoEntries() {
        outbox.durable = true;
        outbox.pending.add(OwnerKeys.user("user-1"));
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(0, received.get(), "not sent");
        assertEquals(1, outbox.written.size());
        assertEquals(OwnerKeys.session("session-1"), outbox.written.get(0).ownerKey());
        assertEquals(0, dispatcher.dispatchFailures());
    }

    // R-SPI-72: on Keycloak 26.7 and later, a batch whose lock another transaction holds is not sent without it
    @Test
    void lockHeldPastTheDispatchTimeoutWritesEntries() {
        outbox.durable = true;
        lockFailures.set(Integer.MAX_VALUE);
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(0, received.get(), "not sent unguarded");
        assertEquals(1, outbox.written.size());
        assertEquals(1, dispatcher.guardTimeouts());
        assertTrue(outbox.asked.isEmpty(), "entries anyway");
    }

    // R-SPI-84: an entry that cannot be written leaves the log line, and the guard's transaction rolls back
    @Test
    void failedWriteLogsTheResyncBody() {
        outbox.durable = true;
        outbox.failWrite = new IllegalStateException("no table");
        status.set(503);
        logout().afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(1, dispatcher.outboxFailures());
        assertTrue(rollbackOnly.get());
        assertEquals(0, dispatcher.captureFailures());
    }

    // R-SPI-73: a snapshot names its entity and holds no state
    @Test
    void snapshotEntriesNameTheEntity() throws IOException {
        outbox.durable = true;
        status.set(503);
        UserModel user = stub(UserModel.class, (name, args) -> name.equals("getId") ? "user-2" : null);
        UserSessionModel userSession = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> "session-2";
            case "getUser" -> user;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) -> name.equals("getUserSession") ? userSession : null);
        SessionHandler users = localUsers(new ArrayList<>());
        record(EventType.LOGIN, "user-2", "session-2", (session, name, args) -> name.equals("sessions") ? sessions : users.handle(session, name, args))
                .afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(1, outbox.written.size());
        OutboxEntry.New entry = outbox.written.get(0);
        assertEquals(Outbox.SNAPSHOT, entry.type());
        assertEquals(new OutboxEntries.Snapshot("user-2", "session-2", null), new ObjectMapper().readValue(entry.payload(), OutboxEntries.Snapshot.class));
    }

    // R-SPI-1, D-100: the wrapped providers capture the user's changes, so a login or refresh sends only its session
    @ParameterizedTest
    @EnumSource(value = EventType.class, names = {"LOGIN", "CODE_TO_TOKEN", "REFRESH_TOKEN"})
    void loginOrRefreshSendsItsSessionAndNoUser(EventType type) throws IOException {
        UserModel user = stub(UserModel.class, (name, args) -> name.equals("getId") ? "user-2" : null);
        UserSessionModel userSession = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> "session-2";
            case "getUser" -> user;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) -> name.equals("getUserSession") ? userSession : null);
        List<String> read = new ArrayList<>();
        SessionHandler users = localUsers(read);
        Transaction committed = record(type, "user-2", "session-2", (session, name, args) -> name.equals("sessions") ? sessions : users.handle(session, name, args));
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        assertEquals(1, received.get());
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(1, items(batch).size());
        assertInstanceOf(SessionSync.class, items(batch).get(0));
        assertEquals(List.of("user-2"), batch.userIds());
        assertEquals(List.of(), read, "the user is not read");
    }

    // R-SPI-20, D-100: an admin event on a user adds its logout; the wrapped providers capture the user's changes
    @Test
    void adminEventsOnAUserSendOnlyTheLogout() throws IOException {
        Transaction committed = new Transaction(new ArrayList<>());
        KeycloakSession session = session(committed, (self, name, args) -> {
            throw new UnsupportedOperationException(name);
        });
        for (String path : List.of("users/user-1", "users/user-1/role-mappings/realm", "users/user-1/logout")) {
            AdminEvent event = new AdminEvent();
            event.setRealmId("realm-1");
            event.setResourceType(path.endsWith("realm") ? ResourceType.REALM_ROLE_MAPPING : ResourceType.USER);
            event.setOperationType(path.endsWith("logout") ? OperationType.ACTION : OperationType.UPDATE);
            event.setResourcePath(path);
            CaptureContext.record(session, dispatcher, event);
        }
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of(new UserLogout("user-1")), items(batch));
    }

    // D-112, R-SPI-24: a local row gives a USER_UPSERT, a federated user row a FEDERATED_USER_UPSERT, neither no user item
    @Test
    void rowsOfTheUserChooseItsItem() throws IOException {
        federatedRows.add("f:component-1:fred");
        UserModel local = stub(UserModel.class, (name, args) -> switch (name) {
            case "getId" -> "user-1";
            case "getUsername" -> "alice";
            case "getAttributes" -> Map.of();
            case "credentialManager" -> stub(SubjectCredentialManager.class, (n, a) -> Stream.empty());
            default -> name.endsWith("Stream") ? Stream.empty() : null;
        });
        UserProvider localUsers = stub(UserProvider.class, (name, args) -> switch (name) {
            case "getUserById" -> "user-1".equals(args[1]) ? local : null;
            default -> name.endsWith("Stream") ? Stream.empty() : null;
        });
        MultivaluedHashMap<String, String> attributes = new MultivaluedHashMap<>();
        attributes.add("firstName", "Fred");
        UserFederatedStorageProvider federated = stub(UserFederatedStorageProvider.class, (name, args) -> {
            if (!"f:component-1:fred".equals(args[0] instanceof String id ? id : args[1])) {
                throw new AssertionError("read of another user: " + name);
            }
            return name.equals("getAttributes") ? attributes : name.endsWith("Stream") ? Stream.empty() : null;
        });
        Transaction transaction = new Transaction(new ArrayList<>());
        KeycloakSession session = session(transaction, (self, name, args) -> switch (name) {
            case "getProvider" -> args[0] == DatastoreProvider.class ? new DefaultDatastoreProvider(null, self)
                    : args[0] == UserProvider.class ? localUsers
                    : args[0] == UserFederatedStorageProvider.class ? federated : null;
            case "users" -> localUsers;
            default -> throw new UnsupportedOperationException(name);
        });
        RealmModel realm = stub(RealmModel.class, (name, args) -> name.equals("getId") ? "realm-1" : null);
        for (String userId : List.of("f:component-1:fiona", "f:component-1:fred", "user-1", "user-gone")) {
            CaptureContext.userWritten(session, dispatcher, realm, userId, false);
        }
        transaction.afterCompletion.forEach(KeycloakTransaction::commit);

        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of("f:component-1:fred", "user-1"), batch.userIds());
        FederatedUserUpsert fred = assertInstanceOf(FederatedUserUpsert.class, items(batch).get(0));
        assertEquals("component-1", fred.federationLink());
        assertEquals(Map.of("firstName", List.of("Fred")), fred.attributes());
        assertEquals("alice", assertInstanceOf(UserUpsert.class, items(batch).get(1)).username());
    }

    @Test
    void sessionWithoutARowUnderTheLockIsDroppedEvenIfTheCacheStillHasIt() {
        sessionRowsGone = true;
        UserModel user = stub(UserModel.class, (name, args) -> name.equals("getId") ? "user-2" : null);
        UserSessionModel cached = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> "session-2";
            case "getUser" -> user;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) -> name.equals("getUserSession") ? cached : null);
        UserProvider localUsers = stub(UserProvider.class, (name, args) -> null);
        Transaction committed = record(EventType.REFRESH_TOKEN, "user-2", "session-2", (session, name, args) -> switch (name) {
            case "getProvider" -> args[0] == DatastoreProvider.class ? new DefaultDatastoreProvider(null, session)
                    : args[0] == UserProvider.class ? localUsers : null;
            case "sessions" -> sessions;
            default -> throw new UnsupportedOperationException(name);
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        assertEquals(1, attempts.get());
        assertEquals(0, received.get(), "the other node's logout removed the row, so the refresh sends nothing");
    }

    @Test
    void singleUseWritesKeepTheLastStatePerKeyAndSkipLocalRecords() throws IOException {
        long before = System.currentTimeMillis();
        Transaction committed = singleUse(session -> {
            // D-51: 26.8.2 adds the realm ID to the key of a pushed authorization request, which the wire leaves out
            CaptureContext.singleUsePut(session, dispatcher, "par:realm-1:a", 60, Map.of("x", "1"));
            CaptureContext.singleUseReplace(session, dispatcher, "par:a", Map.of("x", "2"));
            CaptureContext.singleUsePutIfAbsent(session, dispatcher, "dev:b", 30);
            CaptureContext.singleUseReplace(session, dispatcher, "dev:c", Map.of("y", "1"));
            CaptureContext.singleUsePut(session, dispatcher, "rm:d", 30, Map.of());
            CaptureContext.singleUseRemove(session, dispatcher, "rm:d");
            CaptureContext.singleUsePut(session, dispatcher, "code:e", 30, Map.of("z", "1"));
            CaptureContext.singleUseRemove(session, dispatcher, "refreshLock:f");
            // D-40: 26.6.4 revokes in the single-use store; 26.8.2 without stateless does so through both wrappers
            CaptureContext.singleUsePut(session, dispatcher, "token-g.revoked", 30, Map.of());
            CaptureContext.revokedToken(session, dispatcher, "token-h", 40);
            CaptureContext.singleUsePutIfAbsent(session, dispatcher, "token-h.revoked", 40);
            CaptureContext.singleUseRemove(session, dispatcher, "token-h.revoked");
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        assertEquals(0, attempts.get(), "single-use records name no user or session");
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(null, batch.unguarded());
        assertEquals(6, items(batch).size());
        SingleUsePut par = (SingleUsePut) items(batch).get(0);
        assertEquals("par:a", par.key());
        assertEquals(Map.of("x", "2"), par.notes());
        assertTrue(par.expiresAt() >= before + 60_000 && par.expiresAt() <= System.currentTimeMillis() + 60_000, "the put's expiry stays");
        SingleUsePut device = (SingleUsePut) items(batch).get(1);
        assertEquals(null, device.notes());
        assertTrue(device.expiresAt() >= before + 30_000);
        assertEquals(new SingleUsePut("dev:c", null, Map.of("y", "1")), items(batch).get(2));
        assertEquals(new SingleUseRemove("rm:d"), items(batch).get(3));
        TokenRevoke g = (TokenRevoke) items(batch).get(4);
        assertEquals("token-g", g.tokenId());
        assertTrue(g.expiresAt() >= before + 30_000);
        assertEquals("token-h", ((TokenRevoke) items(batch).get(5)).tokenId(), "one item per token ID");
        assertEquals(List.of(SingleUseKeys.hash("par:a"), SingleUseKeys.hash("dev:b"), SingleUseKeys.hash("dev:c"), SingleUseKeys.hash("rm:d"),
                        SingleUseKeys.revokedTokenHash("token-g"), SingleUseKeys.revokedTokenHash("token-h")),
                batch.singleUseKeys());
        assertFalse(new String(lastBody.get(), StandardCharsets.UTF_8).contains("code:e"));
    }

    // R-SPI-44, D-52: putIfAbsent, replace and remove take effect at once, and put only at the commit
    @Test
    void rollbackSendsTheWritesThatKeycloakAppliedAtOnce() throws IOException {
        long before = System.currentTimeMillis();
        Transaction rolledBack = singleUse(session -> {
            CaptureContext.singleUsePut(session, dispatcher, "p:a", 60, Map.of("x", "1"));
            CaptureContext.singleUsePutIfAbsent(session, dispatcher, "p:b", 30);
            CaptureContext.singleUseReplace(session, dispatcher, "p:b", Map.of("x", "2"));
            CaptureContext.singleUsePut(session, dispatcher, "p:c", 60, Map.of("x", "3"));
            CaptureContext.singleUseReplace(session, dispatcher, "p:c", Map.of("x", "4"));
            CaptureContext.singleUseRemove(session, dispatcher, "p:d");
            // JPA stores a revocation in the transaction, the single-use store at once
            CaptureContext.revokedToken(session, dispatcher, "t-jpa", 30);
            CaptureContext.singleUsePutIfAbsent(session, dispatcher, "t-cache.revoked", 30);
        });
        rolledBack.afterCompletion.forEach(KeycloakTransaction::rollback);

        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(4, items(batch).size());
        SingleUsePut ifAbsent = (SingleUsePut) items(batch).get(0);
        assertEquals("p:b", ifAbsent.key());
        assertEquals(Map.of("x", "2"), ifAbsent.notes());
        assertTrue(ifAbsent.expiresAt() >= before + 30_000, "the replace keeps the expiry of putIfAbsent");
        assertEquals(new SingleUsePut("p:c", null, Map.of("x", "4")), items(batch).get(1), "the put is gone, the replace remains");
        assertEquals(new SingleUseRemove("p:d"), items(batch).get(2));
        assertEquals("t-cache", ((TokenRevoke) items(batch).get(3)).tokenId());
    }

    // Single-use writes in a transaction whose context has the realm realm-1.
    private Transaction singleUse(Consumer<KeycloakSession> writes) {
        RealmModel contextRealm = stub(RealmModel.class, (name, args) -> name.equals("getId") ? "realm-1" : null);
        KeycloakContext context = stub(KeycloakContext.class, (name, args) -> name.equals("getRealm") ? contextRealm : null);
        return record(null, null, null, (session, name, args) -> switch (name) {
            case "getContext" -> context;
            default -> throw new UnsupportedOperationException(name);
        }, writes);
    }

    @Test
    void deleteDropsTheUsersOtherItems() throws IOException {
        Transaction committed = record(EventType.LOGOUT, "user-1", "session-1", (session, name, args) -> {
            throw new UnsupportedOperationException(name);
        }, session -> {
            RealmModel realm = stub(RealmModel.class, (name, args) -> name.equals("getId") ? "realm-1" : null);
            CaptureContext.userWritten(session, dispatcher, realm, "user-1", true);
            CaptureContext.userWritten(session, dispatcher, realm, "user-1", false);
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of(new UserDelete("user-1")), items(batch));
        assertEquals(List.of(), batch.sessionIds());
    }

    // R-MET-3, D-216: asleep, the hooks record only keys, and the commit counts per type after the merge, without a read, guard or send
    @Test
    void asleepWithMetricsCountsWhatRecordingWouldSend() {
        dispatcher.capture().update(null);
        RealmModel realm = stub(RealmModel.class, (name, args) -> name.equals("getId") ? "realm-1" : null);
        KeycloakContext context = stub(KeycloakContext.class, (name, args) -> name.equals("getRealm") ? realm : null);
        Transaction committed = record(EventType.LOGIN, "user-1", "session-1", (session, name, args) -> switch (name) {
            case "getContext" -> context;
            default -> throw new UnsupportedOperationException(name);
        }, session -> {
            CaptureContext.userWritten(session, dispatcher, realm, "user-1", false);
            CaptureContext.userWritten(session, dispatcher, realm, "user-1", false);
            CaptureContext.userWritten(session, dispatcher, realm, "f:component-1:fred", false);
            CaptureContext.userWritten(session, dispatcher, realm, "user-gone", true);
            CaptureContext.userWritten(session, dispatcher, realm, "user-gone", false);
            CaptureContext.singleUsePut(session, dispatcher, "p:a", 60, Map.of("x", "1"));
            CaptureContext.singleUseReplace(session, dispatcher, "p:a", Map.of("x", "2"));
            CaptureContext.singleUsePut(session, dispatcher, "code:e", 30, Map.of());
            CaptureContext.eventStored(session, dispatcher, loginError());
            AdminEvent removal = new AdminEvent();
            removal.setRealmId("realm-1");
            removal.setResourceType(ResourceType.USER_SESSION);
            removal.setOperationType(OperationType.DELETE);
            removal.setResourcePath("sessions/session-2");
            CaptureContext.record(session, dispatcher, removal);
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        assertEquals(0, attempts.get(), "no guard");
        assertEquals(0, received.get(), "no send");
        assertEquals(Map.of("SESSION_SYNC", 1.0, "USER_UPSERT", 1.0, "FEDERATED_USER_UPSERT", 1.0, "USER_DELETE", 1.0, "SINGLE_USE_PUT", 1.0,
                "STORED_EVENT", 1.0, "SESSION_LOGOUT", 1.0), counted(CaptureState.SLEEPING));
        assertEquals(Map.of(), counted(CaptureState.RECORDING));
    }

    // R-CAP-3, D-75: asleep without metrics, the hooks return at once
    @Test
    void asleepWithoutMetricsRecordsNothing() {
        dispatcher.capture().update(null);
        dispatcher.metrics(SwitchyardMetrics.NONE);
        Transaction transaction = logout();
        assertEquals(List.of(), transaction.afterCompletion, "no context enlisted");
    }

    private Map<String, Double> counted(CaptureState state) {
        Map<String, Double> counts = new HashMap<>();
        registry.find("switchyard.capture.items").tag("state", state.name()).counters().stream().filter(counter -> counter.count() > 0)
                .forEach(counter -> counts.put(counter.getId().getTag("type"), counter.count()));
        return counts;
    }

    @Test
    void removalWithoutAStoredRowDeclaresOnlyTheSession() throws IOException {
        UserSessionPersisterProvider persister = stub(UserSessionPersisterProvider.class, (name, args) -> null);
        Transaction committed = record(EventType.LOGIN, null, null, (session, name, args) -> {
            if (name.equals("getProvider") && args[0] == UserSessionPersisterProvider.class) {
                return persister;
            }
            throw new UnsupportedOperationException(name);
        }, session -> {
            AdminEvent removal = new AdminEvent();
            removal.setRealmId("realm-1");
            removal.setResourceType(ResourceType.USER_SESSION);
            removal.setOperationType(OperationType.DELETE);
            removal.setResourcePath("sessions/session-1");
            removal.setRepresentation("{\"offline\":true}");
            CaptureContext.record(session, dispatcher, removal);
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of(new SessionLogout("session-1", null, true)), items(batch));
        assertEquals(List.of(), batch.userIds());
        assertEquals(List.of("session-1"), batch.sessionIds());
    }

    @Test
    void offlineTokenWithoutAnOnlineSessionLogsTheOnlineFormOut() throws IOException {
        UserModel user = stub(UserModel.class, (name, args) -> name.equals("getId") ? "user-3" : null);
        UserSessionModel offlineSession = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> "session-3";
            case "getUser" -> user;
            case "isOffline" -> true;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) -> name.equals("getOfflineUserSession") ? offlineSession : null);
        Transaction committed = record(EventType.LOGIN, null, null, (session, name, args) -> switch (name) {
            case "sessions" -> sessions;
            default -> throw new UnsupportedOperationException(name);
        }, session -> {
            Event refresh = new Event();
            refresh.setType(EventType.REFRESH_TOKEN);
            refresh.setRealmId("realm-1");
            refresh.setUserId("user-3");
            refresh.setSessionId("session-3");
            refresh.setDetails(Map.of(Details.REFRESH_TOKEN_TYPE, TokenUtil.TOKEN_TYPE_OFFLINE));
            CaptureContext.record(session, dispatcher, refresh);
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(2, items(batch).size());
        assertEquals(new SessionLogout("session-3", "user-3", null), items(batch).get(0));
        assertInstanceOf(SessionSync.class, items(batch).get(1));
        assertEquals(true, ((SessionSync) items(batch).get(1)).offline());
    }

    // R-SPI-33, D-44: the error event arrives in a session of its own, and the request's session reads the session once it closes
    @Test
    void reuseErrorIsSentWhenAnotherSessionClosesOnTheThread() throws IOException {
        UserModel user = stub(UserModel.class, (name, args) -> name.equals("getId") ? "user-4" : null);
        UserSessionModel offlineSession = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> "session-4";
            case "getUser" -> user;
            case "isOffline" -> true;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) -> name.equals("getOfflineUserSession") ? offlineSession : null);
        SessionHandler handler = (session, name, args) -> switch (name) {
            case "sessions" -> sessions;
            default -> throw new UnsupportedOperationException(name);
        };
        KeycloakSession eventSession = session(new Transaction(new ArrayList<>()), handler);
        KeycloakSession requestSession = session(new Transaction(new ArrayList<>()), handler);
        CaptureContext.record(eventSession, dispatcher, reuseError("Stale token"));
        CaptureContext.record(eventSession, dispatcher, reuseError("Maximum allowed refresh token reuse exceeded"));

        CaptureContext.closed(eventSession);
        assertEquals(0, received.get(), "the session that recorded the error");
        CaptureContext.closed(requestSession);
        CaptureContext.closed(requestSession);

        assertEquals(1, received.get());
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(1, items(batch).size());
        assertEquals(true, ((SessionSync) items(batch).get(0)).offline());
        assertEquals(List.of("user-4"), batch.userIds());
    }

    // R-SPI-43, R-SPI-53, R-SPI-55: stored events travel as written, without a lock, and name no user or session in the envelope
    @Test
    void storedEventsAreSentAsWrittenWithoutALock() throws IOException {
        Transaction committed = stored(session -> {
            CaptureContext.eventStored(session, dispatcher, loginError());
            CaptureContext.adminEventStored(session, dispatcher, adminEvent("admin-1"), false);
            CaptureContext.adminEventStored(session, dispatcher, adminEvent("admin-2"), true);
        });
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        assertEquals(0, attempts.get(), "stored events name no user or session to guard");
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertNull(batch.unguarded());
        assertEquals(List.of(), batch.userIds());
        assertEquals(List.of(), batch.sessionIds());
        Map<String, String> details = new HashMap<>();
        details.put(Details.USERNAME, "alice");
        details.put(Details.REDIRECT_URI, null);
        assertEquals(List.of(
                new StoredEvent(new StoredEvent.Event("event-1", 1000L, "LOGIN_ERROR", "realm-1", "app", "user-9", "session-9", "10.0.0.1",
                        "invalid_user_credentials", details)),
                new StoredAdminEvent(new StoredAdminEvent.Event("admin-1", 2000L, "realm-1",
                        new StoredAdminEvent.AuthDetails("master-id", "admin-cli", "admin-user", "10.0.0.2"), "UPDATE", "USER", "users/user-9",
                        null, null, null)),
                new StoredAdminEvent(new StoredAdminEvent.Event("admin-2", 2000L, "realm-1",
                        new StoredAdminEvent.AuthDetails("master-id", "admin-cli", "admin-user", "10.0.0.2"), "UPDATE", "USER", "users/user-9",
                        "{\"enabled\":true}", null, null))),
                items(batch));
    }

    @Test
    void rollbackDropsTheStoredEvents() {
        Transaction rolledBack = stored(session -> CaptureContext.eventStored(session, dispatcher, loginError()));
        rolledBack.afterCompletion.forEach(KeycloakTransaction::rollback);
        assertEquals(0, received.get());
    }

    @Test
    void storedEventsWithAUserTakeItsLockButNotTheirOwn() throws IOException {
        Transaction committed = record(EventType.LOGOUT, "user-1", "session-1", (session, name, args) -> {
            throw new UnsupportedOperationException(name);
        }, session -> CaptureContext.eventStored(session, dispatcher, loginError()));
        committed.afterCompletion.forEach(KeycloakTransaction::commit);

        assertEquals(1, attempts.get());
        SwitchyardBatch batch = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(List.of("user-1"), batch.userIds());
        assertEquals(List.of("session-1"), batch.sessionIds());
        assertInstanceOf(StoredEvent.class, items(batch).get(items(batch).size() - 1));
    }

    private Transaction stored(Consumer<KeycloakSession> writes) {
        Transaction transaction = new Transaction(new ArrayList<>());
        writes.accept(session(transaction, (session, name, args) -> {
            throw new UnsupportedOperationException(name);
        }));
        return transaction;
    }

    private static Event loginError() {
        Event event = new Event();
        event.setId("event-1");
        event.setTime(1000L);
        event.setType(EventType.LOGIN_ERROR);
        event.setRealmId("realm-1");
        event.setClientId("app");
        event.setUserId("user-9");
        event.setSessionId("session-9");
        event.setIpAddress("10.0.0.1");
        event.setError("invalid_user_credentials");
        Map<String, String> details = new HashMap<>();
        details.put(Details.USERNAME, "alice");
        details.put(Details.REDIRECT_URI, null);
        event.setDetails(details);
        return event;
    }

    private static AdminEvent adminEvent(String id) {
        AdminEvent event = new AdminEvent();
        event.setId(id);
        event.setTime(2000L);
        event.setRealmId("realm-1");
        AuthDetails auth = new AuthDetails();
        auth.setRealmId("master-id");
        auth.setClientId("admin-cli");
        auth.setUserId("admin-user");
        auth.setIpAddress("10.0.0.2");
        event.setAuthDetails(auth);
        event.setOperationType(OperationType.UPDATE);
        event.setResourceType(ResourceType.USER);
        event.setResourcePath("users/user-9");
        event.setRepresentation("{\"enabled\":true}");
        return event;
    }

    // R-SPI-51, R-SPI-52, D-91: only a service-account session with a refresh token is stored, and its user is not read
    @Test
    void clientLoginWithARefreshTokenSendsItsSessionAndNothingElse() throws IOException {
        List<String> read = new ArrayList<>();
        Transaction transient_ = clientLogin(null, false, read);
        assertEquals(List.of(), transient_.afterCompletion, "a transient session");

        clientLogin(TokenUtil.TOKEN_TYPE_REFRESH, false, read).afterCompletion.forEach(KeycloakTransaction::commit);
        SwitchyardBatch online = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(1, items(online).size());
        assertFalse(Boolean.TRUE.equals(((SessionSync) items(online).get(0)).offline()));

        clientLogin(TokenUtil.TOKEN_TYPE_OFFLINE, true, read).afterCompletion.forEach(KeycloakTransaction::commit);
        SwitchyardBatch offline = new ObjectMapper().readValue(lastBody.get(), SwitchyardBatch.class);
        assertEquals(new SessionLogout("session-6", "user-6", null), items(offline).get(0));
        assertEquals(true, ((SessionSync) items(offline).get(1)).offline());
        assertEquals(List.of(), read, "no USER_UPSERT for the service-account user");
    }

    private Transaction clientLogin(String tokenType, boolean offline, List<String> read) {
        UserModel user = stub(UserModel.class, (name, args) -> name.equals("getId") ? "user-6" : null);
        UserSessionModel userSession = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> "session-6";
            case "getUser" -> user;
            case "isOffline" -> offline;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) ->
                name.equals(offline ? "getOfflineUserSession" : "getUserSession") ? userSession : null);
        SessionHandler users = localUsers(read);
        Transaction transaction = new Transaction(new ArrayList<>());
        KeycloakSession session = session(transaction, (s, name, args) -> name.equals("sessions") ? sessions : users.handle(s, name, args));
        Event event = new Event();
        event.setType(EventType.CLIENT_LOGIN);
        event.setRealmId("realm-1");
        event.setUserId("user-6");
        event.setSessionId("session-6");
        event.setDetails(tokenType == null ? Map.of(Details.USERNAME, "service-account-client")
                : Map.of(Details.USERNAME, "service-account-client", Details.REFRESH_TOKEN_TYPE, tokenType));
        CaptureContext.record(session, dispatcher, event);
        return transaction;
    }

    private static SessionHandler localUsers(List<String> read) {
        UserProvider localUsers = stub(UserProvider.class, (name, args) -> {
            if (name.equals("getUserById")) {
                read.add((String) args[1]);
            }
            return null;
        });
        UserSessionProvider sessions = stub(UserSessionProvider.class, (name, args) -> null);
        return (session, name, args) -> switch (name) {
            case "getProvider" -> args[0] == DatastoreProvider.class ? new DefaultDatastoreProvider(null, session)
                    : args[0] == UserProvider.class ? localUsers : null;
            case "sessions" -> sessions;
            default -> throw new UnsupportedOperationException(name);
        };
    }

    private static Event reuseError(String reason) {
        Event event = new Event();
        event.setType(EventType.REFRESH_TOKEN_ERROR);
        event.setRealmId("realm-1");
        event.setSessionId("session-4");
        event.setError("invalid_token");
        event.setDetails(Map.of(Details.REASON, reason, Details.REFRESH_TOKEN_TYPE, TokenUtil.TOKEN_TYPE_OFFLINE, Details.REFRESH_TOKEN_SUB, "user-4"));
        return event;
    }

    // stands for Keycloak's InfinispanTransactionProvider, which the session provider enlists and which writes the sessions
    private static final KeycloakTransaction SESSION_WRITES = stub(KeycloakTransaction.class, (name, args) -> null);

    private record Transaction(List<KeycloakTransaction> afterCompletion) {
    }

    private Transaction logout() {
        return record(EventType.LOGOUT, "user-1", "session-1", (session, name, args) -> {
            throw new UnsupportedOperationException(name);
        });
    }

    private interface SessionHandler {
        Object handle(KeycloakSession session, String name, Object[] args);
    }

    private Transaction record(EventType type, String userId, String sessionId, SessionHandler more) {
        return record(type, userId, sessionId, more, session -> {
        });
    }

    private Transaction record(EventType type, String userId, String sessionId, SessionHandler more, Consumer<KeycloakSession> then) {
        Transaction transaction = new Transaction(new ArrayList<>());
        KeycloakSession session = session(transaction, more);
        Event event = new Event();
        event.setType(type);
        event.setRealmId("realm-1");
        event.setUserId(userId);
        event.setSessionId(sessionId);
        CaptureContext.record(session, dispatcher, event);
        then.accept(session);
        return transaction;
    }

    private KeycloakSession session(Transaction transaction, SessionHandler more) {
        KeycloakTransactionManager manager = stub(KeycloakTransactionManager.class, (name, args) -> {
            if (name.equals("isActive")) {
                return true;
            }
            if (name.equals("setRollbackOnly")) {
                rollbackOnly.set(true);
                return null;
            }
            KeycloakTransaction tx = (KeycloakTransaction) args[0];
            tx.begin();
            assertEquals("enlistAfterCompletion", name);
            transaction.afterCompletion.add(tx);
            return null;
        });
        RealmModel realm = stub(RealmModel.class, (name, args) -> name.equals("getName") ? "test" : null);
        RealmProvider realms = stub(RealmProvider.class, (name, args) -> name.equals("getRealm") ? realm : null);
        Map<String, Object> attributes = new HashMap<>();
        AtomicReference<KeycloakSession> self = new AtomicReference<>();
        KeycloakSession session = stub(KeycloakSession.class, (name, args) -> switch (name) {
            case "getAttribute" -> attributes.get((String) args[0]);
            case "setAttribute" -> attributes.put((String) args[0], args[1]);
            case "getAttributes" -> attributes;
            case "getTransactionManager" -> manager;
            case "realms" -> realms;
            case "sessions" -> {
                if (transaction.afterCompletion.stream().noneMatch(tx -> tx == SESSION_WRITES)) {
                    transaction.afterCompletion.add(SESSION_WRITES);
                }
                yield sessionsOf(more, self.get(), args);
            }
            default -> more.handle(self.get(), name, args);
        });
        self.set(session);
        return session;
    }

    // a test that reads no sessions doesn't stub them
    private static Object sessionsOf(SessionHandler more, KeycloakSession session, Object[] args) {
        try {
            return more.handle(session, "sessions", args);
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }

    private interface Handler {
        Object handle(String name, Object[] args);
    }

    private static <T> T stub(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    Object result = handler.handle(method.getName(), args);
                    if (result != null || !method.getReturnType().isPrimitive()) {
                        return result;
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    return method.getReturnType() == long.class ? (Object) 0L : (Object) 0;
                }));
    }

    /** The payloads of a sent batch, opened with the test key, which also checks their authenticated data (R-SPI-66). */
    private static List<SwitchyardPayload> items(SwitchyardBatch batch) {
        ItemCipher cipher = new ItemCipher(new SecretKeySpec(new byte[32], "AES"));
        assertEquals(cipher.keyId(), batch.keyId());
        List<SwitchyardPayload> payloads = new java.util.ArrayList<>();
        for (SwitchyardItem item : batch.items()) {
            try {
                payloads.add(cipher.open(batch, item));
            } catch (ItemCipher.AuthenticationException | ItemCipher.UnknownTypeException e) {
                throw new AssertionError(e);
            }
        }
        return payloads;
    }
}
