// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.capture.CaptureStates;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.capture.Resync;
import org.keycloak.switchyard.spi.outbox.NoOutbox;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;

// R-RSY-11
class ResyncResourceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] FLAGGED = "{\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u2\"}],\"outbox\":true}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UNFLAGGED = "{\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u2\"}]}".getBytes(StandardCharsets.UTF_8);

    private final MemoryOutbox outbox = new MemoryOutbox();

    @Test
    void flaggedResyncWritesAnEntryPerUserAndSessionForm() throws Exception {
        Resync.Outcome outcome = ResyncResource.outcome(null, realm(), Optional.of(dispatcher(outbox)), 100, FLAGGED, true);

        assertEquals(202, outcome.status(), outcome.body());
        assertEquals(3, MAPPER.readTree(outcome.body()).get("entries").asInt());
        assertEquals("outbox", MAPPER.readTree(outcome.body()).get("outcome").asText());
        assertEquals(List.of(OwnerKeys.user("u1"), OwnerKeys.session("s1"), OwnerKeys.session("s1")),
                outbox.written.stream().map(OutboxEntry.New::ownerKey).toList());
        OutboxEntry.New offline = outbox.written.get(2);
        assertEquals(OwnerKeys.user("u2"), offline.containerKey());
        assertEquals(new OutboxEntries.Snapshot("u2", "s1", true), OutboxEntries.snapshot(offline.payload()));
        assertEquals("realm-id", offline.realmId());
    }

    @Test
    void flaggedResyncOnKeycloakWithoutOutboxIsSent() {
        Resync.Outcome flagged = ResyncResource.outcome(null, realm(), Optional.of(dispatcher(NoOutbox.INSTANCE)), 100, FLAGGED, true);

        assertEquals(503, flagged.status());
        assertTrue(flagged.body().contains("\"locked\""), flagged.body());
        assertEquals(flagged, ResyncResource.outcome(null, realm(), Optional.of(dispatcher(NoOutbox.INSTANCE)), 100, UNFLAGGED, true));
    }

    @Test
    void onlyTheProxyWritesIntoTheOutbox() {
        Resync.Outcome outcome = ResyncResource.outcome(null, realm(), Optional.of(dispatcher(outbox)), 100, FLAGGED, false);

        assertEquals(503, outcome.status(), "sent, and its guard timed out");
        assertTrue(outbox.written.isEmpty());
    }

    @Test
    void flaggedResyncOfRevokedTokensIsRefused() {
        byte[] tokens = "{\"revokedTokens\":[{\"id\":\"t1\",\"expiresAt\":1}],\"outbox\":true}".getBytes(StandardCharsets.UTF_8);

        assertEquals(400, ResyncResource.outcome(null, realm(), Optional.of(dispatcher(outbox)), 100, tokens, true).status());
        assertTrue(outbox.written.isEmpty());
    }

    // a guard whose lock always times out, so a send answers as today's resync does without touching the database
    private static Dispatcher dispatcher(Outbox outbox) {
        Guard timedOut = new Guard() {
            @Override
            public boolean run(KeycloakSession origin, String realmId, Collection<String> users, Collection<String> sessions, long deadlineNanos,
                    Work work) {
                return false;
            }
        };
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE, URI.create("http://127.0.0.1:9"), "a-shared-secret-of-at-least-32-bytes",
                Duration.ofMillis(100), SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES, SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL,
                new SecretKeySpec(new byte[32], "AES"), Duration.ofSeconds(5), Duration.ofHours(1)), timedOut, outbox);
        CaptureStates.recording(dispatcher);
        return dispatcher;
    }

    private static RealmModel realm() {
        return (RealmModel) Proxy.newProxyInstance(RealmModel.class.getClassLoader(), new Class<?>[] {RealmModel.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getId" -> "realm-id";
                    case "getName" -> "realm";
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class MemoryOutbox implements Outbox {

        final List<OutboxEntry.New> written = new ArrayList<>();

        @Override
        public boolean durable() {
            return true;
        }

        @Override
        public void write(KeycloakSession session, List<OutboxEntry.New> entries) {
            written.addAll(entries);
        }

        @Override
        public Set<String> pendingOwners(KeycloakSession session, Collection<String> ownerKeys) {
            throw new UnsupportedOperationException();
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
}
