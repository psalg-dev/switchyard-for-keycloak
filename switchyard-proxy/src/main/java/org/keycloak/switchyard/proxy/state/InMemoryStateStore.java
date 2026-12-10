// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Mode;

/** A {@link StateStore} that keeps its state only in memory, for the {@code dev} and {@code test} profiles (R-PRX-35). */
public final class InMemoryStateStore implements StateStore {

    private final AtomicReference<State> state;
    private final Clock clock;

    public InMemoryStateStore(Mode initial, Clock clock) {
        this.state = new AtomicReference<>(new State(Objects.requireNonNull(initial), null, null, null));
        this.clock = clock;
    }

    @Override
    public State current() {
        return state.get();
    }

    @Override
    public synchronized boolean compareAndSet(Mode expected, Mode next, String source, String by, Map<ClusterName, Timeline.Counters> counters,
            Instant drainDeadline, Long forcedPending) {
        State before = state.get();
        if (before.mode() != Objects.requireNonNull(expected)) {
            return false;
        }
        state.set(before.withMode(Objects.requireNonNull(next), clock.instant(), source, by, counters, drainDeadline, forcedPending));
        return true;
    }

    @Override
    public synchronized boolean moveDrainDeadline(Mode expected, Instant deadline, String source, String by, Long forcedPending) {
        State before = state.get();
        if (before.mode() != Objects.requireNonNull(expected) || !before.mode().draining()) {
            return false;
        }
        state.set(before.withDeadline(clock.instant(), Objects.requireNonNull(deadline), source, by, forcedPending));
        return true;
    }

    @Override
    public synchronized boolean recordClosing(Mode expected, String by) {
        State before = state.get();
        if (before.mode() != Objects.requireNonNull(expected) || !before.mode().draining() || before.closingRecorded()) {
            return false;
        }
        state.set(before.withClosing(clock.instant(), by));
        return true;
    }

    @Override
    public synchronized void recordRefusal(Mode requested, String by, long pendingBatches) {
        state.set(state.get().withRefusal(clock.instant(), Objects.requireNonNull(requested), by, pendingBatches));
    }

    @Override
    public synchronized void setCapture(CaptureState next, String source, String by, String rulesHash) {
        state.set(state.get().withCapture(Objects.requireNonNull(next), clock.instant(), source, by, rulesHash));
    }

    @Override
    public synchronized void setRoute(CaptureRoute next) {
        state.set(state.get().withRoute(Objects.requireNonNull(next)));
    }

    @Override
    public synchronized boolean recordRules(String hash, String by) {
        State before = state.get();
        if (Objects.equals(before.lastRulesHash(), hash)) {
            return false;
        }
        state.set(before.withRules(clock.instant(), hash, by));
        return true;
    }

    @Override
    public synchronized void recordStart(String version, String rulesHash) {
        state.set(state.get().withStart(clock.instant(), version, rulesHash, true));
    }

    @Override
    public synchronized void recordStop(Map<ClusterName, Timeline.Counters> counters) {
        state.set(state.get().withStop(clock.instant(), counters));
    }

    @Override
    public synchronized void captureRoundDone() {
        state.set(state.get().withCaptureRoundDone());
    }

    @Override
    public synchronized void clearTimeline(String by) {
        state.set(state.get().cleared(clock.instant(), by));
    }

    @Override
    public synchronized boolean adoptCapture(CaptureState next, String source, String rulesHash) {
        if (state.get().capture() != null) {
            return false;
        }
        setCapture(next, source, source, rulesHash);
        return true;
    }
}
