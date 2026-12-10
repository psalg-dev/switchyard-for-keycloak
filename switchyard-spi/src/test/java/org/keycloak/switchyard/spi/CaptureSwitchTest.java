// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakTransaction;
import org.keycloak.models.KeycloakTransactionManager;
import org.keycloak.models.cache.infinispan.ClearCacheEvent;
import org.keycloak.storage.configuration.ServerConfigStorageProvider;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.capture.CaptureContext;
import org.keycloak.switchyard.spi.capture.CaptureSwitch;
import org.keycloak.switchyard.spi.capture.Dispatcher;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.outbox.NoOutbox;

/**
 * The capture record's format and route, the default without a record, the options, and the gate that keeps a sleeping node from capturing
 * (R-CAP-1 … R-CAP-5, R-SPI-92, R-CFG-7, D-75).
 */
class CaptureSwitchTest {

    private static final Map<String, String> REQUIRED = Map.of("cluster", "blue", "proxy-url", "https://proxy:9000",
            "secret", "a-shared-secret-of-at-least-32-bytes", "encryption-key", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");

    private final Map<String, String> serverConfig = new HashMap<>();
    private final List<KeycloakTransaction> afterCompletion = new ArrayList<>();
    private final List<String> notified = new ArrayList<>();

    @Test
    void refreshIntervalDefaultsToAMinute() {
        SwitchyardConfig config = SwitchyardConfig.read(REQUIRED::get).orElseThrow();
        assertEquals(Duration.ofSeconds(60), config.captureRefreshInterval());
        assertEquals(Duration.ofSeconds(5), config(Map.of("capture-refresh-interval", "5s")).captureRefreshInterval());
        assertThrows(IllegalArgumentException.class, () -> config(Map.of("capture-refresh-interval", "0s")));
    }

    @Test
    void withoutARecordTheNodeUsesItsDefault() {
        CaptureSwitch capture = dispatcher().capture();
        capture.read(session());
        assertFalse(capture.recording(), "a new installation sleeps until an operator wakes it");
        CaptureReport report = capture.report();
        assertEquals(ClusterName.BLUE, report.cluster());
        assertEquals(CaptureState.SLEEPING, report.record().state());
        assertEquals(CaptureRoute.PROXY, report.record().route());
        assertFalse(report.stored());
        assertNull(report.record().storedAt());
        assertNull(report.ageMillis());
        assertEquals(60_000, report.refreshIntervalMillis());
    }

    @Test
    void storedRecordIsActedOnAfterTheCommitAndNotifiesTheCluster() throws Exception {
        CaptureSwitch capture = dispatcher().capture();
        CaptureReport report = capture.store(session(), CaptureState.RECORDING);
        assertTrue(report.stored());
        assertEquals(CaptureState.RECORDING, report.record().state());
        var stored = new ObjectMapper().readTree(serverConfig.get(CaptureSwitch.KEY));
        assertEquals("RECORDING", stored.get("state").asText());
        assertEquals(report.record().storedAt(), stored.get("storedAt").asLong());
        assertEquals("proxy", stored.get("route").asText());
        assertEquals(3, stored.size(), "the state, route and when it was stored");
        assertFalse(capture.recording(), "not before the commit");
        assertTrue(notified.isEmpty());

        afterCompletion.forEach(KeycloakTransaction::commit);
        assertTrue(capture.recording());
        assertEquals(List.of(CaptureSwitch.TASK_KEY), notified);

        afterCompletion.clear();
        String before = serverConfig.get(CaptureSwitch.KEY);
        capture.store(session(), CaptureState.RECORDING);
        assertEquals(before, serverConfig.get(CaptureSwitch.KEY), "the same state is not stored again");
        assertTrue(afterCompletion.isEmpty(), "and notifies no one");
    }

    @Test
    void rolledBackRecordChangesNothing() {
        CaptureSwitch capture = dispatcher().capture();
        capture.store(session(), CaptureState.RECORDING);
        afterCompletion.forEach(KeycloakTransaction::rollback);
        assertFalse(capture.recording());
        assertTrue(notified.isEmpty());
    }

    @Test
    void readFollowsTheRecordAndKeepsTheStateIfItCannotBeRead() {
        CaptureSwitch capture = dispatcher().capture();
        serverConfig.put(CaptureSwitch.KEY, "{\"state\":\"RECORDING\",\"storedAt\":1}");
        capture.read(session());
        assertTrue(capture.recording());
        assertTrue(capture.report().stored());
        serverConfig.put(CaptureSwitch.KEY, "{\"state\":\"AWAKE\"}");
        capture.read(session());
        assertTrue(capture.recording(), "a failed read keeps the previous state");
        serverConfig.put(CaptureSwitch.KEY, "{\"state\":\"SLEEPING\",\"storedAt\":2}");
        capture.read(session());
        assertFalse(capture.recording());
        assertFalse(capture.report().stored(), "a SLEEPING record of an earlier release counts as no record");
        assertNull(capture.report().ageMillis());
    }

    /** R-CAP-1: sleeping removes the record, also a SLEEPING record of an earlier release, and needs no change without a record. */
    @Test
    void sleepingRemovesTheRecord() {
        CaptureSwitch capture = dispatcher().capture();
        capture.store(session(), CaptureState.SLEEPING);
        assertTrue(afterCompletion.isEmpty(), "nothing to remove");

        capture.store(session(), CaptureState.RECORDING);
        afterCompletion.forEach(KeycloakTransaction::commit);
        afterCompletion.clear();
        notified.clear();
        CaptureReport report = capture.store(session(), CaptureState.SLEEPING);
        assertFalse(serverConfig.containsKey(CaptureSwitch.KEY));
        assertFalse(report.stored());
        assertNull(report.ageMillis());
        assertTrue(capture.recording(), "not before the commit");
        afterCompletion.forEach(KeycloakTransaction::commit);
        assertFalse(capture.recording());
        assertEquals(List.of(CaptureSwitch.TASK_KEY), notified);

        afterCompletion.clear();
        serverConfig.put(CaptureSwitch.KEY, "{\"state\":\"SLEEPING\",\"storedAt\":2}");
        capture.store(session(), CaptureState.SLEEPING);
        assertFalse(serverConfig.containsKey(CaptureSwitch.KEY), "the record of an earlier release is removed too");
    }

    @Test
    void localCaptureReportDoesNotCacheOutboxCounts() {
        CaptureSwitch capture = dispatcher().capture();
        assertNull(capture.report().outbox(), "the current outbox count is read for the capture request");
    }

    @Test
    void routeChangeIsStoredAndAppliedAfterCommitEvenWhenTheStateStaysRecording() throws Exception {
        serverConfig.put(CaptureSwitch.KEY, "{\"state\":\"RECORDING\",\"storedAt\":1}");
        CaptureSwitch capture = dispatcher().capture();
        capture.read(session());
        List<CaptureRoute> changes = new ArrayList<>();
        capture.onChange(() -> changes.add(capture.route()));

        CaptureReport changed = capture.store(session(), CaptureState.RECORDING, CaptureRoute.DIRECT);
        assertEquals(CaptureRoute.PROXY, capture.route(), "the node keeps using its current route until the transaction commits");
        assertEquals(CaptureRoute.DIRECT, changed.record().route());
        assertEquals("direct", new ObjectMapper().readTree(serverConfig.get(CaptureSwitch.KEY)).get("route").asText());
        assertTrue(changes.isEmpty());

        afterCompletion.forEach(KeycloakTransaction::commit);
        assertEquals(CaptureRoute.DIRECT, capture.route());
        assertEquals(List.of(CaptureRoute.DIRECT), changes);
        assertEquals(List.of(CaptureSwitch.TASK_KEY), notified);

        afterCompletion.clear();
        capture.store(session(), CaptureState.RECORDING);
        assertEquals(CaptureRoute.DIRECT, capture.route(), "a state update preserves the route already stored");
        assertTrue(afterCompletion.isEmpty(), "the unchanged state and route are not stored again");
    }

    @Test
    void readingAnOlderRecordDefaultsItsRouteToProxy() {
        serverConfig.put(CaptureSwitch.KEY, "{\"state\":\"RECORDING\",\"storedAt\":1}");
        CaptureSwitch capture = dispatcher().capture();

        capture.read(session());

        assertEquals(CaptureRoute.PROXY, capture.route());
        assertEquals(CaptureRoute.PROXY, capture.report().record().route());
    }

    @Test
    void sleepingNodeReturnsAtOnceFromEveryCaptureEntryPoint() {
        Dispatcher dispatcher = dispatcher();
        // any call on the session fails, so the capture must not touch it
        KeycloakSession untouched = stub(KeycloakSession.class, Map.of());
        Event login = new Event();
        login.setType(EventType.LOGIN);
        login.setRealmId("r");
        login.setUserId("u");
        login.setSessionId("s");
        CaptureContext.record(untouched, dispatcher, login);
        AdminEvent admin = new AdminEvent();
        admin.setRealmId("r");
        admin.setOperationType(OperationType.ACTION);
        admin.setResourceType(ResourceType.USER);
        admin.setResourcePath("users/u/logout");
        CaptureContext.record(untouched, dispatcher, admin);
        CaptureContext.userWritten(untouched, dispatcher, null, "u", false);
        CaptureContext.singleUsePut(untouched, dispatcher, "k", 30, Map.of());
        CaptureContext.singleUsePutIfAbsent(untouched, dispatcher, "k", 30);
        CaptureContext.singleUseReplace(untouched, dispatcher, "k", Map.of());
        CaptureContext.singleUseRemove(untouched, dispatcher, "k");
        CaptureContext.revokedToken(untouched, dispatcher, "t", 30);
    }

    private static SwitchyardConfig config(Map<String, String> options) {
        Map<String, String> all = new HashMap<>(REQUIRED);
        all.putAll(options);
        return SwitchyardConfig.read(all::get).orElseThrow();
    }

    private KeycloakSession session() {
        ServerConfigStorageProvider storage = stub(ServerConfigStorageProvider.class, Map.of(
                "find", args -> Optional.ofNullable(serverConfig.get((String) args[0])),
                "store", args -> serverConfig.put((String) args[0], (String) args[1]),
                "remove", args -> serverConfig.remove((String) args[0])));
        ClusterProvider cluster = stub(ClusterProvider.class, Map.of("notify", args -> {
            assertEquals(ClearCacheEvent.getInstance(), args[1]);
            assertEquals(true, args[2], "the storing node acts on the record itself");
            return notified.add((String) args[0]);
        }));
        KeycloakTransactionManager manager = stub(KeycloakTransactionManager.class, Map.of("enlistAfterCompletion", args -> {
            KeycloakTransaction tx = (KeycloakTransaction) args[0];
            tx.begin();
            return afterCompletion.add(tx);
        }));
        return stub(KeycloakSession.class, Map.of(
                "getProvider", args -> args[0] == ServerConfigStorageProvider.class ? storage : args[0] == ClusterProvider.class ? cluster : null,
                "getTransactionManager", args -> manager));
    }

    private interface Handler {
        Object handle(Object[] args);
    }

    private static <T> T stub(Class<T> type, Map<String, Handler> handlers) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            Handler handler = handlers.get(method.getName());
            if (handler == null) {
                throw new UnsupportedOperationException(type.getSimpleName() + "." + method.getName());
            }
            Object result = handler.handle(args);
            return method.getReturnType() == void.class ? null : result;
        }));
    }

    /** Without an outbox: the tests' sessions have no database, and {@code JpaOutboxTest} covers the purge at {@code SLEEPING}. */
    private static Dispatcher dispatcher() {
        return new Dispatcher(SwitchyardConfig.read(REQUIRED::get).orElseThrow(), new Guard(), NoOutbox.INSTANCE);
    }
}
