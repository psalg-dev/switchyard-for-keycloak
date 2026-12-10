// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import org.jboss.logging.Logger;
import org.keycloak.common.Version;
import org.keycloak.common.util.Time;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.StoredEventRef;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;
import org.keycloak.switchyard.spi.singleuse.RevokedTokens;
import org.keycloak.switchyard.spi.user.DetachedFederatedUser;

/**
 * Builds a batch from the current state of the users, sessions, revoked tokens and stored events an administrator names, and sends it
 * to the proxy (R-RSY-1, R-RSY-2, R-RSY-4 … R-RSY-6).
 */
public final class Resync {

    private static final String NOTHING = "the request names no users, sessions, revoked tokens or stored events";

    private static final Logger LOG = Logger.getLogger(Resync.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The response for the administrator: the proxy's, or the SPI's own when there is none. */
    public record Outcome(int status, String contentType, String body) {
    }

    private Resync() {
    }

    /**
     * Returns why the request cannot be served, or {@code null} if it can (R-RSY-4).
     */
    /** The number of users, sessions, revoked tokens and stored events that the request names. */
    public static int entries(ResyncRequest request) {
        if (request == null) {
            return 0;
        }
        return (request.users() == null ? 0 : request.users().size()) + (request.sessions() == null ? 0 : request.sessions().size())
                + tokens(request).size() + events(request).size() + adminEvents(request).size();
    }

    public static String validate(ResyncRequest request, int maxEntries) {
        if (request == null) {
            return NOTHING;
        }
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        List<ResyncRequest.RevokedToken> tokens = tokens(request);
        List<StoredEventRef> events = events(request);
        List<StoredEventRef> adminEvents = adminEvents(request);
        int entries = entries(request);
        if (entries == 0) {
            return NOTHING;
        }
        if (entries > maxEntries) {
            return "the request names " + entries + " entries, more than the maximum of " + maxEntries;
        }
        if (users.stream().anyMatch(Resync::blank) || sessions.stream().anyMatch(s -> s == null || blank(s.id()))) {
            return "the request names a user or session without an ID";
        }
        if (tokens.stream().anyMatch(t -> t == null || blank(t.id()) || t.expiresAt() == null)) {
            return "the request names a revoked token without an ID or expiry time";
        }
        if (Stream.concat(events.stream(), adminEvents.stream()).anyMatch(e -> e == null || blank(e.id()) || e.time() <= 0)) {
            return "the request names a stored event without an ID or time";
        }
        return null;
    }

    private static List<StoredEventRef> events(ResyncRequest request) {
        return request.events() == null ? List.of() : request.events();
    }

    private static List<StoredEventRef> adminEvents(ResyncRequest request) {
        return request.adminEvents() == null ? List.of() : request.adminEvents();
    }

    private static List<ResyncRequest.RevokedToken> tokens(ResyncRequest request) {
        return request.revokedTokens() == null ? List.of() : request.revokedTokens();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Reads and sends the batch under the guard; a validated request is expected (R-RSY-2).
     */
    public static Outcome send(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, ResyncRequest request) {
        Span span = Tracing.startDispatch(session);
        try (Scope ignored = span.makeCurrent()) {
            Outcome outcome = guardAndSend(session, realm, dispatcher, request);
            Tracing.outcome(span, outcome.status() / 100 == 2 ? "sent" : "rejected");
            return outcome;
        } finally {
            span.end();
        }
    }

    /**
     * Writes an outbox entry for each user and session that the request names instead of sending them, which the relay sends with their
     * state then; a validated request that names only users and sessions is expected (R-RSY-11).
     */
    public static Outcome outbox(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, ResyncRequest request) {
        if (!tokens(request).isEmpty() || !events(request).isEmpty() || !adminEvents(request).isEmpty()) {
            return error(400, "invalid_request", "a resync into the outbox names only users and sessions");
        }
        List<OutboxEntry.New> entries = OutboxEntries.snapshots(realm.getId(), request.users() == null ? List.of() : request.users(),
                request.sessions() == null ? List.of() : request.sessions(), new OutboxEntries.Metadata(Tracing.traceparent(), "resync into the outbox"),
                Instant.ofEpochMilli(Time.currentTimeMillis()));
        dispatcher.outbox().write(session, entries);
        dispatcher.metrics().outboxWritten(entries.size());
        LOG.infof("Resync in realm %s into the outbox: %d entries", realm.getName(), entries.size());
        try {
            return new Outcome(202, "application/json", MAPPER.writeValueAsString(Map.of("outcome", "outbox", "entries", entries.size())));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Outcome guardAndSend(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, ResyncRequest request) {
        List<String> users = request.users() == null ? List.of() : request.users();
        List<ResyncRequest.Session> sessions = request.sessions() == null ? List.of() : request.sessions();
        Set<String> lockedUsers = new LinkedHashSet<>(users);
        sessions.stream().map(ResyncRequest.Session::userId).filter(Objects::nonNull).forEach(lockedUsers::add);
        List<String> lockedSessions = sessions.stream().map(ResyncRequest.Session::id).toList();
        long deadline = System.nanoTime() + dispatcher.config().dispatchTimeout().toNanos();
        List<ResyncRequest.RevokedToken> tokens = tokens(request);
        AtomicReference<Outcome> outcome = new AtomicReference<>();
        if (lockedUsers.isEmpty() && lockedSessions.isEmpty()) {
            // R-SPI-43: revoked tokens and stored events name no user or session
            dispatcher.guard().unguarded(session, realm.getId(),
                    (guarded, guardedRealm, rows) -> outcome.set(send(guarded, guardedRealm, dispatcher, users, sessions, tokens, request, null)));
            return outcome.get() == null ? error(404, "not_found", "the realm no longer exists") : outcome.get();
        }
        boolean locked = dispatcher.guard().run(session, realm.getId(), lockedUsers, lockedSessions, deadline,
                (guarded, guardedRealm, rows) -> outcome.set(send(guarded, guardedRealm, dispatcher, users, sessions, tokens, request, rows)));
        if (!locked) {
            LOG.infof("Resync in realm %s: the guard timed out for users %s and sessions %s", realm.getName(), lockedUsers, lockedSessions);
            return error(503, "locked", "the rows of the users or sessions stayed locked for the dispatch timeout; retry the request");
        }
        return outcome.get() == null ? error(404, "not_found", "the realm no longer exists") : outcome.get();
    }

    private static Outcome send(KeycloakSession session, RealmModel realm, Dispatcher dispatcher, List<String> users,
            List<ResyncRequest.Session> sessions, List<ResyncRequest.RevokedToken> tokens, ResyncRequest request, Guard.Rows rows) {
        boolean withoutRows = rows != null && rows.isEmpty();
        try {
            List<SwitchyardPayload> items = read(session, realm, users, sessions, withoutRows ? null : rows);
            addRevokedTokens(session, tokens, items);
            if (!events(request).isEmpty() || !adminEvents(request).isEmpty()) {
                items.addAll(storedEvents(session.getProvider(EventStoreProvider.class), realm.getId(), request));
            }
            UUID batchId = UUID.randomUUID();
            SwitchyardBatch batch = CaptureContext.batch(batchId, dispatcher, realm, items, Boolean.TRUE, withoutRows);
            byte[] body = MAPPER.writeValueAsBytes(batch);
            BatchSummary summary = BatchSummary.of(batchId, realm.getName(), batch.items());
            ClusterName source = dispatcher.config().cluster();
            Tracing.describe(Span.current(), batchId, realm.getName(), source, source.peer(), Version.VERSION, batch.items(), !withoutRows);
            if (withoutRows) {
                dispatcher.sentWithoutRows(summary);
            }
            HttpResponse<String> response = dispatcher.resync(realm.getName(), body);
            LOG.infof("Resync of %s: the destination responded %d", summary, response.statusCode());
            return new Outcome(response.statusCode(), response.headers().firstValue("Content-Type").orElse("text/plain"), response.body());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (HttpTimeoutException e) {
            return error(502, "dispatch_failed", "the destination did not answer within the dispatch timeout; request the resync again");
        } catch (IOException e) {
            return error(502, "dispatch_failed", "the destination could not be reached: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(502, "dispatch_failed", "interrupted while waiting for the destination");
        }
    }

    // R-RSY-1: users with all their sessions first, then each session in both forms, a session's user ahead of its first SESSION_SYNC
    // R-SPI-32: under the lock, a session without a row is gone
    private static List<SwitchyardPayload> read(KeycloakSession session, RealmModel realm, List<String> users, List<ResyncRequest.Session> sessions,
            Guard.Rows rows) {
        List<SwitchyardPayload> items = new ArrayList<>();
        Set<String> emittedUsers = new HashSet<>();
        Set<String> emittedSessions = new HashSet<>();
        for (String userId : users) {
            UserModel user = addUser(session, realm, userId, emittedUsers, items);
            if (user != null) {
                addAllSessions(session, realm, user, emittedSessions, items);
            }
        }
        for (ResyncRequest.Session requested : sessions) {
            for (boolean offline : new boolean[] {false, true}) {
                if (emittedSessions.contains(key(requested.id(), offline))) {
                    continue;
                }
                UserSessionModel userSession = rows != null && !rows.session(requested.id(), offline) ? null
                        : offline
                        ? session.sessions().getOfflineUserSession(realm, requested.id())
                        : session.sessions().getUserSession(realm, requested.id());
                if (userSession == null) {
                    items.add(new SessionLogout(requested.id(), requested.userId(), offline ? Boolean.TRUE : null));
                } else {
                    UserModel user = userSession.getUser();
                    if (user != null) {
                        addUser(session, realm, user.getId(), emittedUsers, items);
                    }
                    items.add(SnapshotReader.session(userSession));
                }
            }
        }
        return items;
    }

    // R-RSY-5: only what the source still has, so a resync never revokes a token that was not revoked
    private static void addRevokedTokens(KeycloakSession session, List<ResyncRequest.RevokedToken> tokens, List<SwitchyardPayload> items) {
        long now = Time.currentTimeMillis();
        for (ResyncRequest.RevokedToken token : tokens) {
            if (token.expiresAt() > now && RevokedTokens.contains(session, token.id())) {
                items.add(new TokenRevoke(token.id(), token.expiresAt()));
            }
        }
    }

    // R-RSY-6: the events as stored, found by the time index; an event the store no longer holds is skipped
    static List<SwitchyardPayload> storedEvents(EventStoreProvider store, String realmId, ResyncRequest request) {
        List<SwitchyardPayload> items = new ArrayList<>();
        for (StoredEventRef ref : events(request)) {
            store.createQuery().realm(realmId).fromDate(ref.time()).toDate(ref.time()).getResultStream()
                    .filter(event -> ref.id().equals(event.getId())).findFirst()
                    .ifPresent(event -> items.add(CaptureContext.stored(event)));
        }
        for (StoredEventRef ref : adminEvents(request)) {
            store.createAdminQuery().realm(realmId).fromTime(ref.time()).toTime(ref.time()).getResultStream()
                    .filter(event -> ref.id().equals(event.getId())).findFirst()
                    .ifPresent(event -> items.add(CaptureContext.stored(event, event.getRepresentation() != null)));
        }
        return items;
    }

    // D-28: the target removes the user's sessions that the USER_SESSIONS item does not list
    private static void addAllSessions(KeycloakSession session, RealmModel realm, UserModel user, Set<String> emittedSessions, List<SwitchyardPayload> items) {
        List<UserSessionModel> online = session.sessions().getUserSessionsStream(realm, user).toList();
        List<UserSessionModel> offline = session.sessions().getOfflineUserSessionsStream(realm, user).toList();
        for (UserSessionModel userSession : online) {
            emittedSessions.add(key(userSession.getId(), false));
            items.add(SnapshotReader.session(userSession));
        }
        for (UserSessionModel userSession : offline) {
            emittedSessions.add(key(userSession.getId(), true));
            items.add(SnapshotReader.session(userSession));
        }
        items.add(new UserSessions(user.getId(), online.stream().map(UserSessionModel::getId).toList(),
                offline.stream().map(UserSessionModel::getId).toList()));
    }

    static String key(String sessionId, boolean offline) {
        return (offline ? "offline:" : "online:") + sessionId;
    }

    // Adds the user's item once; returns the model whose sessions follow it, or null if the item is a USER_DELETE or was added before
    static UserModel addUser(KeycloakSession session, RealmModel realm, String userId, Set<String> emittedUsers, List<SwitchyardPayload> items) {
        if (!emittedUsers.add(userId)) {
            return null;
        }
        UserModel local = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
        SwitchyardPayload item = userItem(session, realm, userId, local);
        items.add(item);
        if (local != null) {
            return local;
        }
        return item instanceof FederatedUserUpsert federated ? DetachedFederatedUser.of(userId, federated.federationLink()) : null;
    }

    /**
     * The item of a user: a {@code USER_UPSERT} for a user with a local row, a {@code FEDERATED_USER_UPSERT} from federated storage for a user ID
     * of a federation, with empty sets if federated storage holds nothing for it, and a {@code USER_DELETE} otherwise (R-RSY-1).
     * It never calls the user federation provider.
     */
    static SwitchyardPayload userItem(KeycloakSession session, RealmModel realm, String userId, UserModel local) {
        if (local != null) {
            return SnapshotReader.user(session, realm, local);
        }
        if (!StorageId.isLocalStorage(userId)) {
            return SnapshotReader.federatedUser(session, realm, userId);
        }
        return new UserDelete(userId);
    }

    private static Outcome error(int status, String error, String reason) {
        try {
            return new Outcome(status, "application/json", MAPPER.writeValueAsString(Map.of("error", error, "reason", reason)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
