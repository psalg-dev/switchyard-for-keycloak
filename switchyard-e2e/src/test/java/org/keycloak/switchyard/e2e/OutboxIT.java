// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.Jaeger.Trace;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The outbox of Keycloak 26.7 and later (T-301): what a cluster cannot send waits in its database, the relay sends it once the proxy answers,
 * an administrator requeues and removes dead letters, and sleeping or a clone of the other cluster's database purges entries.
 * Keycloak 26.6 has no outbox table and only logs.
 */
class OutboxIT {

    private static final String OUTBOX = REALM_PATH + "/switchyard/outbox";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @AfterEach
    void restore() {
        ProxyNode proxy = environment.proxy();
        if (!"RECORDING".equals(proxy.status().path("capture").asText())) {
            proxy.capture("RECORDING");
        }
        if (environment.greenNode() == null) {
            environment.restartGreen();
        }
        if (E2eSettings.atLeast(E2eSettings.load().greenVersion(), "26.7.0")) {
            environment.greenNode().admin().send("DELETE", OUTBOX + "?all=true", "");
        }
        awaitCapture("RECORDING");
        awaitDelivered();
    }

    @Test
    void pausedProxyLeavesEntriesThatTheRelaySends() {
        assumeTrue(E2eSettings.atLeast(E2eSettings.load().greenVersion(), "26.7.0"), "GREEN has an outbox from Keycloak 26.7 on");
        boolean blueOutbox = E2eSettings.atLeast(E2eSettings.load().blueVersion(), "26.7.0");
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser onGreen = createUser(blueNode);
        TestUser onBlue = createUser(blueNode);
        awaitDelivered();
        long startMicros = System.currentTimeMillis() * 1000;

        String greenSid;
        String blueSid;
        environment.proxy().pause();
        try {
            greenSid = sid(new Browser(environment.publicUrl(), greenNode.baseUrl()).login(onGreen.username(), onGreen.password(), clientSecret));
            blueSid = sid(new Browser(environment.publicUrl(), blueNode.baseUrl()).login(onBlue.username(), onBlue.password(), clientSecret));

            assertTrue(entities(greenNode.admin().get(OUTBOX).get("pending")).contains("session:" + greenSid), "the login's session waits on GREEN");
            HttpResponse<String> blueList = blueNode.admin().send("GET", OUTBOX, "");
            if (blueOutbox) {
                assertEquals(200, blueList.statusCode(), blueList.body());
            } else {
                assertEquals(409, blueList.statusCode(), blueList.body());
                assertTrue(blueList.body().contains("no_outbox"), blueList.body());
                assertTrue(blueNode.logs().contains("Dispatch failed for batch"), "Keycloak 26.6 logs what it cannot send");
            }
        } finally {
            environment.proxy().unpause();
        }

        awaitNoEntries(greenNode, "session:" + greenSid);
        Await.until(TIMEOUT, "GREEN's session on BLUE", () -> session(blueNode, onGreen.id(), greenSid) != null);
        if (blueOutbox) {
            awaitNoEntries(blueNode, "session:" + blueSid);
            Await.until(TIMEOUT, "BLUE's session on GREEN", () -> session(greenNode, onBlue.id(), blueSid) != null);
        }

        Jaeger jaeger = new Jaeger(environment);
        AtomicReference<String> linked = new AtomicReference<>();
        Await.until(TIMEOUT, "a relay span of GREEN that links to the trace of an entry", () -> {
            for (Trace trace : jaeger.traces("keycloak-green", "switchyard relay", startMicros)) {
                for (JsonNode span : trace.all("switchyard relay")) {
                    for (JsonNode reference : span.path("references")) {
                        String traceId = reference.path("traceID").asText();
                        if (!traceId.isEmpty() && !traceId.equals(trace.id())) {
                            linked.set(traceId);
                            return true;
                        }
                    }
                }
            }
            return false;
        });
        Trace entryTrace = jaeger.trace(linked.get());
        assertTrue(entryTrace.spans().stream().anyMatch(span -> "keycloak-green".equals(entryTrace.service(span))),
                "the linked trace is the request on GREEN that wrote the entry");
    }

