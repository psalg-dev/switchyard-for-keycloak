// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The targets in this test never become ready, so the delivery worker leaves the stored batches alone. */
@QuarkusTest
class StatusTest {

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    NodeReports nodeReports;

    @Inject
    ObjectMapper mapper;

    private static Vertx vertx;
    private static FakeCluster blue;

    @BeforeAll
    static void startBlue() throws Exception {
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, 18081, CaptureState.SLEEPING, true);
        blue.start();
    }

    @AfterAll
    static void stopBlue() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        // the stub is gone, so the next test class of this application must not find BLUE ready from it
        ReadinessMonitor readiness = Arc.container().instance(ReadinessMonitor.class).get();
        await("BLUE no longer ready").atMost(Duration.ofSeconds(10)).until(() -> !readiness.isReady(ClusterName.BLUE));
    }

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status"));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode status() throws Exception {
        var response = get("Bearer test-secret-at-least-32-bytes-long");
        assertEquals(200, response.statusCode());
        return mapper.readTree(response.body());
    }

    private long store(String realm, String user) {
        return store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4",
                "0123456789abcdef", realm, 1L, List.of(user), List.of("secret-session-id"), null, List.of(SwitchyardItem.of(new SessionLogout("secret-session-id", user), NONCE, BODY)), null, null));
    }

    /** Spills GREEN's queue and parks a key of a write on GREEN, as a cluster behind its spill does. */
    private void spillGreenWithAParkedKey() {
        store.purge(ClusterName.GREEN);
        for (int i = 0; i < 4; i++) {
            store.store(batch(ClusterName.BLUE, "spill-u" + i), 100, new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true), false);
        }
        store.store(InMemoryEventStoreTest.itemBatch(ClusterName.GREEN, InMemoryEventStoreTest.upsert("parked-u")), 1,
                new SwitchyardEventStore.Limits(1_000_000, 1_000_000, false, true), false);
        // the writer thread writes the spilled batch to disk after the store returns
        await("the spilled batch on the disk").pollInterval(Duration.ofMillis(2)).until(() -> store.stats(ClusterName.GREEN).diskBytes() != 0);
    }

    // R-STA-23
    @Test
    void reportsPerTargetTheSpillTheParkedKeysAndTheResync() throws Exception {
        try {
            spillGreenWithAParkedKey();

            JsonNode spill = status().get("targets").get("GREEN").get("spill");
            assertTrue(spill.get("spilling").asBoolean());
            assertEquals(1, spill.get("spilledBatches").asLong());
            assertEquals(100, spill.get("spilledBytes").asLong());
            assertTrue(spill.get("diskBytes").asLong() > 0, spill.toString());
            assertEquals(300, spill.get("memoryBytes").asLong());
            assertTrue(spill.get("behindSpill").asBoolean());
            assertEquals(1, spill.get("parkedKeys").asLong());
            assertFalse(spill.get("resyncRunning").asBoolean());
            assertEquals(0, spill.get("lostBatches").asLong());
            assertFalse(spill.get("needsClone").asBoolean());
            assertEquals(4, status().get("targets").get("GREEN").get("pending").asLong(), "a spilled batch counts as pending");
            JsonNode blue = status().get("targets").get("BLUE").get("spill");
            assertFalse(blue.get("spilling").asBoolean());
            assertEquals(0, blue.get("spilledBatches").asLong());
        } finally {
            store.purge(ClusterName.GREEN);
        }
        JsonNode after = status().get("targets").get("GREEN").get("spill");
        assertFalse(after.get("spilling").asBoolean());
        assertEquals(0, after.get("parkedKeys").asLong());
        assertFalse(after.get("behindSpill").asBoolean());
    }

    @Test
    void reportsModeCountsAndFailedBatchesWithoutContents() throws Exception {
        JsonNode before = status().get("targets").get("GREEN");
        long pendingBefore = before.get("pending").asLong();
        long deliveredBefore = before.get("delivered").asLong();
        long failedBefore = before.get("failed").asLong();

        long first = store("status-realm", "status-u1");
        long second = store("status-realm", "status-u2");
        long third = store("status-realm", "status-u3");
        long fourth = store("status-realm", "status-u4");
        assertTrue(store.claim(ClusterName.GREEN, first).isPresent());
        store.complete(first, DeliveryOutcome.APPLIED, null);
        assertTrue(store.claim(ClusterName.GREEN, second).isPresent());
        store.complete(second, DeliveryOutcome.FAILED, "unknown type");
        assertTrue(store.claim(ClusterName.GREEN, third).isPresent());
        store.release(third, Duration.ofHours(1), "connection refused");

        JsonNode root = status();
        assertEquals(modes.current().mode().name(), root.get("mode").asText());
        JsonNode advice = root.get("advice");
        assertTrue(advice.isArray() && advice.size() > 0);
        for (String field : List.of("code", "cluster", "command", "blockedBy", "notBefore")) {
            assertTrue(advice.get(0).has(field), field);
        }
        assertTrue(advice.get(0).get("blockedBy").isArray());
        assertEquals(ConfigProvider.getConfig().getValue("quarkus.application.version", String.class), root.get("proxyVersion").asText());
        JsonNode target = root.get("targets").get("GREEN");
        assertFalse(target.get("ready").asBoolean());
        assertEquals(pendingBefore + 2, target.get("pending").asLong());
        assertEquals(deliveredBefore + 1, target.get("delivered").asLong());
        assertEquals(failedBefore + 1, target.get("failed").asLong());
        assertEquals(0, target.get("failedBatchesOmitted").asLong());
        assertEquals(0, target.get("inFlight").asLong());
        assertEquals("connection refused", target.get("lastError").asText());
        assertTrue(target.get("oldestPendingSeqId").asLong() <= third);
        assertTrue(fourth > third);

        JsonNode failure = null;
        for (JsonNode f : target.get("failedBatches")) {
            if (f.get("seqId").asLong() == second) {
                failure = f;
            }
        }
        assertTrue(failure != null, "failed batch is listed");
        assertEquals("status-realm", failure.get("realm").asText());
        assertEquals("BLUE", failure.get("sourceCluster").asText());
        assertEquals("unknown type", failure.get("reason").asText());
        assertTrue(failure.has("batchId"));
        assertTrue(failure.get("resync").has("users"));
        assertEquals(6, failure.size());
        assertEquals("secret-session-id", failure.get("resync").get("sessions").get(0).get("id").asText());
        assertFalse(get("Bearer test-secret-at-least-32-bytes-long").body().contains("\"body\""));

        assertTrue(root.get("targets").get("BLUE").has("pending"));
    }

    // R-STA-28
    @Test
    void showsTheOutboxCountsAndTheAgeOfTheOldestEntry() {
        long created = System.currentTimeMillis() - 5_000;
        blue.outbox = ",\"outbox\":{\"pending\":2,\"deadLetters\":1,\"oldestCreatedAt\":" + created + "}";
        try {
            JsonNode outbox = await("the outbox counts").pollInterval(Duration.ofMillis(20))
                    .until(() -> status(), r -> r != null && r.get("targets").get("BLUE").get("capture").has("outbox"))
                    .get("targets").get("BLUE").get("capture").get("outbox");
            assertEquals(2, outbox.get("pending").asLong());
            assertEquals(1, outbox.get("deadLetters").asLong());
            assertTrue(outbox.get("oldestAgeMillis").asLong() >= 5_000);
        } finally {
            resetBlueOutbox();
        }
    }

    private JsonNode awaitOutbox(ClusterName cluster, String state) {
        return await("outbox state " + state).pollInterval(Duration.ofMillis(20))
                .until(() -> status().get("targets").get(cluster.name()), t -> state.equals(t.get("capture").get("outboxState").asText()));
    }

    /** The proxy keeps the last report, so a later test must not find the counts of this one. */
    private void resetBlueOutbox() {
        blue.outbox = "";
        awaitOutbox(ClusterName.BLUE, "UNAVAILABLE");
    }

    private String page() throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/")).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static String pageRow(String body, String cluster) {
        int from = body.indexOf("<th>Pending outbox entries</th>");
        int start = body.indexOf("<tr><td>" + cluster + "</td>", from);
        return body.substring(start, body.indexOf("</tr>", start));
    }

    // R-STA-8, R-STA-31, R-STA-33
    @Test
    void anOutboxWithEntriesOrDeadLettersGivesItsOwnCodesAndTheSameVerdictOnThePage() throws Exception {
        try {
            blue.outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":0}";
            JsonNode empty = awaitOutbox(ClusterName.BLUE, "REPORTED");
            assertEquals(0, empty.get("capture").get("outbox").get("pending").asLong());
            assertFalse(strings(empty.get("codes")).contains("OUTBOX_PENDING") || strings(empty.get("codes")).contains("OUTBOX_DEAD_LETTERS"));
            assertTrue(pageRow(page(), "BLUE").matches("(?s).*<td>0</td><td>0</td><td>none</td>.*"), pageRow(page(), "BLUE"));

            long created = System.currentTimeMillis() - 5_000;
            blue.outbox = ",\"outbox\":{\"pending\":2,\"deadLetters\":0,\"oldestCreatedAt\":" + created + "}";
            JsonNode pending = await("pending entries").pollInterval(Duration.ofMillis(20))
                    .until(() -> status().get("targets").get("BLUE"), t -> strings(t.get("codes")).contains("OUTBOX_PENDING"));
            assertFalse(strings(pending.get("codes")).contains("OUTBOX_DEAD_LETTERS"));
            assertEquals("ATTENTION", pending.get("verdict").asText());
            assertTrue(pageRow(page(), "BLUE").matches("(?s).*<td>2</td><td>0</td><td>[5-9] s</td>.*"), pageRow(page(), "BLUE"));
            assertTrue(page().contains("<strong class=\"Attention\">Attention</strong>: 2 entries pending in the outbox"), page());

            blue.outbox = ",\"outbox\":{\"pending\":2,\"deadLetters\":1,\"oldestCreatedAt\":" + created + "}";
            JsonNode dead = await("dead letters").pollInterval(Duration.ofMillis(20))
                    .until(() -> status().get("targets").get("BLUE"), t -> strings(t.get("codes")).contains("OUTBOX_DEAD_LETTERS"));
            assertTrue(strings(dead.get("codes")).contains("OUTBOX_PENDING"), "both conditions stay in the JSON");
            assertEquals("PROBLEM", dead.get("verdict").asText());
            assertTrue(page().contains("<strong class=\"Problem\">Problem</strong>: 1 dead letter in the outbox"), page());
            assertFalse(page().contains("secret"), "the page shows counts only");
        } finally {
            resetBlueOutbox();
        }
    }

    // R-STA-31
    @Test
    void aClusterWithoutCountsIsUnavailableNotEmptyAndRaisesNoOutboxCode() throws Exception {
        blue.outbox = "";
        JsonNode unavailable = awaitOutbox(ClusterName.BLUE, "UNAVAILABLE");
        assertFalse(unavailable.get("capture").has("outbox"));
        assertFalse(strings(unavailable.get("codes")).contains("OUTBOX_PENDING"));
        assertTrue(pageRow(page(), "BLUE").matches("(?s).*<td>unavailable</td><td>unavailable</td><td>unavailable</td>.*"), pageRow(page(), "BLUE"));
    }

    // R-STA-34
    @Test
    void showsTheObservedDirectTotalsPerSourceClusterAndWhyTheyAreIncomplete() throws Exception {
        var incarnation = UUID.randomUUID();
        JsonNode initial = status().get("targets");
        long before = directTotal(initial.get("GREEN"), "live", "acknowledged");
        long blueBefore = directTotal(initial.get("BLUE"), "live", "acknowledged");
        nodeReports.put(directReport("secret-node-name", incarnation, 1, 2));
        nodeReports.put(directReport("secret-node-name", incarnation, 2, 5));
        nodeReports.put(new NodeReport(ClusterName.GREEN, "old-node", CaptureState.RECORDING, 3_600_000L, null, null, List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1));

        var response = get("Bearer test-secret-at-least-32-bytes-long");
        JsonNode green = mapper.readTree(response.body()).get("targets").get("GREEN").get("directSends");
        assertEquals(before + 3, directTotal(mapper.readTree(response.body()).get("targets").get("GREEN"), "live", "acknowledged"));
        assertEquals(12, green.get("counts").size());
        assertFalse(green.get("complete").asBoolean());
        assertTrue(green.get("incomplete").toString().contains("UNSUPPORTED_NODES"));
        assertFalse(green.get("incomplete").toString().contains("CHECKPOINT_LIMIT"));
        assertFalse(response.body().contains(incarnation.toString()), "the status never shows an incarnation");
        assertEquals(blueBefore, directTotal(mapper.readTree(response.body()).get("targets").get("BLUE"), "live", "acknowledged"), "the other cluster has its own totals");
    }

    private NodeReport directReport(String node, UUID incarnation, long sequence, long live) {
        return new NodeReport(ClusterName.GREEN, node, CaptureState.RECORDING, 3_600_000L, null, null, List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), 1)
                .withDirectSends(new DirectSendCounts(incarnation, sequence,
                        List.of(new DirectSendCounts.Count(DirectSendCounts.Origin.LIVE, DirectSendCounts.Outcome.ACKNOWLEDGED, live))));
    }

    private static long directTotal(JsonNode target, String origin, String outcome) {
        for (JsonNode count : target.get("directSends").get("counts")) {
            if (origin.equals(count.get("origin").asText()) && outcome.equals(count.get("outcome").asText())) {
                return count.get("attempts").asLong();
            }
        }
        throw new AssertionError("no count for " + origin + " " + outcome);
    }

    @Test
    void showsTheCapturReportsAndTheDesiredState() {
        JsonNode root = await("a capture report").pollInterval(Duration.ofMillis(20))
                .until(() -> status(), r -> r != null && r.get("targets").get("BLUE").get("capture").has("state"));
        JsonNode capture = root.get("targets").get("BLUE").get("capture");
        assertTrue(capture.get("reachable").asBoolean());
        assertEquals("SLEEPING", capture.get("state").asText());
        assertTrue(capture.get("stored").asBoolean());
        assertEquals(5, capture.get("ageMillis").asLong());
        assertEquals(60000, capture.get("refreshIntervalMillis").asLong());
        assertFalse(capture.has("outbox"), "a cluster without an outbox reports none");

        JsonNode silent = root.get("targets").get("GREEN").get("capture");
        assertFalse(silent.get("reachable").asBoolean());
        assertEquals("UNAVAILABLE", silent.get("outboxState").asText());
        assertEquals(2, silent.size());
        assertTrue(root.path("capture").isMissingNode(), "the desired state is unknown while a cluster is silent and none records");
    }

    @Test
    void givesEachClusterAVerdictWithCodesAndTheSchemaVersion() throws Exception {
        await("BLUE to be ready").pollInterval(Duration.ofMillis(20)).until(() -> status().get("targets").get("BLUE").get("ready").asBoolean());
        Mode previousMode = modes.current().mode();
        try {
            assertTrue(modes.compareAndSet(previousMode, Mode.GREEN, "test"));
            JsonNode root = status();
            assertEquals(1, root.get("schemaVersion").asInt());
            JsonNode green = root.get("targets").get("GREEN");
            assertEquals("PROBLEM", green.get("verdict").asText());
            assertEquals(List.of("NOT_READY"), strings(green.get("codes")));

            assertTrue(modes.compareAndSet(Mode.GREEN, Mode.BLUE, "test"));
            green = status().get("targets").get("GREEN");
            assertEquals("OK", green.get("verdict").asText(), "not needed while Switchyard sleeps");
            assertEquals(List.of(), strings(green.get("codes")));

            JsonNode blue = status().get("targets").get("BLUE");
            boolean pending = blue.get("pending").asLong() > 0;
            assertEquals(pending ? List.of("PENDING_BATCHES") : List.of(), strings(blue.get("codes")));
            assertEquals(pending ? "ATTENTION" : "OK", blue.get("verdict").asText());
        } finally {
            modes.compareAndSet(modes.current().mode(), previousMode, "test");
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new java.util.ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    // R-STA-18
    @Test
    void showsTheWritesWithoutRulesWhenNoRulesFileIsSet() throws Exception {
        JsonNode writes = status().get("writes");
        assertTrue(writes.get("refused").isObject());
        assertTrue(writes.get("unknown").isObject());
        assertTrue(writes.has("since"));
        assertFalse(writes.has("rules"));
    }

    @Test
    void rejectsMissingOrWrongSecret() throws Exception {
        assertEquals(401, get(null).statusCode());
        assertEquals(401, get("Bearer wrong").statusCode());
    }
}
