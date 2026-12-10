// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.timer.TimerProvider;

/**
 * Sends the outbox entries of the node's cluster once a second while the node records and its route's destination answers: one entity
 * at a time, under the race guard's lock, with the state read at the send and the terminal items of the entries (R-SPI-73 … R-SPI-83,
 * D-302, D-303).
 * Every node runs one; the claim skips the entries that another node holds.
 */
public final class OutboxRelay implements AutoCloseable {

    public static final String TASK_KEY = "switchyard-outbox-relay";
    static final long INTERVAL_MILLIS = 1000;
    /** How often the relay reads the outbox's counts at most, for the capture report and the gauges (R-STA-28, R-MET-27). */
    static final long SUMMARY_INTERVAL_MILLIS = 10_000;
    static final Duration FIRST_BACKOFF = Duration.ofMillis(100);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(1);
    private static final int MAX_ENTITIES_PER_ROUND = 100;
    private static final long FIRST_LOCK_BACKOFF_MILLIS = 5;
    private static final long MAX_LOCK_BACKOFF_MILLIS = 50;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(OutboxRelay.class);

    /** Runs the job in a transaction of its own; an exception rolls it back and reaches the caller. */
    @FunctionalInterface
    interface Transactions {
        void run(Consumer<KeycloakSession> job);
    }

    /** What one send of an entity's entries did. */
    enum Result {
        NONE, SENT, RETRIED, DEAD_LETTERED, BUSY, UNREACHABLE
    }

