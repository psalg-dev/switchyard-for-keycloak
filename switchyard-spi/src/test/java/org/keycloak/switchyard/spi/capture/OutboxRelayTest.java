// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.spi.capture.OutboxRelayFixture.items;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.models.UserModel;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.OutboxEntries;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;

/**
 * The relay sends an entity's entries in one batch under the lock, with the state read at the send, and deletes them only after the
 * destination acknowledged it (R-SPI-73 … R-SPI-75, R-SPI-77 … R-SPI-79).
 */
class OutboxRelayTest {

    private OutboxRelayFixture fixture;

    @BeforeEach
    void start() throws IOException {
        fixture = new OutboxRelayFixture(Duration.ofMillis(400), Duration.ofHours(1));
    }

    @AfterEach
    void stop() {
        fixture.close();
    }

    // R-MET-27: gauges refresh at most every ten seconds, including while the node sleeps
    @Test
    void countsForMetricsAreReadAtMostEveryTenSecondsAlsoAsleep() {
        MeterRegistry registry = new SimpleMeterRegistry();
        fixture.dispatcher.metrics(SwitchyardMetrics.of(registry));
        fixture.dispatcher.capture().update(null);
        fixture.write(upsert("user-1", "stale"));
        assertNull(fixture.dispatcher.capture().report().outbox(), "the local capture report has no cached count");

        fixture.relay.round();
        assertTrue(registry.get("switchyard.outbox.oldest.pending.age").tag("scope", "cluster").timeGauge().value(TimeUnit.SECONDS) > 0);
        fixture.write(upsert("user-2", "stale"));
        fixture.relay.round();

        assertEquals(1, fixture.outbox.summaryReads.get());
        assertTrue(fixture.bodies.isEmpty(), "a sleeping node sends nothing");
        assertNull(fixture.dispatcher.capture().report().outbox(), "the relay does not cache counts in the capture report");

        fixture.clock.addAndGet(OutboxRelay.SUMMARY_INTERVAL_MILLIS);
        fixture.relay.round();
        assertEquals(2, fixture.outbox.summaryReads.get());
        assertNull(fixture.dispatcher.capture().report().outbox());
    }

