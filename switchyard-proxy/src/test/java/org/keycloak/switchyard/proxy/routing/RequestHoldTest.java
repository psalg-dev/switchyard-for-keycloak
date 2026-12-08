// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.proxy.common.BearerCaller;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.KeycloakRoot;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;

class RequestHoldTest {

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final Tracing tracing = new Tracing(OpenTelemetrySdk.builder().setTracerProvider(
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build()).build(), false);

    private RequestHold hold(String maxRequests) {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", "150ms");
        properties.put("switchyard.hold.max-requests", maxRequests);
        SwitchyardConfig config = ConfigTest.map(properties);
        RequestHold hold = new RequestHold();
        hold.vertx = vertx;
        hold.config = config;
        hold.store = store;
        hold.metrics = new RoutingMetrics(registry);
        hold.tracing = tracing;
        return hold;
    }

    private double held(String target, String outcome) {
        return registry.get("switchyard.hold.requests").tags("target", target, "outcome", outcome).counter().count();
    }

    private static void wait(Future<Void> future) throws Exception {
        future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void countsAHeldRequestReleasedWhenItsBatchIsApplied() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        vertx.setTimer(40, id -> store.complete(seqId, DeliveryOutcome.APPLIED, null));

        wait(hold("10").await(ClusterName.GREEN, Set.of("u:a")));

        assertEquals(1, held("GREEN", "released"));
        assertEquals(0, held("GREEN", "timeout"));
        assertEquals(0, held("BLUE", "released"));
    }