    private final Dispatcher dispatcher;
    private final Transactions transactions;
    private final LongSupplier clock;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, TASK_KEY);
        thread.setDaemon(true);
        return thread;
    });
    // R-SPI-81, D-303: the time from which the relay found its route's destination ready, or -1 while it was not
    private volatile long readySince = -1;
    private volatile long seenOutages = -1;
    private volatile CaptureRoute readyRoute;
    private long summaryReadAt = Long.MIN_VALUE;

    OutboxRelay(Dispatcher dispatcher, Transactions transactions, LongSupplier clock) {
        this.dispatcher = dispatcher;
        this.transactions = transactions;
        this.clock = clock;
    }

    /**
     * Starts the relay on Keycloak's timer, which runs every task on one thread, so a round runs on the relay's own thread and the timer
     * skips a tick while a round still runs.
     */
    public static OutboxRelay start(KeycloakSessionFactory factory, Dispatcher dispatcher) {
        OutboxRelay relay = new OutboxRelay(dispatcher, job -> KeycloakModelUtils.runJobInTransaction(factory, job::accept), Time::currentTimeMillis);
        KeycloakModelUtils.runJobInTransaction(factory,
                session -> session.getProvider(TimerProvider.class).schedule(relay::tick, INTERVAL_MILLIS, TASK_KEY));
        return relay;
    }

    void tick() {
        if (closing.get() || !running.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    round();
                } catch (RuntimeException e) {
                    LOG.warnf("The outbox relay's round failed: %s", e.toString());
                } finally {
                    running.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            running.set(false);
        }
    }

    /** Sends the due entries, one entity after the other, until none is due or the route's destination stops answering (R-SPI-80). */
    void round() {
        if (closing.get() || !dispatcher.outbox().durable()) {
            return;
        }
        readSummary();
        if (!dispatcher.recording()) {
            return;
        }
        for (int i = 0; i < MAX_ENTITIES_PER_ROUND; i++) {
            if (closing.get() || !ready()) {
                return;
            }
            Result result = relayOne();
            if (result == Result.NONE || result == Result.UNREACHABLE) {
                return;
            }
        }
    }

    /** Reads the outbox's counts for the gauges at most every ten seconds, also while the node sleeps (R-MET-27). */
    void readSummary() {
        long now = clock.getAsLong();
        if (summaryReadAt != Long.MIN_VALUE && now - summaryReadAt < SUMMARY_INTERVAL_MILLIS) {
            return;
        }
        summaryReadAt = now;
        AtomicReference<OutboxSummary> read = new AtomicReference<>();
        try {
            transactions.run(session -> read.set(dispatcher.outbox().summary(session)));
        } catch (RuntimeException e) {
            LOG.warnf("Cannot read the counts of the outbox for its metrics: %s", e.toString());
            return;
        }
        dispatcher.metrics().outboxSummary(read.get());
    }

    // R-SPI-80, R-SPI-81: the selected destination must be reachable; an outage another call saw restarts the time too
    private boolean ready() {
        CaptureRoute route = dispatcher.capture().route();
        if (route != readyRoute) {
            readyRoute = route;
            readySince = -1;
            seenOutages = -1;
        }
        long outages = destinationOutages(route);
        if (!destinationReachable(route)) {
            readySince = -1;
            return false;
        }
        if (readySince < 0 || outages != seenOutages) {
            readySince = clock.getAsLong();
            seenOutages = outages;
        }
        return true;
    }

    private boolean destinationReachable(CaptureRoute route) {
        return route == CaptureRoute.DIRECT ? dispatcher.peerReachable() : dispatcher.proxyReachable();
    }

    private long destinationOutages(CaptureRoute route) {
        return route == CaptureRoute.DIRECT ? dispatcher.peerOutages() : dispatcher.outages();
    }

    /**
     * Claims the due entry and the other pending entries of its entity, locks the entity's rows, and sends; retries the lock, with
     * a new claim each time, for up to half of the send timeout, which leaves the other half for the send (R-SPI-77).
     */
    Result relayOne() {
        long start = System.nanoTime();
        long sendTimeout = dispatcher.config().outboxSendTimeout().toNanos();
        long lockDeadline = start + sendTimeout / 2;
        AtomicReference<List<OutboxEntry>> claimed = new AtomicReference<>(List.of());
        AtomicReference<Result> result = new AtomicReference<>();
        long backoff = FIRST_LOCK_BACKOFF_MILLIS;
        while (true) {
            Counts counts = new Counts();
            try {
                transactions.run(session -> result.set(send(session, claimed, start + sendTimeout, counts)));
                // R-MET-27: counted once the transaction committed
                dispatcher.metrics().outboxSent(counts.sent);
                dispatcher.metrics().outboxDeadLettered(counts.deadLettered);
                return result.get();
            } catch (Guard.LockFailed e) {
                // D-38: the failed lock ends the transaction, which releases the claim; investigation 3: neither side waits on the other
                long remaining = lockDeadline - System.nanoTime();
                if (remaining <= 0) {
                    postpone(claimed.get());
                    return Result.BUSY;
                }
                try {
                    Thread.sleep(Math.min(Duration.ofNanos(remaining).toMillis(), ThreadLocalRandom.current().nextLong(backoff + 1)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Result.BUSY;
                }
                backoff = Math.min(backoff * 2, MAX_LOCK_BACKOFF_MILLIS);
            }
        }
    }

    /** The entries that a transaction of the relay sent and made dead letters. */
    private static final class Counts {
        int sent;
        int deadLettered;
    }

    private Result send(KeycloakSession session, AtomicReference<List<OutboxEntry>> claimedRef, long sendDeadline, Counts counts) {
        Outbox outbox = dispatcher.outbox();
        long now = clock.getAsLong();
        List<OutboxEntry> all = outbox.claim(session, Instant.ofEpochMilli(now));
        if (all.isEmpty()) {
            claimedRef.set(List.of());
            return Result.NONE;
        }
        String realmId = all.getFirst().realmId();
        List<OutboxEntry> claimed = all.stream().filter(entry -> realmId.equals(entry.realmId())).toList();
        claimedRef.set(claimed);
        Claim claim = Claim.of(claimed);
        if (!claim.unreadable.isEmpty()) {
            deadLetter(session, new ArrayList<>(claim.unreadable.keySet()), claim.unreadable::get, counts);
        }
        Guard.Rows rows = dispatcher.guard().lock(session, claim.lockedUsers(), claim.lockedSessions());
        RealmModel realm = session.realms().getRealm(realmId);
        if (realm == null) {
            outbox.complete(session, ids(claim.entries()));
            LOG.debugf("Deleted %d outbox entries of realm %s, which no longer exists", claim.entries().size(), realmId);
            return Result.SENT;
        }
        session.getContext().setRealm(realm);
        // R-SPI-74: a session waits while another node sends the entry of its user, which the destination may need first
        Set<String> waitingUsers = outbox.pendingOwners(session, claim.usersOfSessionsOnly());
        if (!waitingUsers.isEmpty()) {
            List<OutboxEntry> readable = claim.readable();
            Instant next = Instant.ofEpochMilli(clock.getAsLong() + FIRST_BACKOFF.toMillis());
            outbox.retryLater(session, ids(readable), next, "waits for the entries of " + waitingUsers);
            return Result.BUSY;
        }
        List<OutboxEntry> sent = new ArrayList<>();
        List<SwitchyardPayload> terminals = new ArrayList<>();
        Map<OutboxEntry, String> unopened = new LinkedHashMap<>();
        for (Map.Entry<OutboxEntry, OutboxEntries.Sealed> terminal : claim.terminal.entrySet()) {
            try {
                terminals.add(open(dispatcher.cipher(), terminal.getValue()));
                sent.add(terminal.getKey());
            } catch (ItemCipher.AuthenticationException | ItemCipher.UnknownTypeException e) {
                unopened.put(terminal.getKey(), "the sealed item cannot be opened: " + e.getMessage());
            }
        }
        if (!unopened.isEmpty()) {
            deadLetter(session, new ArrayList<>(unopened.keySet()), unopened::get, counts);
        }
        sent.addAll(claim.snapshots.keySet());
        if (sent.isEmpty()) {
            return Result.DEAD_LETTERED;
        }
        List<SwitchyardPayload> items = read(session, realm, claim, terminals, rows.isEmpty() ? null : rows);
        boolean withoutRows = !(claim.lockedUsers().isEmpty() && claim.lockedSessions().isEmpty()) && rows.isEmpty();
        UUID batchId = UUID.randomUUID();
        SwitchyardBatch batch = CaptureContext.batch(batchId, dispatcher, realm, items, null, withoutRows);
        BatchSummary summary = BatchSummary.of(batchId, realm.getName(), batch.items());
        byte[] body;
        try {
            body = MAPPER.writeValueAsBytes(batch);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Span span = Tracing.startRelay(session, sent.stream().map(entry -> OutboxEntries.metadata(entry.metadata()).traceparent()).toList());
        try (Scope ignored = span.makeCurrent()) {
            ClusterName source = dispatcher.config().cluster();
            Tracing.describe(span, batchId, realm.getName(), source, source.peer(), Version.VERSION, batch.items(), !rows.isEmpty());
            long remaining = sendDeadline - System.nanoTime();
            // R-SPI-77: the locks last no longer than the send timeout, so reading past it leaves the send to a later attempt
            Dispatcher.Relayed relayed = remaining <= 0
                    ? new Dispatcher.Relayed(0, "reading the state took the whole outbox send timeout")
                    : dispatcher.relay(summary.realm(), body, Duration.ofNanos(remaining));
            if (relayed.acknowledged()) {
                outbox.complete(session, ids(sent));
                counts.sent += sent.size();
                Tracing.outcome(span, "sent");
                LOG.debugf("Relayed %s for %d outbox entries", summary, sent.size());
                return Result.SENT;
            }
            // R-SPI-82: a 422 does not change with a retry
            if (relayed.status() == 422) {
                deadLetter(session, sent, entry -> relayed.reason(), counts);
                Tracing.outcome(span, "rejected");
                return Result.DEAD_LETTERED;
            }
            LOG.debugf("Relaying %s failed: %s", summary, relayed.reason());
            Tracing.outcome(span, "failed");
            return retry(session, sent, relayed, counts);
        } finally {
            span.end();
        }
    }

    // R-SPI-80, R-SPI-81: without an answer the destination is not ready; with one, an entry past the time is a dead letter
    private Result retry(KeycloakSession session, List<OutboxEntry> sent, Dispatcher.Relayed relayed, Counts counts) {
        long now = clock.getAsLong();
        int attempts = sent.stream().mapToInt(OutboxEntry::attempts).max().orElse(0);
        Instant next = relayed.retryAt() == null
                ? Instant.ofEpochMilli(now + backoff(attempts).toMillis())
                : relayed.retryAt();
        if (relayed.status() < 0) {
            readySince = -1;
            dispatcher.outbox().retryLater(session, ids(sent), next, relayed.reason());
            return Result.UNREACHABLE;
        }
        long maxRetry = dispatcher.config().outboxMaxRetryTime().toMillis();
        CaptureRoute route = dispatcher.capture().route();
        long outages = destinationOutages(route);
        if (outages != seenOutages) {
            // another call saw an outage during this send
            readySince = now;
            seenOutages = outages;
        }
        long since = readySince;
        List<OutboxEntry> expired = sent.stream()
                .filter(entry -> since >= 0 && expired(now, entry.createdAt().toEpochMilli(), since, maxRetry))
                .toList();
        List<OutboxEntry> retried = sent.stream().filter(entry -> !expired.contains(entry)).toList();
        if (!expired.isEmpty()) {
            deadLetter(session, expired, entry -> "kept failing for " + dispatcher.config().outboxMaxRetryTime() + ": " + relayed.reason(), counts);
        }
        if (!retried.isEmpty()) {
            dispatcher.outbox().retryLater(session, ids(retried), next, relayed.reason());
        }
        return retried.isEmpty() ? Result.DEAD_LETTERED : Result.RETRIED;
    }

    /** The wait before the next attempt after {@code attempts} failed ones: from 100ms, doubling, up to 1m (R-SPI-80). */
    static Duration backoff(int attempts) {
        if (attempts >= 20) {
            return MAX_BACKOFF;
        }
        Duration wait = FIRST_BACKOFF.multipliedBy(1L << Math.max(attempts, 0));
        return wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait;
    }

    /** Whether an entry kept failing for the maximum time while the proxy was ready (R-SPI-81, D-303). */
    static boolean expired(long now, long createdAt, long readySince, long maxRetryMillis) {
        return now - Math.max(createdAt, readySince) >= maxRetryMillis;
    }

    // R-SPI-80: an entity whose lock stays taken is tried again later, so it does not hold up the others
    private void postpone(List<OutboxEntry> claimed) {
        if (claimed.isEmpty()) {
            return;
        }
        Instant next = Instant.ofEpochMilli(clock.getAsLong() + backoff(claimed.stream().mapToInt(OutboxEntry::attempts).max().orElse(0)).toMillis());
        try {
            transactions.run(session -> dispatcher.outbox().retryLater(session, ids(claimed), next,
                    "the race guard's lock was not taken within half of the outbox send timeout"));
        } catch (RuntimeException e) {
            LOG.debugf("Cannot postpone outbox entries %s: %s", ids(claimed), e.toString());
        }
    }

    private static SwitchyardPayload open(ItemCipher cipher, OutboxEntries.Sealed sealed)
            throws ItemCipher.AuthenticationException, ItemCipher.UnknownTypeException {
        return cipher.open(sealed.schemaVersion(), sealed.keyId(), sealed.realm(), sealed.sourceVersion(), sealed.item());
    }

    /**
     * Builds the batch: the users' current state first, which the terminal items of a user need on the destination, then the terminal
     * items, then the sessions' current state; a missing user as a removal and a missing session as a sign-out (R-SPI-73, R-SPI-74,
     * R-SPI-78, R-SPI-79).
     */
    private static List<SwitchyardPayload> read(KeycloakSession session, RealmModel realm, Claim claim, List<SwitchyardPayload> terminals,
            Guard.Rows rows) {
        Set<String> emittedUsers = new HashSet<>();
        Set<String> emittedSessions = new HashSet<>();
        for (SwitchyardPayload item : terminals) {
            switch (item) {
                case UserDelete delete -> emittedUsers.add(delete.userId());
                case SessionLogout logout -> emittedSessions.add(Resync.key(logout.sessionId(), Boolean.TRUE.equals(logout.offline())));
                default -> {
                }
            }
        }
        List<SwitchyardPayload> items = new ArrayList<>();
        for (String userId : claim.readUsers()) {
            Resync.addUser(session, realm, userId, emittedUsers, items);
        }
        // a removed user takes its sessions and grants along, and the destination may never have had it
        Set<String> deleted = new HashSet<>();
        items.stream().filter(UserDelete.class::isInstance).map(SwitchyardPayload::userId).forEach(deleted::add);
        terminals.stream().filter(UserDelete.class::isInstance).map(SwitchyardPayload::userId).forEach(deleted::add);
        terminals.stream().filter(item -> !(deleted.contains(item.userId()) && needsUser(item))).forEach(items::add);
        for (OutboxEntries.Snapshot snapshot : claim.snapshots.values()) {
            if (snapshot.sessionId() == null) {
                continue;
            }
            boolean offline = Boolean.TRUE.equals(snapshot.offline());
            if (!emittedSessions.add(Resync.key(snapshot.sessionId(), offline))) {
                continue;
            }
            UserSessionModel userSession = rows != null && !rows.session(snapshot.sessionId(), offline) ? null
                    : offline
                    ? session.sessions().getOfflineUserSession(realm, snapshot.sessionId())
                    : session.sessions().getUserSession(realm, snapshot.sessionId());
            items.add(userSession == null
                    ? new SessionLogout(snapshot.sessionId(), snapshot.userId(), offline ? Boolean.TRUE : null)
                    : SnapshotReader.session(userSession));
        }
        return items;
    }

    private static boolean needsUser(SwitchyardPayload item) {
        return item instanceof UserLogout || item instanceof GrantRevoke || item instanceof UserSessions;
    }

    private void deadLetter(KeycloakSession session, List<OutboxEntry> entries, Function<OutboxEntry, String> reason, Counts counts) {
        counts.deadLettered += entries.size();
        for (OutboxEntry entry : entries) {
            String why = reason.apply(entry);
            dispatcher.outbox().deadLetter(session, List.of(entry.id()), why);
            LOG.warnf("The outbox entry %s of %s in realm %s is a dead letter: %s", entry.type(), entry.ownerKey(), entry.realmId(), why);
        }
    }

    private static List<String> ids(List<OutboxEntry> entries) {
        return entries.stream().map(OutboxEntry::id).toList();
    }

    /** The claimed entries, read: snapshots by entity, terminal items sealed, and the entries whose payload cannot be read. */
    private record Claim(List<OutboxEntry> entries, Map<OutboxEntry, OutboxEntries.Snapshot> snapshots, Map<OutboxEntry, OutboxEntries.Sealed> terminal,
            Map<OutboxEntry, String> unreadable) {

        static Claim of(List<OutboxEntry> entries) {
            Map<OutboxEntry, OutboxEntries.Snapshot> snapshots = new LinkedHashMap<>();
            List<Map.Entry<OutboxEntry, OutboxEntries.Sealed>> sealed = new ArrayList<>();
            Map<OutboxEntry, String> unreadable = new LinkedHashMap<>();
            for (OutboxEntry entry : entries) {
                try {
                    if (Outbox.SNAPSHOT.equals(entry.type())) {
                        snapshots.put(entry, OutboxEntries.snapshot(entry.payload()));
                    } else {
                        OutboxEntries.Sealed item = OutboxEntries.sealed(entry.payload());
                        if (item.item() == null) {
                            throw new IllegalArgumentException("the entry holds no item");
                        }
                        sealed.add(Map.entry(entry, item));
                    }
                } catch (IllegalArgumentException e) {
                    unreadable.put(entry, e.getMessage());
                }
            }
            // in the order of the captures, not of the claim, which follows when each entry is due again
            Map<OutboxEntry, OutboxEntries.Sealed> terminal = new LinkedHashMap<>();
            sealed.stream().sorted(Comparator.comparing((Map.Entry<OutboxEntry, OutboxEntries.Sealed> e) -> capturedAt(e))
                    .thenComparing(e -> e.getValue().index() == null ? 0 : e.getValue().index()))
                    .forEach(e -> terminal.put(e.getKey(), e.getValue()));
            return new Claim(entries, snapshots, terminal, unreadable);
        }

        private static long capturedAt(Map.Entry<OutboxEntry, OutboxEntries.Sealed> entry) {
            Long capturedAt = entry.getValue().capturedAt();
            return capturedAt != null ? capturedAt : entry.getKey().createdAt().toEpochMilli();
        }

        /** The users whose state goes into the batch: those with a snapshot entry, then those of a terminal item that names only a user. */
        List<String> readUsers() {
            Set<String> users = new LinkedHashSet<>();
            snapshots.values().stream().filter(snapshot -> snapshot.sessionId() == null).forEach(snapshot -> users.add(snapshot.userId()));
            terminal.values().stream().map(OutboxEntries.Sealed::item)
                    .filter(item -> item.userId() != null && (item.clear() == null || item.clear().sessionId() == null))
                    .forEach(item -> users.add(item.userId()));
            return List.copyOf(users);
        }

        List<OutboxEntry> readable() {
            return entries.stream().filter(entry -> !unreadable.containsKey(entry)).toList();
        }

        /** The owner keys of the users whose sessions are claimed without an entry of the user in the claim. */
        List<String> usersOfSessionsOnly() {
            Set<String> claimedUsers = new HashSet<>(readUsers());
            return snapshots.values().stream().filter(snapshot -> snapshot.sessionId() != null).map(OutboxEntries.Snapshot::userId)
                    .filter(Objects::nonNull).filter(user -> !claimedUsers.contains(user)).distinct().map(OwnerKeys::user).toList();
        }

        /** The users to lock: those read, and the users of the sessions, as the guard of a capture locks them (R-SPI-28). */
        List<String> lockedUsers() {
            Set<String> users = new HashSet<>(readUsers());
            snapshots.values().stream().map(OutboxEntries.Snapshot::userId).filter(Objects::nonNull).forEach(users::add);
            terminal.values().stream().map(OutboxEntries.Sealed::item).map(SwitchyardItem::userId).filter(Objects::nonNull).forEach(users::add);
            return users.stream().sorted().toList();
        }

        List<String> lockedSessions() {
            Set<String> sessions = new HashSet<>();
            snapshots.values().stream().map(OutboxEntries.Snapshot::sessionId).filter(Objects::nonNull).forEach(sessions::add);
            terminal.values().stream().map(OutboxEntries.Sealed::item)
                    .filter(item -> item.clear() != null && item.clear().sessionId() != null)
                    .forEach(item -> sessions.add(item.clear().sessionId()));
            return sessions.stream().sorted().toList();
        }
    }

    @Override
    public void close() {
        stop();
    }

    void stop() {
        closing.set(true);
        executor.shutdown();
    }

    void awaitStopped(long timeoutNanos) throws InterruptedException {
        executor.awaitTermination(timeoutNanos, TimeUnit.NANOSECONDS);
    }
}