    @Test
    void deadLettersAreRequeuedRemovedAndPurgedWhileLaterChangesGoThrough() {
        assumeTrue(E2eSettings.atLeast(E2eSettings.load().greenVersion(), "26.7.0"), "GREEN has an outbox from Keycloak 26.7 on");
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        List<TestUser> users = List.of(createUser(blueNode), createUser(blueNode), createUser(blueNode));
        awaitDelivered();

        List<String> sids = new ArrayList<>();
        List<String> refreshTokens = new ArrayList<>();
        environment.proxy().pause();
        try {
            for (TestUser user : users) {
                JsonNode tokens = new Browser(environment.publicUrl(), greenNode.baseUrl()).login(user.username(), user.password(), clientSecret);
                refreshTokens.add(tokens.get("refresh_token").asText());
                sids.add(sid(tokens));
            }
            for (String sid : sids) {
                // an entry the relay cannot read, as a payload of another release or a damaged row would be
                environment.queryGreenDatabase("UPDATE outbox_entry SET payload = 'x' || payload WHERE entry_kind = 'switchyard:GREEN' AND owner_id = '"
                        + "session:" + sid + "'");
            }
        } finally {
            environment.proxy().unpause();
        }

        // each login leaves two entries of its session: the login's, and the token's that waits behind it
        List<String> sessions = sids.stream().map(sid -> "session:" + sid).toList();
        Await.until(TIMEOUT, "the three sessions dead letters on GREEN", () -> {
            JsonNode listed = greenNode.admin().get(OUTBOX);
            return entities(listed.get("pending")).stream().noneMatch(sessions::contains)
                    && entities(listed.get("deadLetters")).containsAll(sessions);
        });
        int deadLetters = deadLetters(greenNode).size();
        Await.until(TIMEOUT, "the dead letters in the proxy's status",
                () -> environment.proxy().status().get("targets").get("GREEN").get("capture").path("outbox").path("deadLetters").asLong() == deadLetters);

        new Browser(environment.publicUrl(), greenNode.baseUrl()).refresh(refreshTokens.get(0), clientSecret);
        Await.until(TIMEOUT, "a later change of a dead-lettered session on BLUE", () -> session(blueNode, users.get(0).id(), sids.get(0)) != null);

        // requeue the second after repairing it, remove the third, and leave the first for the sleep
        List<String> repaired = deadLetterIds(greenNode, sids.get(1));
        for (String id : repaired) {
            environment.queryGreenDatabase("UPDATE outbox_entry SET payload = substr(payload, 2) WHERE id = '" + id + "'");
        }
        HttpResponse<String> requeued = greenNode.admin().send("POST", OUTBOX + "/requeue?" + query(repaired), "");
        assertEquals(200, requeued.statusCode(), requeued.body());
        assertTrue(requeued.body().contains("\"requeued\":" + repaired.size()), requeued.body());
        Await.until(TIMEOUT, "the requeued session on BLUE", () -> session(blueNode, users.get(1).id(), sids.get(1)) != null);

        List<String> removing = deadLetterIds(greenNode, sids.get(2));
        HttpResponse<String> removed = greenNode.admin().send("DELETE", OUTBOX + "?" + query(removing), "");
        assertEquals(200, removed.statusCode(), removed.body());
        assertTrue(removed.body().contains("\"removed\":" + removing.size()), removed.body());
        assertEquals(List.of(sessions.get(0)), entities(deadLetters(greenNode)).stream().distinct().toList(), "the first session's dead letters stay");

        environment.proxy().capture("SLEEPING");
        awaitCapture("SLEEPING");
        awaitOutboxEmpty(greenNode);
        Await.until(TIMEOUT, "GREEN's log of the purge", () -> greenNode.logs().contains("outbox entries, as it sleeps now"));
    }

    @Test
    void cloneOfTheOtherClusterDropsItsEntries() {
        assumeTrue(E2eSettings.atLeast(E2eSettings.load().greenVersion(), "26.7.0"), "GREEN has an outbox from Keycloak 26.7 on");
        KeycloakNode greenNode = environment.greenNode();
        String realmId = greenNode.admin().get(REALM_PATH).get("id").asText();
        String id = UUID.randomUUID().toString();
        // an entry BLUE wrote before the clone; the restart sees it as a GREEN node starting on the cloned database does
        environment.queryGreenDatabase("INSERT INTO outbox_entry (id, entry_kind, realm_id, owner_id, correlation_id, entry_type, payload, status, attempts,"
                + " next_attempt_at, created_at) VALUES ('" + id + "', 'switchyard:BLUE', '" + realmId + "', 'user:" + UUID.randomUUID() + "', '"
                + UUID.randomUUID() + "', 'snapshot', '{}', 'PENDING', 0, now(), now())");
        assertEquals("1", environment.queryGreenDatabase("SELECT count(*) FROM outbox_entry WHERE id = '" + id + "'").strip());

        KeycloakNode restarted = environment.restartGreen();

        assertEquals("0", environment.queryGreenDatabase("SELECT count(*) FROM outbox_entry WHERE id = '" + id + "'").strip());
        assertTrue(restarted.logs().contains("Switchyard deleted 1 outbox entries of the other cluster, which this database inherited"),
                "GREEN logs the purge");
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static List<String> entities(JsonNode entries) {
        return entries.valueStream().map(entry -> entry.get("entity").asText()).toList();
    }

    private static JsonNode deadLetters(KeycloakNode node) {
        return node.admin().get(OUTBOX).get("deadLetters");
    }

    private static List<String> deadLetterIds(KeycloakNode node, String sid) {
        List<String> ids = deadLetters(node).valueStream().filter(entry -> ("session:" + sid).equals(entry.get("entity").asText()))
                .map(entry -> entry.get("id").asText()).toList();
        assertFalse(ids.isEmpty(), "dead letters of session " + sid);
        return ids;
    }

    private static String query(List<String> ids) {
        return String.join("&", ids.stream().map(id -> "id=" + id).toList());
    }

    private static void awaitNoEntries(KeycloakNode node, String entity) {
        Await.until(TIMEOUT, node.name() + " without entries of " + entity, () -> {
            JsonNode listed = node.admin().get(OUTBOX);
            return !entities(listed.get("pending")).contains(entity) && !entities(listed.get("deadLetters")).contains(entity);
        });
    }

    private static void awaitOutboxEmpty(KeycloakNode node) {
        Await.until(TIMEOUT, node.name() + "'s outbox empty", () -> {
            JsonNode listed = node.admin().get(OUTBOX);
            return listed.get("pending").isEmpty() && listed.get("deadLetters").isEmpty();
        });
    }

    private static void awaitCapture(String state) {
        Await.until(TIMEOUT, "both clusters " + state, () -> {
            JsonNode targets = environment.proxy().status().get("targets");
            return state.equals(targets.get("BLUE").get("capture").path("state").asText())
                    && state.equals(targets.get("GREEN").get("capture").path("state").asText());
        });
    }
}
