// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The race guard on one node, with the user's row held from the test the way another node's guard holds it
 * (R-SPI-28 … R-SPI-31, T-45, T-88).
 * The SPI's dispatch timeout in this environment is {@code 2s}.
 */
class GuardIT {

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void lockReleasedBeforeTheTimeoutSendsTheBatchGuardedAfterRetries() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        awaitDelivered();

        CompletableFuture<String> lock = holdUser(user, "1.1");
        String sid;
        try {
            sid = login(blue, user);
        } finally {
            lock.join();
        }
        awaitDelivered();

        List<String> lines = guardLines(blue, user);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Guard attempt")), "a failed attempt: " + lines);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Guard locked users")), "the lock after the release: " + lines);
        assertFalse(lines.stream().anyMatch(line -> line.contains("Guard timed out")), "no unguarded send: " + lines);
        assertNotNull(session(environment.greenNode(), user.id(), sid), "the session on GREEN");
    }

    @Test
    void lockHeldPastTheTimeoutSendsTheBatchUnguardedWithAWarning() {
        KeycloakNode blue = environment.blueNode();
        TestUser user = createUser(blue);
        awaitDelivered();

        CompletableFuture<String> lock = holdUser(user, "4.1");
        String sid;
        try {
            sid = login(blue, user);
        } finally {
            lock.join();
        }
        awaitDelivered();

        if (E2eSettings.atLeast(E2eSettings.load().blueVersion(), "26.7.0")) {
            // R-SPI-72: from Keycloak 26.7 on the batch waits in the outbox, which the relay sends once the lock is free
            List<String> outboxed = blue.logs().lines().filter(line -> line.contains("Guard timed out") && line.contains(sid)).toList();
            assertFalse(outboxed.isEmpty(), "the line of the timed-out guard");
            assertTrue(outboxed.stream().allMatch(line -> line.contains("writing it to the outbox")), "the batch in the outbox: " + outboxed);
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the relayed batch reaches GREEN");
            return;
        }
        List<String> warnings = guardLines(blue, user).stream().filter(line -> line.contains("Guard timed out")).toList();
        assertFalse(warnings.isEmpty(), "the WARN line of the unguarded send");
        assertTrue(warnings.stream().allMatch(line -> line.contains("WARN") && line.contains("to resync, send {\"users\":[],\"sessions\":[{\"id\":\"" + sid + "\",\"userId\":\"" + user.id() + "\"}]}")),
                "the WARN line names the resync request: " + warnings);
        assertNotNull(session(environment.greenNode(), user.id(), sid), "the unguarded batch reaches GREEN");
    }

    /** D-116: for a user without import, the guard waits for the user's federated user row as for a row in USER_ENTITY. */
    @Test
    void lockOnTheFederatedUserRowOfAUserWithoutImport() {
        KeycloakNode blue = environment.blueNode();
        String username = SwitchyardEnvironment.TEST_FEDERATION_USERS.get(8);
        String userId = "f:" + SwitchyardEnvironment.TEST_FEDERATION_ID + ":" + username;
        // a first name in federated storage creates the federated user row
        assertEquals(204, blue.admin().send("PUT", "/" + SwitchyardEnvironment.REALM + "/switchyard-test/users/" + userId + "/attributes/firstName",
                "Flynn").statusCode());
        awaitDelivered();

        CompletableFuture<String> lock = holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM federated_user WHERE id = '" + userId + "' FOR NO KEY UPDATE", "1.1");
        String sid;
        try {
            sid = login(blue, new TestUser(userId, username, environment.secrets().userPassword()));
        } finally {
            lock.join();
        }
        awaitDelivered();

        List<String> lines = blue.logs().lines().filter(line -> line.contains("Guard") && line.contains(userId)).toList();
        assertTrue(lines.stream().anyMatch(line -> line.contains("Guard attempt")), "a failed attempt: " + lines);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Guard locked users")), "the lock after the release: " + lines);
        assertFalse(lines.stream().anyMatch(line -> line.contains("Guard timed out")), "no unguarded send: " + lines);
        assertNotNull(session(environment.greenNode(), userId, sid), "the session on GREEN");
    }

    // FOR NO KEY UPDATE conflicts with the guard's lock, but not with the inserts that reference the user
    private static CompletableFuture<String> holdUser(TestUser user, String seconds) {
        return holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", seconds);
    }

    private static String login(KeycloakNode node, TestUser user) {
        String refreshToken = new Browser(environment.publicUrl(), node.baseUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret()).get("refresh_token").asText();
        return Browser.claims(refreshToken).get("sid").asText();
    }

    private static List<String> guardLines(KeycloakNode node, TestUser user) {
        return node.logs().lines().filter(line -> line.contains("Guard") && line.contains(user.id())).toList();
    }
}
