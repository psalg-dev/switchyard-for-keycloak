// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.outbox;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Turns the items of a batch into outbox entries: one snapshot entry per user and per session that names the entity and holds no state
 * (R-SPI-73), and one entry per other item that holds it sealed, with the batch header fields that its sealing authenticates (R-SPI-75).
 */
public final class OutboxEntries {

    private static final ObjectMapper MAPPER = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    /** The payload of a snapshot entry: the entity's IDs, as the owner key may be a hash. */
    public record Snapshot(String userId, String sessionId, Boolean offline) {
    }

    /**
     * The payload of an entry that holds an item, which the relay sends in a batch with these header fields; the capture's time and the
     * item's index in its batch order the items of an entity, whose entries a retry can make due in another order.
     */
    public record Sealed(int schemaVersion, String realm, String sourceVersion, String keyId, SwitchyardItem item, Long capturedAt,
            Integer index) {
    }

    /** The trace context and the reason of the first failure. */
    public record Metadata(String traceparent, String reason) {
    }

    private OutboxEntries() {
    }

    /** The owner keys whose pending entries hold the batch back: each item's owner and container, and the user it names (R-SPI-76). */
    public static Set<String> owners(List<SwitchyardPayload> items) {
        Set<String> owners = new LinkedHashSet<>();
        for (SwitchyardPayload item : items) {
            Owner owner = owner(item);
            owners.add(owner.key());
            if (owner.container() != null) {
                owners.add(owner.container());
            }
            if (item.userId() != null) {
                owners.add(OwnerKeys.user(item.userId()));
            }
        }
        return owners;
    }

    /**
     * The entries of a batch whose items are {@code items}, sealed in the same order as {@code batch.items()}; each is due at
     * {@code nextAttemptAt}.
     */
    public static List<OutboxEntry.New> of(String realmId, SwitchyardBatch batch, List<SwitchyardPayload> items, Metadata metadata,
            Instant nextAttemptAt) {
        return of(realmId, batch, items, metadata, nextAttemptAt, nextAttemptAt);
    }

