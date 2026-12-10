// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.releaseInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The draining split (R-E2E-2): while in {@code DRAINING_TO_GREEN}, a flow started on {@code BLUE} completes there, and
 * everything else, including a new flow with that flow's cookie, reaches {@code GREEN}.
 * A request for {@code GREEN} drains, closes and switches by itself; the closing step waits for a request that a held dispatch keeps in flight to {@code BLUE}.
 */
class DrainingIT {

    private static final String AUTH_SESSION_ID = "AUTH_SESSION_ID";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void flowStartedOnBlueBeforeTheSwitchCompletesOnBlue() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        assertEquals("BLUE", proxy.status().get("mode").asText());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        assertTrue(browser.cookie(AUTH_SESSION_ID).endsWith("~sy-blue"), "the flow cookie names BLUE: " + browser.cookie(AUTH_SESSION_ID));
        Browser stale = new Browser(proxy.publicUrl(), proxy.publicUrl());
        stale.openLoginForm();

        awaitDelivered();
        proxy.cutover("GREEN", Duration.ofMinutes(10));
        try {
            HttpResponse<String> drainingMode = proxy.requestCutover("DRAINING_TO_GREEN");
            assertEquals(400, drainingMode.statusCode(), drainingMode.body());
            assertTrue(drainingMode.body().contains("request GREEN instead"), drainingMode.body());

            String location = browser.submitLoginForm(user.username(), user.password());
            String code = Browser.codeOf(location);
            assertNotNull(code, "BLUE completes the flow it started: " + location);
            assertTrue(code.endsWith("~sy-blue"), "the code names BLUE: " + code);

            // Without cookies, only the code's marker routes the request; BLUE accepts the code only without the marker.
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
            assertNotNull(session(environment.blueNode(), user.id(), sid), "the session on BLUE");

            Browser other = new Browser(proxy.publicUrl(), proxy.publicUrl());
            other.openLoginForm();
            assertTrue(other.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "a request without flow cookies reaches GREEN: " + other.cookie(AUTH_SESSION_ID));

            // The cookie outlives its flow, so a new flow with the cookie of a flow started on BLUE reaches GREEN.
            stale.openLoginForm();
            assertTrue(stale.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "a new flow reaches GREEN: " + stale.cookie(AUTH_SESSION_ID));
        } finally {
            awaitDelivered();
            proxy.cutover("BLUE");
        }
    }

    // scenario step 4: the drain ends by itself, a login started on BLUE finishes on BLUE during it and one still open afterwards restarts on GREEN
    @Test
    void aDrainClosesAndSwitchesWithoutAFurtherRequest() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser during = new Browser(proxy.publicUrl(), proxy.publicUrl());
        during.openLoginForm();
        Browser late = new Browser(proxy.publicUrl(), proxy.publicUrl());
        late.openLoginForm();
        awaitDelivered();

        try {
            proxy.cutover("GREEN", Duration.ofSeconds(5));
            assertEquals("DRAINING_TO_GREEN", proxy.status().get("mode").asText());
            String code = Browser.codeOf(during.submitLoginForm(user.username(), user.password()));
            assertTrue(code.endsWith("~sy-blue"), "BLUE completes the login that it started: " + code);
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

            proxy.awaitMode("GREEN");
            awaitDelivered();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the session on GREEN");
            assertTrue(timelineKinds(proxy).contains("CLOSING"), "the timeline shows the closing step");
            assertTrue(proxy.status().path("cutover").isMissingNode(), "no switch in progress");

            late.openLoginForm();
            assertTrue(late.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "the login that was open restarts on GREEN: " + late.cookie(AUTH_SESSION_ID));
        } finally {
            proxy.cutover("BLUE");
        }
    }

    @Test
    void aHeldDispatchOfARequestToBlueDelaysTheSwitch() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        proxy.cutover("GREEN", Duration.ofMinutes(10));
        CompletableFuture<String> lock = null;
        try {
            String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
            lock = holdInDatabase(environment::queryBlueDatabase,
                    "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "2.5");
            CompletableFuture<JsonNode> redeemed = CompletableFuture.supplyAsync(
                    () -> new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret));
            Await.until(Duration.ofSeconds(10), "the request in flight to BLUE", () -> proxy.status().path("cutover").path("requestsInFlight").asLong() >= 1);

            proxy.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(proxy.status().path("cutover").path("step").asText()));
            JsonNode closing = proxy.status();
            assertEquals("DRAINING_TO_GREEN", closing.get("mode").asText(), "the switch waits for the request in flight");
            assertTrue(closing.get("cutover").get("codes").toString().contains("REQUESTS_IN_FLIGHT"), closing.get("cutover").toString());

            String sid = Browser.claims(redeemed.join().get("refresh_token").asText()).get("sid").asText();
            proxy.awaitMode("GREEN");
            awaitDelivered();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the held request's session reached GREEN before the switch");
        } finally {
            if (lock != null) {
                lock.join();
            }
            awaitDelivered();
            proxy.cutover("BLUE");
        }
    }

    /** R-TST-11: the closing step waits for the late batch's apply on GREEN, not only for its delivery to start. */
    @Test
    void aHeldApplyOfALateBatchDelaysTheSwitch() throws Exception {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        proxy.cutover("GREEN", Duration.ofMinutes(10));
        CompletableFuture<String> lock = null;
        try {
            lock = holdInDatabase(environment::queryGreenDatabase,
                    "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR UPDATE", "30.5");
            String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
            assertTrue(code.endsWith("~sy-blue"), "BLUE completes the login that it started: " + code);
            String sid = Browser.claims(new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret)
                    .get("refresh_token").asText()).get("sid").asText();

            proxy.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(proxy.status().path("cutover").path("step").asText()));
            long until = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (System.nanoTime() < until) {
                assertEquals("DRAINING_TO_GREEN", proxy.status().get("mode").asText(), "the switch waits for the held apply");
                Thread.sleep(100);
            }
            assertNull(session(environment.greenNode(), user.id(), sid), "the held apply has not reached GREEN yet");

            releaseInDatabase(environment::queryGreenDatabase, "30.5", lock);
            lock = null;
            proxy.awaitMode("GREEN");
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the late batch applied on GREEN before the switch");
        } finally {
            if (lock != null) {
                releaseInDatabase(environment::queryGreenDatabase, "30.5", lock);
            }
            awaitDelivered();
            proxy.cutover("BLUE");
        }
    }

    // scenario step 6: under a steady load of logins in mode BLUE, a request for GREEN enters the drain after the entry step, without a refusal (R-DLV-12)
    @Test
    void aRequestUnderASteadyLoadEntersTheDrainWithoutARefusal() throws Exception {
        ProxyNode proxy = environment.proxy();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong logins = new AtomicLong();
        Thread load = new Thread(() -> {
            while (running.get()) {
                try {
                    Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
                    browser.openLoginForm();
                    browser.submitLoginForm(user.username(), user.password());
                    logins.incrementAndGet();
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    // a login that the switch interrupts is no failure of this test
                }
            }
        }, "steady-login-load");
        load.start();
        try {
            Await.until(Duration.ofSeconds(30), "the steady load of logins", () -> logins.get() >= 3);
            assertEquals("BLUE", proxy.status().get("mode").asText());
            proxy.cutover("GREEN", Duration.ZERO);
            proxy.awaitMode("GREEN");
            assertFalse(timelineKinds(proxy).contains("REFUSED"), "the entry step refused nothing: " + timelineKinds(proxy));
        } finally {
            running.set(false);
            load.interrupt();
            load.join(Duration.ofSeconds(30).toMillis());
            awaitDelivered();
            if (!"BLUE".equals(proxy.status().get("mode").asText())) {
                proxy.cutover("BLUE");
            }
        }
    }

    // scenario step 7: a delivery that keeps failing while GREEN is ready holds the closing step until the maximum retry time drops the batch (R-DLV-5, R-PRX-45); the outbox entry it leaves does not (R-PRX-112)
    @Test
    void aBatchThatKeepsFailingIsDroppedAndEndsTheWaitOfTheClosingStep() throws Exception {
        ProxyNode proxy = environment.proxy();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        long failedBefore = proxy.status().get("targets").get("GREEN").get("failed").asLong();

        proxy.cutover("GREEN", Duration.ofMinutes(10));
        CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "12");
        try {
            environment.blueNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("firstName", "Dropped"));
            Await.until(Duration.ofSeconds(10), "the batch queued for GREEN", () -> proxy.status().get("targets").get("GREEN").get("pending").asLong()
                    + proxy.status().get("targets").get("GREEN").get("inFlight").asLong() > 0);

            proxy.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(proxy.status().path("cutover").path("step").asText()));
            assertTrue(proxy.status().get("cutover").get("codes").toString().contains("PENDING_BATCHES"), proxy.status().get("cutover").toString());
            assertEquals("DRAINING_TO_GREEN", proxy.status().get("mode").asText(), "the switch waits for the batch");

            proxy.awaitMode("GREEN");
            JsonNode green = proxy.status().get("targets").get("GREEN");
            assertEquals(failedBefore + 1, green.get("failed").asLong());
            JsonNode dropped = green.get("failedBatches").get(green.get("failedBatches").size() - 1);
            assertTrue(dropped.get("reason").asText().startsWith("gave up after"), dropped.toString());
            assertTrue(dropped.get("resync").toString().contains(user.id()), dropped.toString());
            assertTrue(proxy.logs().contains("Gave up delivering batch " + dropped.get("batchId").asText()), "the WARN line");
            if (E2eSettings.atLeast(E2eSettings.load().blueVersion(), "26.7.0")) {
                // R-DLV-20, R-PRX-112: the source keeps the dropped change in its outbox; the closing step did not wait for it, but a new cutover does.
                String outbox = SharedEnvironment.REALM_PATH + "/switchyard/outbox";
                Await.until(Duration.ofSeconds(10), "BLUE's outbox entry for the dropped batch",
                        () -> environment.blueNode().admin().get(outbox).get("pending").toString().contains(user.id()));
                assertEquals("GREEN", proxy.status().get("mode").asText(), "the closing step finished with the outbox entry pending");
                HttpResponse<String> refused = proxy.requestCutover("BLUE");
                assertEquals(409, refused.statusCode(), refused.body());
                assertTrue(refused.body().contains("OUTBOX_NOT_EMPTY"), refused.body());
                releaseInDatabase(environment::queryGreenDatabase, "12", lock);
                Await.until(Duration.ofSeconds(30), "BLUE's outbox empty", () -> environment.blueNode().admin().get(outbox).get("pending").isEmpty());
                proxy.cutover("BLUE");
            } else {
                proxy.cutover("BLUE");
                HttpResponse<String> resync = environment.blueNode().admin().send("POST", SharedEnvironment.REALM_PATH + "/switchyard/resync", dropped.get("resync").toString());
                assertEquals(202, resync.statusCode(), resync.body());
            }
        } finally {
            releaseInDatabase(environment::queryGreenDatabase, "12", lock);
            awaitDelivered();
            if (!"BLUE".equals(proxy.status().get("mode").asText())) {
                proxy.cutover("BLUE");
            }
        }
    }

    // scenario step 8: a forced cutover does not wait for the batch pending toward the target, logs its resync body and records it (R-PRX-46, L-32)
    @Test
    void aForcedCutoverSwitchesWithABatchPendingAndKeepsItsResyncBody() {
        ProxyNode proxy = environment.proxy();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        proxy.cutover("GREEN");
        // The drain begins before the batch is queued, as the entry step would wait for that batch.
        proxy.cutover("BLUE", Duration.ofMinutes(10));
        CompletableFuture<String> lock = holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "12");
        try {
            environment.greenNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("firstName", "Forced"));
            Await.until(Duration.ofSeconds(10), "the batch queued for BLUE", () -> proxy.status().get("targets").get("BLUE").get("pending").asLong()
                    + proxy.status().get("targets").get("BLUE").get("inFlight").asLong() > 0);

            HttpResponse<String> forced = proxy.requestForcedCutover("BLUE");
            assertEquals(200, forced.statusCode(), forced.body());
            proxy.awaitMode("BLUE");
            JsonNode status = proxy.status();
            assertTrue(status.get("forcedCutover").get("pendingBatches").asLong() >= 1, status.get("forcedCutover").toString());
            assertTrue(status.get("forcedCutover").get("resync").get("users").toString().contains(user.id()), status.get("forcedCutover").toString());
            assertTrue(proxy.logs().contains("Forced cutover by") && proxy.logs().contains(user.id()), "the WARN line with the resync body");
            JsonNode entry = null;
            for (JsonNode e : status.get("timeline").get("entries")) {
                if (e.has("forcedPending")) {
                    entry = e;
                }
            }
            assertNotNull(entry, "the timeline entry of the forced cutover");
            assertTrue(entry.get("forcedPending").asLong() >= 1, entry.toString());
        } finally {
            releaseInDatabase(environment::queryBlueDatabase, "12", lock);
            awaitDelivered();
            if (!"BLUE".equals(proxy.status().get("mode").asText())) {
                proxy.cutover("BLUE");
            }
        }
    }

    private static java.util.List<String> timelineKinds(ProxyNode proxy) {
        java.util.List<String> kinds = new java.util.ArrayList<>();
        proxy.status().get("timeline").get("entries").forEach(entry -> kinds.add(entry.get("kind").asText()));
        return kinds;
    }

    // D-183: the confirmation needs the logout's authentication session, which only the cluster that showed the page has
    @Test
    void aLogoutConfirmationShownByBlueIsConfirmedThereWhileDraining() {
        ProxyNode proxy = environment.proxy();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        String sid = Browser.claims(browser.login(user.username(), user.password(), environment.secrets().clientSecret())
                .get("refresh_token").asText()).get("sid").asText();
        Element confirmation = browser.openLogoutConfirmation();
        assertTrue(browser.cookie(AUTH_SESSION_ID).endsWith("~sy-blue"), "the logout's cookie names BLUE: " + browser.cookie(AUTH_SESSION_ID));
        awaitDelivered();

        proxy.cutover("GREEN", Duration.ofMinutes(10));
        try {
            HttpResponse<String> confirmed = browser.confirmLogout(confirmation);
            assertTrue(confirmed.statusCode() == 200 || confirmed.statusCode() == 302, "BLUE completes the logout: " + confirmed.statusCode() + ": " + confirmed.body());
            assertNull(session(environment.blueNode(), user.id(), sid), "the session is gone on BLUE");
        } finally {
            awaitDelivered();
            proxy.cutover("BLUE");
        }
        assertNull(session(environment.greenNode(), user.id(), sid), "the session is gone on GREEN");
    }
}
