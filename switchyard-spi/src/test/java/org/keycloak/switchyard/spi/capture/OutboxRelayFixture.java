// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.UserSessionProvider;
import org.keycloak.storage.DatastoreProvider;
import org.keycloak.storage.datastore.DefaultDatastoreProvider;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;
import org.keycloak.tracing.TracingProvider;

/**
 * A relay with a proxy that the test answers for, an outbox in memory that claims as {@code JpaOutbox} does, a guard whose lock the test
 * controls, and a realm whose users and sessions the test sets.
 */
final class OutboxRelayFixture implements AutoCloseable {

    static final String REALM_ID = "realm-1";
    static final SecretKeySpec KEY = new SecretKeySpec(new byte[32], "AES");

    final AtomicLong clock = new AtomicLong(1_000_000);
    final AtomicInteger status = new AtomicInteger(202);
    final AtomicLong bodyDelayMillis = new AtomicLong();
    final AtomicInteger peerStatus = new AtomicInteger(202);
    final AtomicLong peerBodyDelayMillis = new AtomicLong();
    final List<String> peerApplyBy = new CopyOnWriteArrayList<>();
    /** Runs when the proxy receives a batch, before it answers. */
    volatile Runnable onRequest = () -> {
    };
    final List<byte[]> bodies = new CopyOnWriteArrayList<>();
    final List<byte[]> peerBodies = new CopyOnWriteArrayList<>();
    final List<String> peerPaths = new CopyOnWriteArrayList<>();
    final MemoryOutbox outbox = new MemoryOutbox();
    final AtomicInteger lockFailures = new AtomicInteger();
    final List<List<String>> lockedUsers = new ArrayList<>();
    final List<List<String>> lockedSessions = new ArrayList<>();
    final Map<String, UserModel> users = new HashMap<>();
    final Map<String, UserSessionModel> sessions = new HashMap<>();
    final Set<String> sessionRows = new HashSet<>();
    /** The spans the relay ended, recorded by an SDK tracer that Keycloak's tracing provider would give. */
    final List<SpanData> spans = new CopyOnWriteArrayList<>();
    /** The trace context that the next written entries record. */
    volatile String traceparent;
    private final Tracer tracer = SdkTracerProvider.builder().addSpanProcessor(new SpanProcessor() {
        @Override
        public void onStart(Context parentContext, ReadWriteSpan span) {
        }

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {
            spans.add(span.toSpanData());
        }

        @Override
        public boolean isEndRequired() {
            return true;
        }
    }).build().get("test");
    HttpServer proxy;
    HttpServer peer;
    private final int port;
    private final int peerPort;
    final Dispatcher dispatcher;
    final OutboxRelay relay;
    final RealmModel realm = stub(RealmModel.class, (name, args) -> switch (name) {
        case "getId" -> REALM_ID;
        case "getName" -> "test";
        default -> null;
    });
    private final KeycloakSession session;

    OutboxRelayFixture(Duration sendTimeout, Duration maxRetryTime) throws IOException {
        proxy = endpoint(0, false);
        port = proxy.getAddress().getPort();
        peer = endpoint(0, true);
        peerPort = peer.getAddress().getPort();
        dispatcher = dispatcher(sendTimeout, maxRetryTime);
        session = session();
        relay = new OutboxRelay(dispatcher, job -> job.accept(session), clock::get);
    }

