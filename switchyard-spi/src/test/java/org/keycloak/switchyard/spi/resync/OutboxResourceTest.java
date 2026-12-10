// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.services.resources.admin.fgap.UserPermissionEvaluator;
import org.keycloak.switchyard.common.OutboxEntryView.Status;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;

// R-APL-33
class OutboxResourceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final FakeOutbox outbox = new FakeOutbox();

    @Test
    void listShowsTheEntriesByStatusWithoutTheirPayloads() throws Exception {
        outbox.entries.add(entry("a", Status.PENDING));
        outbox.entries.add(entry("b", Status.DEAD_LETTER));

        OutboxResource.Answer answer = resource(true).listed(null);

        assertEquals(200, answer.status());
        assertEquals(OutboxResource.DEFAULT_MAX, outbox.max);
        JsonNode body = MAPPER.readTree(MAPPER.writeValueAsString(answer.body()));
        assertEquals("a", body.get("pending").get(0).get("id").asText());
        assertEquals("user:u", body.get("pending").get(0).get("entity").asText());
        assertEquals("b", body.get("deadLetters").get(0).get("id").asText());
        assertEquals("unreachable", body.get("deadLetters").get(0).get("reason").asText());
        assertFalse(body.get("truncated").asBoolean());
        assertFalse(body.toString().contains("secret-payload"), body.toString());
    }

    @Test
    void listOfAFullPageSaysItIsTruncated() {
        outbox.entries.add(entry("a", Status.PENDING));

        OutboxResource.Answer answer = resource(true).listed(1);

        assertEquals(true, answer.body().get("truncated"));
        assertEquals(400, resource(true).listed(OutboxResource.MAX + 1).status());
    }

    @Test
    void requeueTakesTheNamedEntriesOrEveryDeadLetter() {
        assertEquals(200, resource(true).requeued(List.of("a", "b"), false).status());
        assertEquals(List.of("a", "b"), List.copyOf(outbox.ids));
        assertEquals("realm-id", outbox.realmId);

        assertEquals(200, resource(true).requeued(List.of(), true).status());
        assertNull(outbox.ids);
    }

    @Test
    void removeTakesTheNamedEntriesOrEveryDeadLetter() {
        assertEquals(200, resource(true).removed(List.of("a"), false).status());
        assertEquals(List.of("a"), List.copyOf(outbox.ids));

        assertEquals(200, resource(true).removed(null, true).status());
        assertNull(outbox.ids);
    }

    @Test
    void entriesMustBeNamedOrAllButNotBoth() {
        assertEquals(400, resource(true).requeued(List.of(), false).status());
        assertEquals(400, resource(true).removed(List.of("a"), true).status());
        assertEquals(0, outbox.calls);
    }

    @Test
    void everyCallNeedsTheRoleOfTheResync() {
        OutboxResource resource = resource(false);

        assertThrows(Forbidden.class, () -> resource.listed(null));
        assertThrows(Forbidden.class, () -> resource.requeued(List.of("a"), false));
        assertThrows(Forbidden.class, () -> resource.removed(null, true));
        assertEquals(0, outbox.calls);
    }

    @Test
    void withoutAnOutboxTableTheCallsRefuse() {
        outbox.durable = false;

        assertEquals("no_outbox", resource(true).listed(null).body().get("error"));
        assertEquals(409, resource(true).requeued(null, true).status());
        assertEquals(503, new OutboxResource(null, realm(), auth(true), Optional.empty(), SwitchyardMetrics.NONE).removed(null, true).status());
        assertEquals(0, outbox.calls);
    }

    private OutboxResource resource(boolean manager) {
        return new OutboxResource(null, realm(), auth(manager), Optional.of(outbox), SwitchyardMetrics.NONE);
    }

    private static OutboxEntry entry(String id, Status status) {
        return new OutboxEntry(id, "realm-id", "user:u", null, Outbox.SNAPSHOT, "secret-payload", null, status, 3,
                status == Status.DEAD_LETTER ? "unreachable" : null, Instant.ofEpochMilli(1000), status == Status.DEAD_LETTER ? null : Instant.ofEpochMilli(2000));
    }

    private static RealmModel realm() {
        return (RealmModel) Proxy.newProxyInstance(RealmModel.class.getClassLoader(), new Class<?>[] {RealmModel.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getId" -> "realm-id";
                    case "getName" -> "realm";
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static AdminPermissionEvaluator auth(boolean manager) {
        UserPermissionEvaluator users = (UserPermissionEvaluator) Proxy.newProxyInstance(UserPermissionEvaluator.class.getClassLoader(),
                new Class<?>[] {UserPermissionEvaluator.class}, (p, m, a) -> {
                    if (m.getName().equals("requireManage") && (a == null || a.length == 0)) {
                        if (!manager) {
                            throw new Forbidden();
                        }
                        return null;
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
        return (AdminPermissionEvaluator) Proxy.newProxyInstance(AdminPermissionEvaluator.class.getClassLoader(),
                new Class<?>[] {AdminPermissionEvaluator.class}, (p, m, a) -> {
                    if (m.getName().equals("users")) {
                        return users;
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class Forbidden extends RuntimeException {
    }

    private static final class FakeOutbox implements Outbox {

        final List<OutboxEntry> entries = new ArrayList<>();
        boolean durable = true;
        int calls;
        int max;
        String realmId;
        Collection<String> ids;

        @Override
        public boolean durable() {
            return durable;
        }

        @Override
        public List<OutboxEntry> list(KeycloakSession session, String realmId, int max) {
            calls++;
            this.max = max;
            this.realmId = realmId;
            return entries.stream().limit(max).toList();
        }

        @Override
        public int requeue(KeycloakSession session, String realmId, Collection<String> ids, Instant now) {
            calls++;
            this.realmId = realmId;
            this.ids = ids;
            return ids == null ? 0 : ids.size();
        }

        @Override
        public int remove(KeycloakSession session, String realmId, Collection<String> ids) {
            calls++;
            this.realmId = realmId;
            this.ids = ids;
            return ids == null ? 0 : ids.size();
        }

        @Override
        public void write(KeycloakSession session, List<OutboxEntry.New> entries) {
            throw new UnsupportedOperationException();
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
        public int purge(KeycloakSession session) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int purgeOtherClusters(KeycloakSession session) {
            throw new UnsupportedOperationException();
        }
    }
}