    @Test
    void countsAHeldRequestThatTimedOut() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));

        wait(hold("10").await(ClusterName.GREEN, Set.of("u:a")));

        assertEquals(1, held("GREEN", "timeout"));
        assertEquals(0, held("GREEN", "released"));
    }

    @Test
    void doesNotCountARequestThatOverflowsTheLimitOrNeedsNoHold() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        RequestHold hold = hold("1");

        Future<Void> first = hold.await(ClusterName.GREEN, Set.of("u:a"));
        wait(hold.await(ClusterName.GREEN, Set.of("u:a")));
        wait(hold.await(ClusterName.GREEN, Set.of("u:other")));
        assertEquals(0, held("GREEN", "timeout") + held("GREEN", "released"), "neither the overflow nor the free request counts");
        wait(first);

        assertEquals(1, held("GREEN", "timeout") + held("GREEN", "released"));
        assertTrue(hold.overflows(ClusterName.GREEN) == 1);
    }

    @Test
    void aHeldRequestWhoseConnectionClosesFreesItsSlotAtOnce() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        RequestHold hold = hold("1");
        io.vertx.core.Promise<Void> gone = io.vertx.core.Promise.promise();

        Future<Void> held = hold.await(ClusterName.GREEN, Set.of("u:a"), gone.future());
        assertEquals(1, hold.current(ClusterName.GREEN));
        gone.complete();
        wait(held);

        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(0, held("GREEN", "timeout"));
        wait(hold.await(ClusterName.GREEN, Set.of("u:a"), io.vertx.core.Promise.<Void>promise().future()));
        assertEquals(0, hold.overflows(ClusterName.GREEN));
    }

    @Test
    void aHeldRequestAsksAgainAtEachEndUntilNoBatchIsLeft() throws Exception {
        long first = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        long second = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "b"));
        store.claimNext(ClusterName.GREEN, 2);
        Future<Void> held = hold("10").await(ClusterName.GREEN, Set.of("u:a", "u:b"));

        vertx.setTimer(20, id -> store.complete(second, DeliveryOutcome.APPLIED, null));
        vertx.setTimer(60, id -> store.complete(first, DeliveryOutcome.APPLIED, null));
        wait(held);

        assertEquals(1, held("GREEN", "released"));
        assertEquals(0, held("GREEN", "timeout"));
    }

    @Test
    void aHeldRequestThatTimedOutDoesNotCountAgainWhenItsBatchEndsLater() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        RequestHold hold = hold("10");
        AtomicInteger scheduled = new AtomicInteger();
        hold.vertx = recordingVertx(scheduled);

        wait(hold.await(ClusterName.GREEN, Set.of("u:a")));
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        Thread.sleep(50);

        assertEquals(1, held("GREEN", "timeout"));
        assertEquals(0, held("GREEN", "released"));
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(0, scheduled.get(), "the timed-out waiter's action must not run when its batch ends");
    }

    /** A Vert.x whose contexts count the tasks handed to them, which only a waiter's action does here. */
    private static Vertx recordingVertx(AtomicInteger scheduled) {
        return (Vertx) Proxy.newProxyInstance(Vertx.class.getClassLoader(), new Class<?>[] {Vertx.class}, (proxy, method, args) -> {
            Object result = invoke(method, vertx, args);
            if (method.getName().equals("getOrCreateContext")) {
                Context real = (Context) result;
                return Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class}, (p, m, a) -> {
                    if (m.getName().equals("runOnContext")) {
                        scheduled.incrementAndGet();
                    }
                    return invoke(m, real, a);
                });
            }
            return result;
        });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void theHoldSpanLinksTheIngestSpansOfTheBatchesItWaitsForAndFailsOnATimeout() throws Exception {
        io.opentelemetry.context.Context queued = tracing.startIngest(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"), io.opentelemetry.context.Context.root());
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"), 100, new SwitchyardEventStore.Limits(1 << 20, 1 << 20, false), false, queued);

        wait(hold("10").await(ClusterName.GREEN, Set.of("u:a")));

        var span = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard hold")).findFirst().orElseThrow();
        assertEquals("timeout", span.getAttributes().get(Tracing.OUTCOME));
        assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, span.getStatus().getStatusCode());
        assertEquals(1, span.getLinks().size());
        assertEquals(Span.fromContext(queued).getSpanContext().getSpanId(), span.getLinks().getFirst().getSpanContext().getSpanId());
    }

    private static String jwt(String payload) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void adminPathsNameTheUserBelowUsers() {
        for (String path : new String[] {
                "/admin/realms/r/users/U1",
                "/admin/realms/r/users/U1/credentials/c",
                "/admin/realms/r/ui-ext/effective-roles/users/U1",
                "/admin/realms/r/ui-ext/available-roles/users/U1",
                "/admin/realms/r/ui-ext/role-mapping-delete/users/U1",
                "/admin/realms/r/attack-detection/brute-force/users/U1",
                "/admin/realms/r/ext/users/U1/",
                "//admin/./realms/r/x/../users/U1;m=1",
                "/admin/realms/r/users/%55%31",
                "/admin/realms/r%2Fusers%2FU1"}) {
            assertEquals(Set.of("u:U1"), RequestHold.adminKeys(KeycloakRoot.ROOT, path), path);
        }
    }

    @Test
    void adminApiV2PathsNameTheirUserAndSession() {
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/api/r/users/U1"));
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/api/r/sessions/S1"));
        assertEquals(Set.of(), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/api/r/clients/C1"));
    }

    @Test
    void adminPathsNameEachUserOfSeveralPairs() {
        assertEquals(Set.of("u:A", "u:B"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/realms/r/users/A/x/users/B"));
    }

    @Test
    void pathsBelowTheRelativePathNameTheirKeysAndRealm() {
        KeycloakRoot root = new KeycloakRoot(java.util.List.of("my-keycloak"));
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys(root, "/my-keycloak/admin/realms/r/users/U1"));
        assertEquals("r", RequestHold.realmOf(root, "/my-keycloak/realms/r/protocol/openid-connect/token"));
    }

    @Test
    void sessionsPathNamesTheSession() {
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/realms/r/sessions/S1"));
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/realms/r/sessions%2FS1"));
    }

    @Test
    void scimPathNamesTheUser() {
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/realms/r/scim/v2/Users/U1"));
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/realms/r/scim/v2/Users%2FU1"));
        assertEquals(Set.of(), RequestHold.adminKeys(KeycloakRoot.ROOT, "/realms/r/scim/v2/Users"));
    }

    @Test
    void otherPathsNameNothing() {
        for (String path : new String[] {
                "/admin/realms/r/clients/x", "/admin/realms/r/users", "/admin/realms/r/users/", "/admin/realms/r",
                "/realms/r/users/U1", "/realms/r/protocol/openid-connect/token", "/admin/realms/r/users/%zz"}) {
            assertEquals(Set.of(), RequestHold.adminKeys(KeycloakRoot.ROOT, path), path);
        }
    }

    @Test
    void aSegmentAfterUsersThatIsNoIdMakesAHarmlessKey() {
        assertEquals(Set.of("u:count"), RequestHold.adminKeys(KeycloakRoot.ROOT, "/admin/realms/r/users/count"));
    }

    @Test
    void bearerJwtNamesItsSubjectAndSession() {
        String token = jwt("{\"sub\":\"U1\",\"sid\":\"S1\"}");
        assertEquals(Set.of("u:U1", "s:S1"), RequestHold.bearerKeys("Bearer " + token));
        assertEquals(Set.of("u:U1", "s:S1"), RequestHold.bearerKeys("bEaReR " + token));
    }

    @Test
    void otherBearerTokensNameNothing() {
        String payload = jwt("{\"sub\":\"U1\"}").split("\\.")[1];
        String oversized = "Bearer " + jwt("{\"sub\":\"U1\",\"pad\":\"" + "x".repeat(BearerCaller.MAX_HEADER_CHARS) + "\"}");
        for (String header : new String[] {
                null, "Basic " + jwt("{\"sub\":\"U1\"}"), "Bearer a." + payload + ".b.c.d", "Bearer opaque-token",
                "Bearer a.!!!.c", "Bearer a." + Base64.getUrlEncoder().encodeToString("[]".getBytes(StandardCharsets.UTF_8)) + ".c",
                oversized}) {
            assertEquals(Set.of(), RequestHold.bearerKeys(header), String.valueOf(header));
        }
    }

    @Test
    void deviceCodeNamesItsSingleUseKey() {
        assertEquals(Set.of("k:" + SingleUseKeys.hash("dc.abc")),
                RequestHold.formKeys("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code&device_code=abc", "r"));
    }

    @Test
    void cibaNamesItsRealm() {
        assertEquals(Set.of("r:my realm"),
                RequestHold.formKeys("grant_type=urn%3Aopenid%3Aparams%3Agrant-type%3Aciba&auth_req_id=x", RequestHold.realmOf(KeycloakRoot.ROOT, "/realms/my%20realm/protocol/openid-connect/token")));
    }

    @Test
    void otherGrantsNameNoDeviceOrRealmKey() {
        for (String form : new String[] {"grant_type=authorization_code&code=c", "grant_type=refresh_token", "grant_type=client_credentials"}) {
            assertEquals(Set.of(), RequestHold.formKeys(form, "r"), form);
        }
    }
}