    private HttpServer endpoint(int listen, boolean direct) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", listen), 0);
        server.createContext("/", exchange -> {
            (direct ? peerBodies : bodies).add(exchange.getRequestBody().readAllBytes());
            if (direct) {
                peerPaths.add(exchange.getRequestURI().getPath());
                peerApplyBy.add(String.valueOf(exchange.getRequestHeaders().getFirst("Switchyard-Apply-By")));
            } else {
                onRequest.run();
            }
            long delay = direct ? peerBodyDelayMillis.get() : bodyDelayMillis.get();
            if (delay == 0) {
                exchange.sendResponseHeaders(direct ? peerStatus.get() : status.get(), -1);
                exchange.close();
                return;
            }
            // the headers arrive at once, the body only after the delay
            exchange.sendResponseHeaders(direct ? peerStatus.get() : status.get(), 0);
            exchange.getResponseBody().flush();
            try {
                Thread.sleep(delay);
                exchange.getResponseBody().write("late".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (InterruptedException | IOException e) {
                // the client gave up
            }
            exchange.close();
        });
        server.start();
        return server;
    }

    /** Starts the proxy again on its port after {@code proxy.stop}. */
    void restartProxy() {
        try {
            proxy = endpoint(port, false);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    Dispatcher dispatcher(Duration sendTimeout, Duration maxRetryTime) {
        Dispatcher created = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE, URI.create("http://127.0.0.1:" + port),
                "a-shared-secret-of-at-least-32-bytes", Duration.ofMillis(500), SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, KEY, sendTimeout, maxRetryTime,
                URI.create("http://127.0.0.1:" + peerPort), SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW), new LockGuard(), outbox);
        created.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L));
        return created;
    }

    void direct(Dispatcher target) {
        target.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT));
        target.peerReached(true);
    }

    /** Writes the entries of a captured batch of these items, as the capture path does. */
    void write(Dispatcher writer, SwitchyardPayload... items) {
        List<SwitchyardPayload> list = List.of(items);
        SwitchyardBatch batch = CaptureContext.batch(UUID.randomUUID(), writer, realm, list, null, false);
        outbox.write(session, OutboxEntries.of(REALM_ID, batch, list, new OutboxEntries.Metadata(traceparent, "test"), Instant.ofEpochMilli(clock.get())));
    }

    void write(SwitchyardPayload... items) {
        write(dispatcher, items);
    }

    UserModel user(String id) {
        UserModel user = stub(UserModel.class, (name, args) -> switch (name) {
            case "getId" -> id;
            case "getUsername" -> "name-of-" + id;
            case "getAttributes" -> Map.of();
            case "credentialManager" -> stub(SubjectCredentialManager.class, (n, a) -> Stream.empty());
            default -> name.endsWith("Stream") ? Stream.empty() : null;
        });
        users.put(id, user);
        return user;
    }

    UserSessionModel session(String id, UserModel user) {
        UserSessionModel userSession = stub(UserSessionModel.class, (name, args) -> switch (name) {
            case "getId" -> id;
            case "getUser" -> user;
            case "getNotes", "getAuthenticatedClientSessions" -> Map.of();
            default -> null;
        });
        sessions.put(id, userSession);
        sessionRows.add(Guard.Rows.key(id, false));
        return userSession;
    }

    List<SwitchyardBatch> batches() throws IOException {
        List<SwitchyardBatch> batches = new ArrayList<>();
        for (byte[] body : bodies) {
            batches.add(new ObjectMapper().readValue(body, SwitchyardBatch.class));
        }
        return batches;
    }

    static List<SwitchyardPayload> items(SwitchyardBatch batch) {
        ItemCipher cipher = new ItemCipher(KEY);
        List<SwitchyardPayload> payloads = new ArrayList<>();
        for (SwitchyardItem item : batch.items()) {
            try {
                payloads.add(cipher.open(batch, item));
            } catch (ItemCipher.AuthenticationException | ItemCipher.UnknownTypeException e) {
                throw new AssertionError(e);
            }
        }
        return payloads;
    }

    @Override
    public void close() {
        relay.close();
        proxy.stop(0);
        peer.stop(0);
    }

    private KeycloakSession session() {
        UserProvider localUsers = stub(UserProvider.class, (name, args) -> name.equals("getUserById") ? users.get((String) args[1])
                : name.endsWith("Stream") ? Stream.empty() : null);
        UserSessionProvider userSessions = stub(UserSessionProvider.class, (name, args) -> switch (name) {
            case "getUserSession" -> sessions.get((String) args[1]);
            case "getUserSessionsStream" -> sessions.values().stream()
                    .filter(s -> s.getUser().getId().equals(((UserModel) args[1]).getId()));
            case "getOfflineUserSessionsStream" -> Stream.empty();
            default -> null;
        });
        RealmProvider realms = stub(RealmProvider.class, (name, args) -> name.equals("getRealm") && REALM_ID.equals(args[0]) ? realm : null);
        KeycloakContext context = stub(KeycloakContext.class, (name, args) -> null);
        TracingProvider tracing = stub(TracingProvider.class, (name, args) -> name.equals("getTracer") ? tracer : null);
        KeycloakSession[] self = new KeycloakSession[1];
        self[0] = stub(KeycloakSession.class, (name, args) -> switch (name) {
            case "realms" -> realms;
            case "getContext" -> context;
            case "sessions" -> userSessions;
            case "users" -> localUsers;
            case "getProvider" -> args[0] == DatastoreProvider.class ? new DefaultDatastoreProvider(null, self[0])
                    : args[0] == UserProvider.class ? localUsers : args[0] == TracingProvider.class ? tracing : null;
            default -> throw new UnsupportedOperationException(name);
        });
        return self[0];
    }

    private final class LockGuard extends Guard {

        @Override
        Rows lock(KeycloakSession session, List<String> userIds, List<String> sessionIds) {
            lockedUsers.add(userIds);
            lockedSessions.add(sessionIds);
            if (lockFailures.getAndDecrement() > 0) {
                throw new LockFailed(new IllegalStateException("held"));
            }
            Set<String> rows = sessionIds.stream()
                    .flatMap(id -> Stream.of(Rows.key(id, false), Rows.key(id, true)))
                    .filter(sessionRows::contains)
                    .collect(Collectors.toSet());
            return new Rows(userIds.stream().filter(users::containsKey).collect(Collectors.toSet()), rows);
        }
    }

    /** The outbox of one cluster in memory; the claim takes the due entry first and every other pending entry of its owner and container. */
    static final class MemoryOutbox implements Outbox {
        final Map<String, OutboxEntry> entries = new HashMap<>();
        /** The IDs of the rows that another node holds, which a claim skips. */
        final Set<String> heldElsewhere = new HashSet<>();
        final AtomicInteger summaryReads = new AtomicInteger();
        private final AtomicLong order = new AtomicLong();
        private final Map<String, Long> created = new HashMap<>();

        @Override
        public boolean durable() {
            return true;
        }

        @Override
        public Set<String> pendingOwners(KeycloakSession session, Collection<String> ownerKeys) {
            return entries.values().stream().filter(e -> e.status() == OutboxEntryView.Status.PENDING).map(OutboxEntry::ownerKey)
                    .filter(ownerKeys::contains).collect(Collectors.toSet());
        }

        @Override
        public void write(KeycloakSession session, List<OutboxEntry.New> written) {
            for (OutboxEntry.New entry : written) {
                String id = UUID.randomUUID().toString();
                created.put(id, order.incrementAndGet());
                entries.put(id, new OutboxEntry(id, entry.realmId(), entry.ownerKey(), entry.containerKey(), entry.type(), entry.payload(),
                        entry.metadata(), OutboxEntryView.Status.PENDING, 0, entry.lastError(), entry.nextAttemptAt(), entry.nextAttemptAt()));
            }
        }

        @Override
        public List<OutboxEntry> claim(KeycloakSession session, Instant now) {
            OutboxEntry first = pending().filter(e -> !e.nextAttemptAt().isAfter(now))
                    .min(Comparator.comparing(OutboxEntry::nextAttemptAt).thenComparing(e -> created.get(e.id()))).orElse(null);
            if (first == null) {
                return List.of();
            }
            Set<String> owners = new HashSet<>();
            owners.add(first.ownerKey());
            if (first.containerKey() != null) {
                owners.add(first.containerKey());
            }
            List<OutboxEntry> claimed = new ArrayList<>();
            claimed.add(first);
            pending().filter(e -> (owners.contains(e.ownerKey()) || first.ownerKey().equals(e.containerKey())) && !e.id().equals(first.id()))
                    .sorted(Comparator.comparing(e -> created.get(e.id()))).forEach(claimed::add);
            return claimed;
        }

        private Stream<OutboxEntry> pending() {
            return entries.values().stream().filter(e -> e.status() == OutboxEntryView.Status.PENDING && !heldElsewhere.contains(e.id()));
        }

        @Override
        public void complete(KeycloakSession session, Collection<String> ids) {
            ids.forEach(entries::remove);
        }

        @Override
        public void retryLater(KeycloakSession session, Collection<String> ids, Instant nextAttemptAt, String error) {
            for (String id : ids) {
                OutboxEntry e = entries.get(id);
                entries.put(id, new OutboxEntry(id, e.realmId(), e.ownerKey(), e.containerKey(), e.type(), e.payload(), e.metadata(), e.status(),
                        e.attempts() + 1, error, e.createdAt(), nextAttemptAt));
            }
        }

        @Override
        public void deadLetter(KeycloakSession session, Collection<String> ids, String reason) {
            for (String id : ids) {
                OutboxEntry e = entries.get(id);
                entries.put(id, new OutboxEntry(id, e.realmId(), e.ownerKey(), e.containerKey(), e.type(), e.payload(), e.metadata(),
                        OutboxEntryView.Status.DEAD_LETTER, e.attempts(), reason, e.createdAt(), null));
            }
        }

        @Override
        public OutboxSummary summary(KeycloakSession session) {
            summaryReads.incrementAndGet();
            long pending = pending().count();
            long dead = entries.values().stream().filter(e -> e.status() == OutboxEntryView.Status.DEAD_LETTER).count();
            Long oldest = entries.values().stream().map(e -> e.createdAt().toEpochMilli()).min(Long::compare).orElse(null);
            Long oldestPending = pending().map(e -> e.createdAt().toEpochMilli()).min(Long::compare).orElse(null);
            return new OutboxSummary(pending, dead, oldest, oldestPending);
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

    private interface Handler {
        Object handle(String name, Object[] args);
    }

    static <T> T stub(Class<T> type, Handler handler) {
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
}
