// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.spi.capture.OutboxRelayTest.sessionOf;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;

/**
 * The relay's backoff, the time after which an entry is a dead letter, which restarts while the proxy does not answer, and a {@code 422}
 * that dead-letters at once (R-SPI-80 … R-SPI-83, D-303).
 */
class OutboxTimingTest {

    private static final Duration MAX_RETRY = Duration.ofHours(1);

    private OutboxRelayFixture fixture;

    @BeforeEach
    void start() throws IOException {
        fixture = new OutboxRelayFixture(Duration.ofMillis(400), MAX_RETRY);
    }

    @AfterEach
    void stop() {
        fixture.close();
    }

    // R-SPI-80
    @Test
    void backoffDoublesFrom100msUpToAMinute() {
        assertEquals(Duration.ofMillis(100), OutboxRelay.backoff(0));
        assertEquals(Duration.ofMillis(200), OutboxRelay.backoff(1));
        assertEquals(Duration.ofMillis(51_200), OutboxRelay.backoff(9));
        assertEquals(Duration.ofMinutes(1), OutboxRelay.backoff(10));
        assertEquals(Duration.ofMinutes(1), OutboxRelay.backoff(Integer.MAX_VALUE));
    }

    // R-SPI-82
    @Test
    void unprocessableBatchIsADeadLetterAtOnce() {
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.status.set(422);

        fixture.relay.round();

        OutboxEntry entry = only();
        assertEquals(OutboxEntryView.Status.DEAD_LETTER, entry.status());
        assertTrue(entry.lastError().contains("422"), entry.lastError());
        assertNull(entry.nextAttemptAt());
    }

    // R-SPI-81, R-SPI-83: past the time while the proxy answers, a dead letter that holds back no later entry of the entity
    @Test
    void entryFailingForTheMaximumTimeIsADeadLetter() {
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.status.set(503);
        fixture.relay.round();
        assertEquals(OutboxEntryView.Status.PENDING, only().status());

        fixture.clock.addAndGet(MAX_RETRY.toMillis());
        fixture.relay.round();

        assertEquals(OutboxEntryView.Status.DEAD_LETTER, only().status());
        assertTrue(only().lastError().startsWith("kept failing for PT1H: the proxy responded 503"), only().lastError());

        fixture.status.set(202);
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.relay.round();
        assertEquals(3, fixture.bodies.size(), "a later entry of the entity is sent");
        assertEquals(1, fixture.outbox.entries.size(), "the dead letter stays");
    }

    // R-SPI-81, D-303: while the proxy does not answer, the relay sends nothing, and the time counts again from when it answers
    @Test
    void timeRestartsWhileTheProxyDoesNotAnswer() {
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.write(sessionOf("session-2", "user-2"));
        fixture.proxy.stop(0);

        fixture.relay.round();

        assertFalse(fixture.dispatcher.proxyReachable());
        List<Integer> attempts = fixture.outbox.entries.values().stream().map(OutboxEntry::attempts).sorted().toList();
        assertEquals(List.of(0, 1), attempts, "the round ends at the first send without an answer");

        fixture.clock.addAndGet(2 * MAX_RETRY.toMillis());
        fixture.relay.round();
        assertEquals(List.of(0, 1), fixture.outbox.entries.values().stream().map(OutboxEntry::attempts).sorted().toList(), "nothing sent");

        // the proxy answers again, with a failure: the time counts from now, not from the entries' creation
        fixture.dispatcher.reached(true);
        fixture.status.set(503);
        fixture.restartProxy();
        fixture.relay.round();
        assertTrue(fixture.outbox.entries.values().stream().allMatch(e -> e.status() == OutboxEntryView.Status.PENDING));

        fixture.clock.addAndGet(MAX_RETRY.toMillis() - 1);
        fixture.relay.round();
        assertTrue(fixture.outbox.entries.values().stream().allMatch(e -> e.status() == OutboxEntryView.Status.PENDING));

        fixture.clock.addAndGet(Duration.ofMinutes(1).toMillis());
        fixture.relay.round();
        assertTrue(fixture.outbox.entries.values().stream().allMatch(e -> e.status() == OutboxEntryView.Status.DEAD_LETTER));
    }

    // R-SPI-81, D-303: an outage that another call saw between two rounds restarts the time, though the proxy answers again by then
    @Test
    void outageBetweenRoundsRestartsTheTime() {
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.status.set(503);
        fixture.relay.round();

        fixture.clock.addAndGet(MAX_RETRY.toMillis() - 1);
        fixture.dispatcher.reached(false);
        fixture.dispatcher.reached(true);
        fixture.clock.addAndGet(Duration.ofMinutes(1).toMillis());
        fixture.relay.round();

        assertEquals(OutboxEntryView.Status.PENDING, only().status());
        assertEquals(2, only().attempts());
    }

    // R-SPI-81, D-303: an outage that another call saw during the send restarts the time as well
    @Test
    void outageDuringTheSendRestartsTheTime() {
        fixture.write(sessionOf("session-1", "user-1"));
        fixture.status.set(503);
        fixture.relay.round();

        fixture.clock.addAndGet(MAX_RETRY.toMillis());
        fixture.onRequest = () -> {
            fixture.dispatcher.reached(false);
            fixture.dispatcher.reached(true);
        };
        fixture.relay.round();

        assertEquals(OutboxEntryView.Status.PENDING, only().status());
    }

    @Test
    void expiryCountsFromTheLaterOfCreationAndReadiness() {
        assertFalse(OutboxRelay.expired(3_599_999, 0, 0, 3_600_000));
        assertTrue(OutboxRelay.expired(3_600_000, 0, 0, 3_600_000));
        assertFalse(OutboxRelay.expired(3_600_000, 0, 1, 3_600_000));
        assertFalse(OutboxRelay.expired(3_600_000, 1, 0, 3_600_000));
    }

    private OutboxEntry only() {
        assertEquals(1, fixture.outbox.entries.size());
        return fixture.outbox.entries.values().iterator().next();
    }
}