    @Test
    void shutdownDoesNotWaitIndefinitelyForABlockedRelayOrStartAnotherRound() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var relay = new OutboxRelay(fixture.dispatcher, job -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("relay was not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }, fixture.clock::get);
        var sent = new CountDownLatch(1);
        var releaseReport = new CountDownLatch(1);
        var departed = new CountDownLatch(1);
        var reporter = new NodeReporter(() -> new NodeReport(ClusterName.BLUE, "n1", CaptureState.RECORDING, 1000, null,
                new NodeReport.View(null, List.of("n1")), List.of(), null, 1), report -> {
                    if (report.departing()) {
                        departed.countDown();
                    } else {
                        sent.countDown();
                        try {
                            if (!releaseReport.await(5, TimeUnit.SECONDS)) {
                                throw new AssertionError("report was not released");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }

                });
        var pool = Executors.newSingleThreadExecutor();
        try {
            reporter.trigger();
            assertTrue(sent.await(3, TimeUnit.SECONDS));
            relay.tick();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var closing = pool.submit(() -> reporter.close(relay));
            assertTrue(departed.await(1900, TimeUnit.MILLISECONDS), "both workers share one grace period");
            closing.get(1, TimeUnit.SECONDS);
            relay.tick();
            release.countDown();
            relay.awaitStopped(TimeUnit.SECONDS.toNanos(3));
            assertEquals(1, calls.get());
        } finally {
            releaseReport.countDown();
            release.countDown();
            relay.close();
            pool.shutdownNow();
        }
    }

    @Test
    void aRelayFinishingWithinTheGracePeriodFinishesBeforeDeparture() throws Exception {
        fixture.dispatcher.capture().update(null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var events = new CopyOnWriteArrayList<String>();
        var relay = new OutboxRelay(fixture.dispatcher, job -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("relay was not released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            events.add("relay");
        }, fixture.clock::get);
        var sent = new CountDownLatch(1);
        var reporter = new NodeReporter(() -> new NodeReport(ClusterName.BLUE, "n1", CaptureState.RECORDING, 1000, null,
                new NodeReport.View(null, List.of("n1")), List.of(), null, 1), report -> {
                    if (report.departing()) {
                        events.add("departure");
                    } else {
                        sent.countDown();
                    }
                });
        var pool = Executors.newSingleThreadExecutor();
        try {
            reporter.trigger();
            assertTrue(sent.await(3, TimeUnit.SECONDS));
            relay.tick();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var closing = pool.submit(() -> reporter.close(relay));
            release.countDown();
            closing.get(3, TimeUnit.SECONDS);
            assertEquals(List.of("relay", "departure"), events);
        } finally {
            release.countDown();
            relay.close();
            pool.shutdownNow();
        }
    }

    @Test
    void expiredSendDeadlineDoesNotCountAsADirectAttempt() throws IOException {
        try (OutboxRelayFixture shortDeadline = new OutboxRelayFixture(Duration.ofNanos(1), Duration.ofHours(1))) {
            shortDeadline.direct(shortDeadline.dispatcher);
            shortDeadline.user("user-1");
            shortDeadline.write(upsert("user-1", "stale"));

            shortDeadline.relay.relayOne();

            assertTrue(shortDeadline.peerBodies.isEmpty());
            assertTrue(shortDeadline.dispatcher.directSends().counts().stream().allMatch(count -> count.attempts() == 0));
            assertEquals(1, shortDeadline.outbox.entries.values().iterator().next().attempts());
        }
    }

    // R-MET-27: the entries sent and the dead letters count once the relay's transaction commits
    @Test
    void countsSentAndDeadLetteredEntries() {
        MeterRegistry registry = new SimpleMeterRegistry();
        fixture.dispatcher.metrics(SwitchyardMetrics.of(registry));
        fixture.user("user-1");
        fixture.write(upsert("user-1", "stale"));
        fixture.write(upsert("user-1", "staler"));
        fixture.relay.round();
        fixture.status.set(422);
        fixture.write(upsert("user-1", "stale"));
        fixture.relay.round();

        assertEquals(2, registry.get("switchyard.outbox.sent").counter().count());
        assertEquals(1, registry.get("switchyard.outbox.dead.lettered").counter().count());
    }

    // R-TRC-9: the relay's span starts a trace and links to the traces of up to ten of its entries
    @Test
    void relaySpanLinksToTheTracesOfItsEntries() {
        fixture.user("user-1");
        for (int i = 0; i < 12; i++) {
            fixture.traceparent = "00-0af7651916cd43dd8448eb211c8031%02d-b7ad6b7169203331-01".formatted(i);
            fixture.write(upsert("user-1", "stale"));
        }
        fixture.traceparent = null;
        fixture.write(upsert("user-1", "stale"));

        fixture.relay.round();

        assertEquals(1, fixture.bodies.size());
        SpanData span = fixture.spans.stream().filter(s -> s.getName().equals(Tracing.RELAY_SPAN)).findFirst().orElseThrow();
        assertEquals(SpanContext.getInvalid(), span.getParentSpanContext());
        List<String> linked = span.getLinks().stream().map(LinkData::getSpanContext).map(SpanContext::getTraceId).toList();
        assertEquals(Tracing.MAX_LINKS, linked.size());
        assertTrue(linked.stream().allMatch(id -> id.startsWith("0af7651916cd43dd8448eb211c8031")), linked.toString());
        assertEquals("sent", span.getAttributes().asMap().entrySet().stream()
                .filter(e -> e.getKey().getKey().equals("switchyard.outcome")).findFirst().orElseThrow().getValue());
    }

    // R-SPI-74, R-SPI-77: one send for the session's and its user's entries, user first, the state read now
    @Test
    void sessionAndItsUserGoInOneBatchUserFirst() throws IOException {
        UserModel alice = fixture.user("user-1");
        fixture.write(upsert("user-1", "stale"),
                sessionOf("session-1", "user-1"));
        fixture.session("session-1", alice);

        fixture.relay.round();

        assertEquals(1, fixture.bodies.size());
        SwitchyardBatch batch = fixture.batches().getFirst();
        List<SwitchyardPayload> items = items(batch);
        assertEquals("name-of-user-1", assertInstanceOf(UserUpsert.class, items.get(0)).username(), "read at the send, not the captured state");
        assertEquals("session-1", assertInstanceOf(SessionSync.class, items.get(1)).sessionId());
        assertEquals(2, items.size());
        assertNull(batch.resync());
        assertNull(batch.unguarded());
        assertEquals(List.of(List.of("user-1")), fixture.lockedUsers);
        assertEquals(List.of(List.of("session-1")), fixture.lockedSessions);
        assertTrue(fixture.outbox.entries.isEmpty(), "deleted after the acknowledgement");
    }

    // R-SPI-74: a user without an entry of its own is not sent with its session
    @Test
    void sessionWithoutAUserEntryIsSentAlone() throws IOException {
        fixture.session("session-1", fixture.user("user-1"));
        fixture.write(sessionOf("session-1", "user-1"));

        fixture.relay.round();

        List<SwitchyardPayload> items = items(fixture.batches().getFirst());
        assertEquals(1, items.size());
        assertInstanceOf(SessionSync.class, items.getFirst());
        assertEquals(List.of(List.of("user-1")), fixture.lockedUsers, "the session's user is locked, as the capture's guard does");
    }

    // R-SPI-78: a missing user is a removal, a missing session a sign-out
    @Test
    void missingEntitiesAreARemovalAndASignOut() throws IOException {
        fixture.write(upsert("user-gone", "gone"),
                sessionOf("session-gone", "user-gone"));

        fixture.relay.round();

        assertEquals(List.of(new UserDelete("user-gone"), new SessionLogout("session-gone", "user-gone", null)),
                items(fixture.batches().getFirst()));
        assertTrue(fixture.outbox.entries.isEmpty());
    }

    // R-SPI-77: the entries stay until the proxy acknowledges the send
    @Test
    void entriesStayUntilTheProxyAcknowledges() throws IOException {
        fixture.session("session-1", fixture.user("user-1"));
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.status.set(503);

        fixture.relay.round();

        OutboxEntry entry = fixture.outbox.entries.values().iterator().next();
        assertEquals(1, entry.attempts());
        assertTrue(entry.lastError().contains("503"), entry.lastError());
        assertEquals(1, fixture.bodies.size(), "the round does not send the entry again before its next attempt");

        fixture.status.set(204);
        fixture.clock.addAndGet(100);
        fixture.relay.round();

        assertEquals(2, fixture.bodies.size());
        assertTrue(fixture.outbox.entries.isEmpty());
    }

    @Test
    void directRouteWaitsForThePeerCaptureReportAndSendsOnlyToThePeer() throws IOException {
        fixture.direct(fixture.dispatcher);
        fixture.dispatcher.peerReached(false);
        fixture.write(upsert("user-1", "stale"));

        fixture.relay.round();

        assertTrue(fixture.peerBodies.isEmpty());
        assertTrue(fixture.bodies.isEmpty());
        assertEquals(1, fixture.outbox.entries.size());
        assertTrue(fixture.dispatcher.directSends().counts().stream().allMatch(count -> count.attempts() == 0));

        fixture.dispatcher.peerReached(true);
        fixture.relay.round();

        assertEquals(1, fixture.peerBodies.size());
        assertTrue(fixture.bodies.isEmpty());
        assertEquals(List.of("/realms/test/switchyard/apply"), fixture.peerPaths);
        assertTrue(Long.parseLong(fixture.peerApplyBy.getFirst()) > System.currentTimeMillis());
        assertTrue(fixture.outbox.entries.isEmpty());
    }

    @Test
    void directRouteHandlesEachApplyAnswerAndDoesNotUseTheProxy() {
        fixture.direct(fixture.dispatcher);
        for (int status : List.of(204, 202, 422, 409, 503)) {
            fixture.outbox.entries.clear();
            fixture.peerBodies.clear();
            fixture.peerStatus.set(status);
            fixture.write(upsert("user-1", "stale"));

            fixture.relay.round();

            assertEquals(1, fixture.peerBodies.size(), "status " + status + ", peer paths " + fixture.peerPaths + ", proxy bodies "
                    + fixture.bodies.size());
            assertTrue(fixture.bodies.isEmpty(), "status " + status + ", peer paths " + fixture.peerPaths);
            if (status == 204 || status == 202) {
                assertTrue(fixture.outbox.entries.isEmpty(), "status " + status);
            } else {
                OutboxEntry entry = fixture.outbox.entries.values().iterator().next();
                assertEquals(status == 422 ? 0 : 1, entry.attempts(), "status " + status);
                assertEquals(status == 422 ? OutboxEntryView.Status.DEAD_LETTER : OutboxEntryView.Status.PENDING, entry.status());
            }
        }
    }

    @Test
    void directNoAnswerWaitsUntilApplyByAndItsFenceMargin() {
        fixture.direct(fixture.dispatcher);
        fixture.peerBodyDelayMillis.set(1_500);
        fixture.write(upsert("user-1", "stale"));

        assertEquals(OutboxRelay.Result.UNREACHABLE, fixture.relay.relayOne());

        OutboxEntry entry = fixture.outbox.entries.values().iterator().next();
        long applyBy = Long.parseLong(fixture.peerApplyBy.getFirst());
        assertEquals(Instant.ofEpochMilli(applyBy).plus(Dispatcher.DIRECT_APPLY_FENCE_MARGIN), entry.nextAttemptAt());
        assertEquals(1, entry.attempts());
        assertTrue(fixture.bodies.isEmpty(), "a direct failure never falls back to the proxy");
    }

    @Test
    void delayedFirstAttemptKeepsTheOriginalCaptureTime() {
        Instant capturedAt = Instant.ofEpochMilli(1_000);
        Instant retryAt = Instant.ofEpochMilli(11_000);
        List<SwitchyardPayload> items = List.of(new SessionLogout("session-1", "user-1", false));
        SwitchyardBatch batch = CaptureContext.batch(java.util.UUID.randomUUID(), fixture.dispatcher, fixture.realm, items, null, false);

        OutboxEntry.New entry = OutboxEntries.of(OutboxRelayFixture.REALM_ID, batch, items,
                new OutboxEntries.Metadata(null, "timeout"), capturedAt, retryAt).getFirst();

        assertEquals(capturedAt.toEpochMilli(), OutboxEntries.sealed(entry.payload()).capturedAt());
        assertEquals(retryAt, entry.nextAttemptAt());
    }

    // R-SPI-75: a sign-out kept sealed in its entry reaches the proxy after the node restarted, with the same item key
    @Test
    void signOutInTheEntryIsSentAfterARestart() throws IOException {
        Dispatcher before = fixture.dispatcher(Duration.ofMillis(400), Duration.ofHours(1));
        fixture.write(before, new SessionLogout("session-1", "user-1", Boolean.TRUE));

        fixture.relay.round();

        SwitchyardBatch batch = fixture.batches().getFirst();
        assertEquals(List.of(new SessionLogout("session-1", "user-1", Boolean.TRUE)), items(batch));
        assertEquals(List.of("session-1"), batch.sessionIds());
        assertTrue(fixture.outbox.entries.isEmpty());
    }

    // R-SPI-74: the user's current state goes before a terminal item of the user, which the destination needs the user for
    @Test
    void userTerminalItemFollowsTheUsersCurrentState() throws IOException {
        UserModel alice = fixture.user("user-1");
        fixture.write(new UserLogout("user-1"));
        fixture.session("session-new", alice);

        fixture.relay.round();

        List<SwitchyardPayload> items = items(fixture.batches().getFirst());
        assertInstanceOf(UserUpsert.class, items.get(0));
        assertEquals(new UserLogout("user-1"), items.get(1));
        assertEquals(2, items.size(), "the user's sessions are not sent again");
    }

    // R-SPI-73: the terminal items go in the order of their captures, though a retry made the earlier one due later
    @Test
    void terminalItemsKeepTheOrderOfTheirCaptures() throws IOException {
        fixture.write(new SingleUsePut("code-1", null, Map.of()));
        String put = fixture.outbox.entries.keySet().iterator().next();
        fixture.clock.addAndGet(1);
        fixture.write(new SingleUseRemove("code-1"));
        fixture.outbox.retryLater(null, List.of(put), Instant.ofEpochMilli(fixture.clock.get() + 50), "failed");
        fixture.clock.addAndGet(100);

        fixture.relay.round();

        assertEquals(List.of(new SingleUsePut("code-1", null, Map.of()), new SingleUseRemove("code-1")), items(fixture.batches().getFirst()));
    }

    // R-SPI-78: a user removed since leaves no item that needs the user, which the destination may never have had
    @Test
    void removedUserDropsTheItemsThatNeedIt() throws IOException {
        fixture.write(new UserLogout("user-gone"));

        fixture.relay.round();

        assertEquals(List.of(new UserDelete("user-gone")), items(fixture.batches().getFirst()));
        assertTrue(fixture.outbox.entries.isEmpty());
    }

    // R-SPI-74: a session waits while another node holds its user's entry, so it does not reach the destination before its user
    @Test
    void sessionWaitsWhileAnotherNodeSendsItsUser() throws IOException {
        fixture.session("session-1", fixture.user("user-1"));
        fixture.write(upsert("user-1", "stale"));
        fixture.clock.addAndGet(1);
        fixture.write(sessionOf("session-1", "user-1"));
        String userEntry = fixture.outbox.entries.values().stream().filter(e -> e.ownerKey().equals(OwnerKeys.user("user-1")))
                .findFirst().orElseThrow().id();
        fixture.outbox.heldElsewhere.add(userEntry);

        assertEquals(OutboxRelay.Result.BUSY, fixture.relay.relayOne());

        assertTrue(fixture.bodies.isEmpty());
        OutboxEntry session = fixture.outbox.entries.values().stream().filter(e -> !e.id().equals(userEntry)).findFirst().orElseThrow();
        assertTrue(session.lastError().contains("waits"), session.lastError());
        assertEquals(Instant.ofEpochMilli(fixture.clock.get() + 100), session.nextAttemptAt());

        fixture.outbox.heldElsewhere.clear();
        fixture.clock.addAndGet(100);
        fixture.relay.round();
        List<SwitchyardPayload> items = items(fixture.batches().getFirst());
        assertInstanceOf(UserUpsert.class, items.get(0));
        assertInstanceOf(SessionSync.class, items.get(1));
        assertTrue(fixture.outbox.entries.isEmpty());
    }

    // R-SPI-77: the send timeout bounds the whole exchange, so a proxy that holds back its body does not keep the locks
    @Test
    void sendTimeoutCoversTheResponseBody() throws IOException {
        fixture.session("session-1", fixture.user("user-1"));
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.bodyDelayMillis.set(2000);

        long start = System.nanoTime();
        assertEquals(OutboxRelay.Result.UNREACHABLE, fixture.relay.relayOne());

        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofMillis(1500)) < 0, "ended within the send timeout");
        assertEquals(1, fixture.outbox.entries.values().iterator().next().attempts());
    }

    // R-SPI-77: the lock is retried with a new claim; past half of the send timeout the entity waits for a later round
    @Test
    void lockHeldPastHalfTheSendTimeoutPostponesTheEntity() throws IOException {
        fixture.session("session-1", fixture.user("user-1"));
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.lockFailures.set(Integer.MAX_VALUE);

        assertEquals(OutboxRelay.Result.BUSY, fixture.relay.relayOne());

        assertTrue(fixture.lockedUsers.size() > 1, "retried");
        assertTrue(fixture.bodies.isEmpty());
        OutboxEntry entry = fixture.outbox.entries.values().iterator().next();
        assertEquals(1, entry.attempts());
        assertEquals(Instant.ofEpochMilli(fixture.clock.get() + 100), entry.nextAttemptAt());

        fixture.lockFailures.set(0);
        fixture.relay.round();
        assertTrue(fixture.bodies.isEmpty(), "not due yet");
    }

    static UserUpsert upsert(String userId, String username) {
        return new UserUpsert(userId, username, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);
    }

    static SessionSync sessionOf(String sessionId, String userId) {
        return new SessionSync(sessionId, userId, null, null, null, null, null, null, null, Map.of(), List.of(), null);
    }
}
