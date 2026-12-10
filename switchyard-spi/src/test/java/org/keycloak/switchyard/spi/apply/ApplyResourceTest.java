// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ModelDuplicateException;
import org.keycloak.models.ModelException;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.apply.ApplyResource.Refusal;
import org.keycloak.switchyard.spi.capture.CaptureSwitch;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.outbox.Outbox;

class ApplyResourceTest {

    @Test
    void captureReportReadsCurrentOutboxCountsOnEveryCall() {
        AtomicReference<OutboxSummary> summary = new AtomicReference<>(new OutboxSummary(2, 1, 5L));
        AtomicInteger reads = new AtomicInteger();
        KeycloakSession session = stub(KeycloakSession.class, (method, args) -> null);
        CaptureSwitch capture = dispatcher(outbox(reads, summary::get)).capture();

        assertEquals(new OutboxSummary(2, 1, 5L), capture.report(session, capture.report()).outbox());
        summary.set(new OutboxSummary(0, 0, null));
        assertEquals(new OutboxSummary(0, 0, null), capture.report(session, capture.report()).outbox());
        assertEquals(2, reads.get());
    }

    @Test
    void captureReportPropagatesOutboxCountFailure() {
        AtomicInteger reads = new AtomicInteger();
        KeycloakSession session = stub(KeycloakSession.class, (method, args) -> null);
        CaptureSwitch capture = dispatcher(outbox(reads, () -> {
            throw new IllegalStateException("database unavailable");
        })).capture();

        assertThrows(IllegalStateException.class, () -> capture.report(session, capture.report()));
        assertEquals(1, reads.get());
    }

    private static Dispatcher dispatcher(Outbox outbox) {
        SwitchyardConfig config = new SwitchyardConfig(ClusterName.BLUE, URI.create("https://proxy:9000"),
                "a-shared-secret-of-at-least-32-bytes", Duration.ofMillis(300), SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME);
        return new Dispatcher(config, new Guard(), outbox);
    }

    private static Outbox outbox(AtomicInteger reads, Supplier<OutboxSummary> summary) {
        return stub(Outbox.class, (method, args) -> switch (method) {
            case "durable" -> true;
            case "summary" -> {
                reads.incrementAndGet();
                yield summary.get();
            }
            default -> throw new UnsupportedOperationException("Outbox." + method);
        });
    }

    private interface Handler {
        Object invoke(String method, Object[] args);
    }

    private static <T> T stub(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> handler.invoke(method.getName(), args)));
    }

    // R-APL-32: a model exception may be a race that one more attempt fixes
    @Test
    void modelExceptionIsRetried() {
        assertEquals(new Refusal(409, "apply_retry"), Refusal.of(new ModelException("could not add user u to organization o")));
    }

    // R-APL-32: a duplicate and an item that does not apply stay so on a retry
    @Test
    void duplicateAndNotApplicableAreRejected() {
        assertEquals(new Refusal(422, "not_applicable"), Refusal.of(new ModelDuplicateException("exists")));
        assertEquals(new Refusal(422, "not_applicable"), Refusal.of(new NotApplicableException("user u does not exist")));
    }
}