    /**
     * The entries of a batch, with the original capture time kept separate from the first time the relay may send them.
     */
    public static List<OutboxEntry.New> of(String realmId, SwitchyardBatch batch, List<SwitchyardPayload> items, Metadata metadata,
            Instant capturedAt, Instant nextAttemptAt) {
        if (batch.items().size() != items.size()) {
            throw new IllegalArgumentException("the batch has " + batch.items().size() + " items, not " + items.size());
        }
        String meta = json(metadata);
        String reason = metadata.reason();
        Map<String, OutboxEntry.New> snapshots = new LinkedHashMap<>();
        List<OutboxEntry.New> entries = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            SwitchyardPayload item = items.get(i);
            Owner owner = owner(item);
            switch (item) {
                case UserUpsert user -> snapshots.putIfAbsent(owner.key(), new OutboxEntry.New(realmId, owner.key(), null, Outbox.SNAPSHOT,
                        json(new Snapshot(user.userId(), null, null)), meta, nextAttemptAt, reason));
                case FederatedUserUpsert user -> snapshots.putIfAbsent(owner.key(), new OutboxEntry.New(realmId, owner.key(), null, Outbox.SNAPSHOT,
                        json(new Snapshot(user.userId(), null, null)), meta, nextAttemptAt, reason));
                case SessionSync sync -> snapshots.putIfAbsent(owner.key() + (Boolean.TRUE.equals(sync.offline()) ? ":1" : ":0"),
                        new OutboxEntry.New(realmId, owner.key(), owner.container(), Outbox.SNAPSHOT,
                                json(new Snapshot(sync.userId(), sync.sessionId(), sync.offline())), meta, nextAttemptAt, reason));
                default -> {
                    SwitchyardItem sealed = batch.items().get(i);
                    entries.add(new OutboxEntry.New(realmId, owner.key(), owner.container(), sealed.type(),
                            json(new Sealed(batch.schemaVersion(), batch.realm(), batch.sourceVersion(), batch.keyId(), sealed,
                                    capturedAt.toEpochMilli(), i)), meta, nextAttemptAt,
                            reason));
                }
            }
        }
        List<OutboxEntry.New> all = new ArrayList<>(snapshots.values());
        all.addAll(entries);
        return all;
    }

    /**
     * A snapshot entry for each user and for each session in both its online and offline form, as a resync sends them, each due at
     * {@code nextAttemptAt}; the relay reads their state when it sends them (R-RSY-11).
     */
    public static List<OutboxEntry.New> snapshots(String realmId, Collection<String> userIds, Collection<ResyncRequest.Session> sessions,
            Metadata metadata, Instant nextAttemptAt) {
        String meta = json(metadata);
        Map<String, OutboxEntry.New> snapshots = new LinkedHashMap<>();
        for (String userId : userIds) {
            String key = OwnerKeys.user(userId);
            snapshots.putIfAbsent(key, new OutboxEntry.New(realmId, key, null, Outbox.SNAPSHOT, json(new Snapshot(userId, null, null)), meta,
                    nextAttemptAt, metadata.reason()));
        }
        for (ResyncRequest.Session session : sessions) {
            String key = OwnerKeys.session(session.id());
            for (boolean offline : new boolean[] {false, true}) {
                snapshots.putIfAbsent(key + (offline ? ":1" : ":0"), new OutboxEntry.New(realmId, key, container(session.userId()), Outbox.SNAPSHOT,
                        json(new Snapshot(session.userId(), session.id(), offline)), meta, nextAttemptAt, metadata.reason()));
            }
        }
        return List.copyOf(snapshots.values());
    }

    private record Owner(String key, String container) {
    }

    // R-SPI-74: a session's entry names its user
    private static Owner owner(SwitchyardPayload item) {
        return switch (item) {
            case SessionSync sync -> new Owner(OwnerKeys.session(sync.sessionId()), container(sync.userId()));
            case SessionLogout logout -> new Owner(OwnerKeys.session(logout.sessionId()), container(logout.userId()));
            case TokenRevoke revoke -> new Owner(OwnerKeys.token(revoke.tokenId()), null);
            case SingleUsePut put -> new Owner(OwnerKeys.singleUse(put.key()), null);
            case SingleUseRemove remove -> new Owner(OwnerKeys.singleUse(remove.key()), null);
            case StoredEvent stored -> new Owner(OwnerKeys.event(stored.event().id()), null);
            case StoredAdminEvent stored -> new Owner(OwnerKeys.event(stored.event().id()), null);
            default -> {
                if (item.userId() == null) {
                    throw new IllegalArgumentException("an item of type " + SwitchyardItem.typeOf(item) + " without an owner");
                }
                yield new Owner(OwnerKeys.user(item.userId()), null);
            }
        };
    }

    private static String container(String userId) {
        return userId == null ? null : OwnerKeys.user(userId);
    }

    /** The payload of a snapshot entry. */
    public static Snapshot snapshot(String payload) {
        return read(payload, Snapshot.class);
    }

    /** The payload of an entry that holds an item. */
    public static Sealed sealed(String payload) {
        return read(payload, Sealed.class);
    }

    /** The metadata of an entry, or none when it is absent or unreadable. */
    public static Metadata metadata(String metadata) {
        if (metadata == null || metadata.isBlank()) {
            return new Metadata(null, null);
        }
        try {
            return MAPPER.readValue(metadata, Metadata.class);
        } catch (JsonProcessingException e) {
            return new Metadata(null, null);
        }
    }

    private static <T> T read(String payload, Class<T> type) {
        try {
            return MAPPER.readValue(payload, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the entry's payload is not a " + type.getSimpleName() + ": " + e.getOriginalMessage(), e);
        }
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
