// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.apply;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.clients;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.offlineSession;
import static org.keycloak.switchyard.e2e.SharedEnvironment.post;
import static org.keycloak.switchyard.e2e.SharedEnvironment.releaseInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.scrape;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ConsentSnapshot;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.IdentityProviderLink;
import org.keycloak.switchyard.common.OrganizationGroupMembership;
import org.keycloak.switchyard.common.OrganizationMembership;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The apply endpoint (T-6, T-24), fed with batches built by the test; capture is covered by {@code CaptureIT}.
 */
class ApplyIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String IDP = "partner-idp";
    private static final String ORGANIZATION = "acme";
    private static final String CONSENT_CLIENT = "switchyard-consent";
    // A pbkdf2-sha512 hash in the format Keycloak stores; the user never logs in with it.
    private static final String PASSWORD_SECRET = "{\"value\":\"dGVzdC1oYXNoLXZhbHVl\",\"salt\":\"c2FsdA==\",\"additionalParameters\":{}}";
    private static final String PASSWORD_DATA = "{\"hashIterations\":210000,\"algorithm\":\"pbkdf2-sha512\",\"additionalParameters\":{}}";

    private static SwitchyardEnvironment environment;
    private static KeycloakNode target;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
        target = environment.greenNode();
        // the test realm stores no events (D-95); this class checks that applying a batch stores none of the target's own
        storeEvents(true);
    }

    @AfterAll
    static void stop() {
        storeEvents(false);
    }

    private static void storeEvents(boolean enabled) {
        for (ClusterName cluster : ClusterName.values()) {
            node(cluster).admin().put("/" + SwitchyardEnvironment.REALM, Map.of("eventsEnabled", enabled));
        }
    }

    @AfterEach
    void resetClock() {
        target.setTimeOffset(0);
    }

    @Test
    void sessionKeepsItsStartTimeAndItsRefreshTokenWorks() {
        Secrets secrets = environment.secrets();
        KeycloakNode blue = environment.blueNode();
        String syncs = "switchyard_capture_items_total{state=\"RECORDING\",type=\"SESSION_SYNC\"";
        String sends = "switchyard_capture_send_seconds_count";
        double syncsBefore = scrape(blue, syncs);
        double sendsBefore = scrape(blue, sends);
        TestUser user = createUser(blue);
        JsonNode tokens = new Browser(environment.publicUrl(), blue.baseUrl())
                .login(user.username(), user.password(), secrets.clientSecret());
        // R-MET-3, R-MET-5: the source's scrape counts the login's session and its send
        assertTrue(scrape(blue, syncs) > syncsBefore);
        assertTrue(scrape(blue, sends) > sendsBefore);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        String userId = user.id();
        JsonNode source = session(environment.blueNode(), userId, sid);
        // The proxy has copied the session to GREEN already; remove it there, so the apply below creates it.
        awaitDelivered();
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(new SessionLogout(sid, userId))).statusCode());
        assertFalse(hasSession(userId, sid));
        int started = (int) (source.get("start").asLong() / 1000);
        int lastAccess = (int) (source.get("lastAccess").asLong() / 1000);
        Map<String, String> clientNotes = Map.of("startedAt", Integer.toString(started), "userSessionStartedAt", Integer.toString(started));
        SessionSync sync = new SessionSync(sid, userId, user.username(), source.get("ipAddress").asText(), "openid-connect", false,
                started, lastAccess, "LOGGED_IN", Map.of(), List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, SwitchyardEnvironment.REDIRECT_URI,
                        "AUTHENTICATE", started, lastAccess, clientNotes)));
        // The target's clock runs a minute ahead, so a start time set by the target would differ from the original (D-11).
        target.setTimeOffset(60);
        try {
            long fromGreenBefore = accepted("BLUE");

            assertEquals(204, apply(target, secrets.switchyardSecret(), batch(sync)).statusCode());
            assertEquals(204, apply(target, secrets.switchyardSecret(), batch(sync)).statusCode(), "applying twice");

            JsonNode copied = session(target, userId, sid);
            assertEquals(source.get("start").asLong(), copied.get("start").asLong(), "user session start time");
            assertEquals(source.get("clients"), copied.get("clients"), "client sessions");
            assertEquals(fromGreenBefore, accepted("BLUE"), "an applied batch produces no batch");
            assertEquals(List.of(), ownEvents(target, userId), "no events of the target's own");

            JsonNode refreshed = new Browser(environment.publicUrl(), target.baseUrl()).refresh(tokens.get("refresh_token").asText(), secrets.clientSecret());
            assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
        } finally {
            target.setTimeOffset(0);
            // A report sent with the shifted clock otherwise stays newer than normal reports for a minute.
            target = environment.restartGreen();
            Await.until(SharedEnvironment.TIMEOUT, "GREEN reports after its clock test", () -> {
                JsonNode green = environment.proxy().status().path("targets").path("GREEN");
                return green.path("ready").asBoolean() && !green.path("nodes").isEmpty()
                        && green.path("nodes").valueStream().noneMatch(node -> node.path("silent").asBoolean())
                        && green.path("cacheClusters").valueStream().allMatch(cache -> cache.path("notReporting").isEmpty());
            });
        }
    }

    @Test
    void userUpsertCreatesAndUpdatesAUser() {
        Secrets secrets = environment.secrets();
        String userId = UUID.randomUUID().toString();
        String username = "bob-" + userId;
        UserUpsert upsert = basic(userId, username, username + "@example.org", true, "Bob", "Builder", true, 1_700_000_000_000L,
                List.of("switchyard-user"));

        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(upsert)).statusCode());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(upsert)).statusCode(), "applying twice");

        JsonNode user = target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId);
        assertEquals(username + "@example.org", user.get("email").asText());
        assertEquals(1_700_000_000_000L, user.get("createdTimestamp").asLong());
        assertEquals(List.of("switchyard-user"), roleNames(userId));
        assertEquals(List.of(), ownEvents(target, userId), "no events of the target's own");

        UserUpsert withoutRoles = basic(userId, null, null, null, null, null, null, null, List.of());
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(withoutRoles)).statusCode());
        assertEquals(List.of(), roleNames(userId), "role mappings are exactly the listed ones");

        awaitDelivered();
        long fromGreenBefore = accepted("BLUE");
        assertEquals(204, apply(target, secrets.switchyardSecret(), batch(new UserDelete(userId))).statusCode());
        assertEquals(404, target.admin().send("GET", "/" + SwitchyardEnvironment.REALM + "/users/" + userId, "").statusCode());
        assertEquals(fromGreenBefore, accepted("BLUE"), "an applied delete produces no batch");
    }

    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void fullUserUpsertMakesEveryFieldEqualToTheItem(ClusterName cluster) {
        KeycloakNode node = node(cluster);
        String secret = environment.secrets().switchyardSecret();
        // R-SPI-59: the apply writes through the wrapped user provider and its user models, which capture nothing while applying
        String peer = cluster == ClusterName.BLUE ? "GREEN" : "BLUE";
        awaitDelivered();
        long fromNodeBefore = accepted(peer);
        String userId = UUID.randomUUID().toString();
        String username = "dora-" + userId;
        CredentialSnapshot password = new CredentialSnapshot(UUID.randomUUID().toString(), "password", null, 1_700_000_000_000L, PASSWORD_SECRET,
                PASSWORD_DATA);
        CredentialSnapshot phone = otp("phone");
        CredentialSnapshot tablet = otp("tablet");
        UserUpsert created = full(userId, username, 1_700_000_100, List.of(password, phone, tablet), Map.of("department", List.of("R&D"),
                        "tags", List.of("a", "b")), List.of("CONFIGURE_TOTP"), List.of("switchyard-user", "switchyard-auditor"), List.of("/staff"),
                new IdentityProviderLink(IDP, "idp-" + userId, "dora@idp", "token-1"), "MANAGED", List.of("profile", "email"));

        assertEquals(204, apply(node, secret, batch(created)).statusCode());
        assertEquals(204, apply(node, secret, batch(created)).statusCode(), "applying twice");
        assertUser(node, created);
        assertEquals(List.of(), ownEvents(node, userId), "no events of the target's own");

        CredentialSnapshot relabelled = new CredentialSnapshot(tablet.id(), "otp", "tablet (old)", tablet.createdDate(), tablet.secretData(),
                tablet.credentialData());
        UserUpsert updated = full(userId, username, 1_700_000_200, List.of(relabelled, password), Map.of("department", List.of("Sales")),
                List.of(), List.of("switchyard-user"), List.of("/staff/leads"), new IdentityProviderLink(IDP, "idp-" + userId, "dora@partner", "token-2"),
                "UNMANAGED", List.of("email"));
        assertApplied(apply(node, secret, batch(updated)));
        assertUser(node, updated);

        assertApplied(apply(node, secret, batch(created)));
        assertUser(node, created);

        UserUpsert left = with(created, null, null, List.of(), List.of(), null, null, null, null);
        assertApplied(apply(node, secret, batch(left)));
        assertUser(node, left);
        assertEquals(fromNodeBefore, accepted(peer), "an applied batch produces no batch");
    }

    /** R-APL-30: the reader always fills these fields, so an empty one clears the field on the target. */
    @Test
    void emptyFieldsClearTheUsersFields() {
        String secret = environment.secrets().switchyardSecret();
        String userId = UUID.randomUUID().toString();
        UserUpsert filled = with(full(userId, "fay-" + userId, 0, List.of(), Map.of(), List.of(), List.of(), List.of(), null, null, null), null, null,
                null, null, null, null, SwitchyardEnvironment.TEST_FEDERATION_ID, null);
        assertEquals(204, apply(target, secret, batch(filled)).statusCode());
        String path = "/" + SwitchyardEnvironment.REALM + "/users/" + userId;
        JsonNode user = target.admin().get(path);
        assertEquals(List.of("fay-" + userId + "@example.org", "Dora", "Explorer", SwitchyardEnvironment.TEST_FEDERATION_ID),
                List.of(user.path("email").asText(), user.path("firstName").asText(), user.path("lastName").asText(), user.path("federationLink").asText()));

        UserUpsert cleared = new UserUpsert(userId, filled.username(), null, false, null, null, true, null, List.of(), 0, null, Map.of(), List.of(),
                List.of(), List.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), null, null);
        assertApplied(apply(target, secret, batch(cleared)));
        user = target.admin().get(path);
        for (String field : List.of("email", "firstName", "lastName", "createdTimestamp", "federationLink")) {
            assertTrue(user.path(field).isMissingNode() || user.path(field).isNull(), field + " is cleared: " + user);
        }
    }

    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void missingReferencesAndForeignEmailsAreNotApplicable(ClusterName cluster) {
        KeycloakNode node = node(cluster);
        String secret = environment.secrets().switchyardSecret();
        String userId = UUID.randomUUID().toString();
        String username = "erin-" + userId;
        UserUpsert valid = full(userId, username, 0, List.of(), Map.of(), List.of(), List.of(), List.of(), null, null, null);
        TestUser owner = createUser(node);
        String foreignEmail = owner.username() + "@example.org";
        Map<String, UserUpsert> rejected = new LinkedHashMap<>();
        rejected.put("no-such-client", with(valid, Map.of("no-such-client", List.of("viewer")), null, null, null, null, null, null, null));
        rejected.put("no-such-role", with(valid, Map.of(SwitchyardEnvironment.CLIENT_ID, List.of("no-such-role")), null, null, null, null, null, null,
                null));
        rejected.put("/no-such-group", with(valid, null, List.of("/no-such-group"), null, null, null, null, null, null));
        rejected.put("no-such-org", with(valid, null, null, List.of(new OrganizationMembership("no-such-org", "MANAGED")), null, null, null, null,
                null));
        rejected.put("/no-such-org-group", with(valid, null, null, List.of(new OrganizationMembership(ORGANIZATION, "UNMANAGED")),
                List.of(new OrganizationGroupMembership(ORGANIZATION, "/no-such-org-group")), null, null, null, null));
        rejected.put("no-such-scope", with(valid, null, null, null, null, List.of(new ConsentSnapshot(CONSENT_CLIENT, List.of("no-such-scope"))),
                null, null, null));
        rejected.put("no-such-idp", with(valid, null, null, null, null, null, List.of(new IdentityProviderLink("no-such-idp", "x", "x", null)), null,
                null));
        rejected.put("no-such-federation", with(valid, null, null, null, null, null, null, "no-such-federation", null));
        // R-APL-28: the reason names the user IDs, not the email
        rejected.put("the email of user " + userId + " belongs to user " + owner.id(), with(valid, null, null, null, null, null, null, null, foreignEmail));

        rejected.forEach((reference, upsert) -> {
            HttpResponse<String> response = apply(node, secret, batch(upsert));
            assertEquals(422, response.statusCode(), reference + ": " + response.body());
            assertTrue(read(response.body()).get("reason").asText().contains(reference), response.body());
            assertFalse(response.body().contains(foreignEmail), reference + ": no email in the reason");
            assertTrue(node.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty(),
                    reference + ": nothing left behind");
        });

        // R-APL-25: a user without import of a federation that the target lacks
        String federationLink = UUID.randomUUID().toString();
        FederatedUserUpsert federated = new FederatedUserUpsert("f:" + federationLink + ":" + username, federationLink, null,
                Map.of("firstName", List.of("Erin")), List.of(), List.of(), List.of(), List.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), null, null);
        HttpResponse<String> response = apply(node, secret, batch(federated));
        assertEquals(422, response.statusCode(), response.body());
        assertTrue(read(response.body()).get("reason").asText().contains(federationLink), response.body());
    }

    /** R-APL-31: the apply replaces the notes of the user session and of its client sessions, and clears the action and the redirect URI. */
    @Test
    void removedNotesAndAClearedActionAreGoneOnTheTarget() {
        String secret = environment.secrets().switchyardSecret();
        String userId = userId(target, SwitchyardEnvironment.USERNAME);
        String sid = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        Map<String, String> clientNotes = Map.of("startedAt", Integer.toString(now), "userSessionStartedAt", Integer.toString(now));
        Map<String, String> withExtra = new HashMap<>(clientNotes);
        withExtra.put("removed", "x");
        SessionSync noted = new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, "127.0.0.1", "openid-connect", false, now, now, "LOGGED_IN",
                Map.of("kept", "1", "removed", "2"), List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, SwitchyardEnvironment.REDIRECT_URI,
                        "AUTHENTICATE", now, now, withExtra)), null);
        assertEquals(204, apply(target, secret, batch(noted)).statusCode());
        String query = "SELECT s.data::jsonb->'notes' ? 'kept', s.data::jsonb->'notes' ? 'removed', c.data::jsonb->'notes' ? 'removed', "
                + "coalesce(c.data::jsonb->>'action', ''), coalesce(c.data::jsonb->>'redirectUri', '') FROM offline_user_session s "
                + "JOIN offline_client_session c ON c.user_session_id = s.user_session_id AND c.offline_flag = s.offline_flag "
                + "WHERE s.user_session_id = '" + sid + "' AND s.offline_flag = '0'";
        Await.until(SharedEnvironment.TIMEOUT, "the notes written",
                () -> ("t|t|t|AUTHENTICATE|" + SwitchyardEnvironment.REDIRECT_URI).equals(environment.queryGreenDatabase(query).trim()));

        SessionSync cleared = new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, "127.0.0.1", "openid-connect", false, now, now + 1, "LOGGED_IN",
                Map.of("kept", "1"), List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, null, null, now, now + 1, clientNotes)), null);
        assertApplied(apply(target, secret, batch(cleared)));
        Await.until(SharedEnvironment.TIMEOUT, "the notes removed", () -> "t|f|f||".equals(environment.queryGreenDatabase(query).trim()));
    }

    /** R-SPI-71: a consent that grants a client and a scope of the same name replicates both, as BLUE's snapshot tells them apart. */
    @Test
    void consentOfAClientNamedLikeAScopeReplicatesBoth() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        String twin = "twin-" + UUID.randomUUID();
        for (KeycloakNode node : List.of(blue, green)) {
            node.admin().post("/" + SwitchyardEnvironment.REALM + "/client-scopes", Map.of("name", twin, "protocol", "openid-connect"));
            node.admin().post("/" + SwitchyardEnvironment.REALM + "/clients", Map.of("clientId", twin, "consentRequired", true));
        }
        String userId = UUID.randomUUID().toString();
        UserUpsert granted = with(full(userId, "gus-" + userId, 0, List.of(), Map.of(), List.of(), List.of(), List.of(), null, null, null), null, null,
                null, null, List.of(new ConsentSnapshot(twin, List.of(twin), true)), null, null, null);
        assertApplied(apply(blue, environment.secrets().switchyardSecret(), batch(granted)));
        String path = "/" + SwitchyardEnvironment.REALM + "/users/" + userId;
        assertEquals(List.of(twin, twin), grantedScopes(blue, path, twin), "the client and the scope on BLUE");

        // a change on BLUE sends the user's snapshot, with its consents, to GREEN
        ObjectNode user = (ObjectNode) blue.admin().get(path);
        user.put("firstName", "Gus");
        blue.admin().put(path, user);
        Await.until(SharedEnvironment.TIMEOUT, "the user on GREEN", () -> green.admin().send("GET", path, "").statusCode() == 200
                && "Gus".equals(green.admin().get(path).path("firstName").asText()));
        assertEquals(List.of(twin, twin), grantedScopes(green, path, twin), "the client and the scope on GREEN");
    }

    private static List<String> grantedScopes(KeycloakNode node, String path, String clientId) {
        for (JsonNode consent : node.admin().get(path + "/consents")) {
            if (clientId.equals(consent.get("clientId").asText())) {
                return texts(consent.get("grantedClientScopes"), null);
            }
        }
        return List.of();
    }

    @Test
    void logoutRemovesTheSessionAndAcceptsAnAbsentOne() {
        String secret = environment.secrets().switchyardSecret();
        String userId = userId(target, SwitchyardEnvironment.USERNAME);
        String sid = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        SessionSync sync = new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, "127.0.0.1", "openid-connect", false, now, now, "LOGGED_IN", Map.of(),
                List.of());
        assertEquals(204, apply(target, secret, batch(sync)).statusCode());
        assertTrue(hasSession(userId, sid));

        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode());
        assertFalse(hasSession(userId, sid));
        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode(), "absent session");
    }

    @Test
    void onlineAndOfflineFormsAreAppliedIndependently() {
        String secret = environment.secrets().switchyardSecret();
        String userId = userId(target, SwitchyardEnvironment.USERNAME);
        String sid = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        SessionSync online = sessionForm(sid, userId, now, now, null);
        SessionSync offline = sessionForm(sid, userId, now, now + 30, true);
        assertEquals(204, apply(target, secret, batch(online)).statusCode());
        assertEquals(204, apply(target, secret, batch(offline)).statusCode());
        assertEquals(now * 1000L, session(target, userId, sid).get("lastAccess").asLong(), "the online session keeps its refresh time");
        assertEquals((now + 30) * 1000L, offlineSession(target, userId, sid).get("lastAccess").asLong(), "the offline session");

        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId, true))).statusCode());
        assertNull(offlineSession(target, userId, sid), "the offline session is gone");
        assertTrue(hasSession(userId, sid), "the online session remains");

        assertEquals(204, apply(target, secret, batch(offline)).statusCode());
        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId))).statusCode());
        assertFalse(hasSession(userId, sid), "the online session is gone");
        assertNotNull(offlineSession(target, userId, sid), "the offline session remains");
        assertEquals(204, apply(target, secret, batch(new SessionLogout(sid, userId, true))).statusCode());
    }

    // R-APL-16: a captured batch lists all client sessions, as a resync batch does
    @Test
    void sessionSyncRemovesTheClientSessionsItDoesNotList() {
        String secret = environment.secrets().switchyardSecret();
        String userId = userId(target, SwitchyardEnvironment.USERNAME);
        String sid = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        SessionSync one = sessionForm(sid, userId, now, now, null);
        ClientSessionSnapshot consent = new ClientSessionSnapshot("switchyard-consent", SwitchyardEnvironment.REDIRECT_URI, "AUTHENTICATE", now, now,
                Map.of());
        SessionSync both = new SessionSync(sid, userId, one.loginUsername(), one.ipAddress(), one.authMethod(), one.rememberMe(), one.started(),
                one.lastSessionRefresh(), one.state(), one.notes(), List.of(one.clientSessions().get(0), consent), null);
        assertEquals(204, apply(target, secret, batch(both)).statusCode());
        assertEquals(List.of(SwitchyardEnvironment.CLIENT_ID, "switchyard-consent"), clients(target, userId, sid));

        assertEquals(204, apply(target, secret, batch(one)).statusCode());
        assertEquals(List.of(SwitchyardEnvironment.CLIENT_ID), clients(target, userId, sid));
    }

    private static SessionSync sessionForm(String sid, String userId, int started, int lastRefresh, Boolean offline) {
        Map<String, String> clientNotes = Map.of("startedAt", Integer.toString(started), "userSessionStartedAt", Integer.toString(started));
        return new SessionSync(sid, userId, SwitchyardEnvironment.USERNAME, "127.0.0.1", "openid-connect", false, started, lastRefresh, "LOGGED_IN", Map.of(),
                List.of(new ClientSessionSnapshot(SwitchyardEnvironment.CLIENT_ID, SwitchyardEnvironment.REDIRECT_URI, "AUTHENTICATE", started,
                        lastRefresh, clientNotes)), offline);
    }

    // A pushed authorization request is a single-use record whose notes the authorization endpoint consumes, so it shows the record.
    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void singleUseRecordsArePutReplacedAndRemoved(ClusterName cluster) {
        KeycloakNode node = node(cluster);
        // The wire uses the key of 26.6.4, to which 26.8.2 adds the realm ID (D-51)
        String par = "par:";
        String secret = environment.secrets().switchyardSecret();
        long now = System.currentTimeMillis();
        long fromNodeBefore = accepted(cluster == ClusterName.BLUE ? "GREEN" : "BLUE");

        String put = UUID.randomUUID().toString();
        assertEquals(204, apply(node, secret, batch(new SingleUsePut(par + put, now + 60_000, parNotes(SwitchyardEnvironment.REDIRECT_URI)))).statusCode());

        String expired = UUID.randomUUID().toString();
        assertEquals(204, apply(node, secret, batch(new SingleUsePut(par + expired, now - 1_000, parNotes(SwitchyardEnvironment.REDIRECT_URI)))).statusCode());

        String replaced = UUID.randomUUID().toString();
        // Two batches, as a batch carries one item per key, and 26.8.2 stores a put only at the commit
        assertEquals(204, apply(node, secret, batch(new SingleUsePut(par + replaced, now + 60_000, parNotes("https://elsewhere.example/cb"))))
                .statusCode());
        assertEquals(204, apply(node, secret, batch(new SingleUsePut(par + replaced, null, parNotes(SwitchyardEnvironment.REDIRECT_URI))))
                .statusCode());

        String absent = UUID.randomUUID().toString();
        assertEquals(204, apply(node, secret, batch(new SingleUsePut(par + absent, null, parNotes(SwitchyardEnvironment.REDIRECT_URI)))).statusCode());

        String removed = UUID.randomUUID().toString();
        assertEquals(204, apply(node, secret, batch(new SingleUsePut(par + removed, now + 60_000, parNotes(SwitchyardEnvironment.REDIRECT_URI)))).statusCode());
        assertEquals(204, apply(node, secret, batch(new SingleUseRemove(par + removed))).statusCode());
        assertEquals(204, apply(node, secret, batch(new SingleUseRemove(par + removed))).statusCode(), "an absent record");

        assertEquals(fromNodeBefore, accepted(cluster == ClusterName.BLUE ? "GREEN" : "BLUE"), "an applied batch produces no batch");

        // The authorization endpoint consumes a found request, which the node then replicates as its own write
        assertEquals(200, authorize(node, put), "a stored request");
        assertEquals(400, authorize(node, expired), "an expired put is skipped");
        assertEquals(200, authorize(node, replaced), "the replaced notes");
        assertEquals(400, authorize(node, absent), "a replace of an absent record stores nothing");
        assertEquals(400, authorize(node, removed), "a removed record");
    }

    // R-APL-17: 26.6.4 stores the revocation in the single-use store, 26.8.2 through RevokedTokenProvider
    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void tokenRevokeMakesTheTokenInactive(ClusterName cluster) {
        KeycloakNode node = node(cluster);
        String secret = environment.secrets().switchyardSecret();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(node);
        Browser browser = new Browser(environment.publicUrl(), node.baseUrl());
        String revoked = browser.login(user.username(), user.password(), clientSecret).get("access_token").asText();
        String expired = new Browser(environment.publicUrl(), node.baseUrl()).login(user.username(), user.password(), clientSecret)
                .get("access_token").asText();
        long expiresAt = Browser.claims(revoked).get("exp").asLong() * 1000;

        TokenRevoke revoke = new TokenRevoke(Browser.claims(revoked).get("jti").asText(), expiresAt);
        assertEquals(204, apply(node, secret, batch(revoke)).statusCode());
        assertEquals(204, apply(node, secret, batch(revoke)).statusCode(), "an existing entry");
        assertEquals(204, apply(node, secret, batch(new TokenRevoke(Browser.claims(expired).get("jti").asText(), System.currentTimeMillis() - 1_000)))
                .statusCode());

        assertFalse(browser.active(revoked, clientSecret), "the revoked token");
        assertTrue(browser.active(expired, clientSecret), "an expired item is skipped");
    }

    // R-APL-29, scenario step 9: 26.6 keys a used client assertion by its bare jti, 26.7 and later by the validator's prefix and the jti;
    // each node gets one record in each format, so the default pair covers both directions
    @ParameterizedTest
    @EnumSource(ClusterName.class)
    void usedClientAssertionsOfTheOtherKeyFormatCannotBeUsedAgain(ClusterName cluster) {
        KeycloakNode node = node(cluster);
        String secret = environment.secrets().switchyardSecret();
        String clientId = "assertion-" + UUID.randomUUID().toString().substring(0, 8);
        String clientSecret = UUID.randomUUID().toString() + UUID.randomUUID();
        String id = node.admin().create("/" + SwitchyardEnvironment.REALM + "/clients", Map.of("clientId", clientId, "publicClient", false,
                "standardFlowEnabled", false, "clientAuthenticatorType", "client-secret-jwt", "secret", clientSecret));
        try {
            long expiresAt = System.currentTimeMillis() + 60_000;
            String fromBefore267 = UUID.randomUUID().toString();
            assertEquals(204, apply(node, secret, singleUseFrom("26.6.4", new SingleUsePut(fromBefore267, expiresAt, null))).statusCode());
            String from268 = UUID.randomUUID().toString();
            assertEquals(204, apply(node, secret, singleUseFrom("26.8.2", new SingleUsePut("jwtclientsecretvalidator:" + from268, expiresAt, null)))
                    .statusCode());

            String fresh = UUID.randomUUID().toString();
            assertEquals(200, introspectWithAssertion(node, clientId, clientSecret, fresh), "a fresh assertion authenticates the client");
            assertTrue(introspectWithAssertion(node, clientId, clientSecret, fresh) != 200, "a reused assertion");
            assertTrue(introspectWithAssertion(node, clientId, clientSecret, fromBefore267) != 200, "an assertion used on 26.6");
            assertTrue(introspectWithAssertion(node, clientId, clientSecret, from268) != 200, "an assertion used on 26.8");
        } finally {
            node.admin().delete("/" + SwitchyardEnvironment.REALM + "/clients/" + id);
        }
        awaitDelivered();
    }

    private static SwitchyardBatch singleUseFrom(String sourceVersion, SingleUsePut put) {
        return Sealing.batch(ClusterName.BLUE, sourceVersion, List.of(), List.of(), null, List.of(put), null, null);
    }

    // The introspection endpoint authenticates the client before it reads the token, so it needs no service account
    private static int introspectWithAssertion(KeycloakNode node, String clientId, String clientSecret, String jti) {
        long now = System.currentTimeMillis() / 1000;
        String audience = environment.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM;
        String header = base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String claims = base64Url(("{\"iss\":\"" + clientId + "\",\"sub\":\"" + clientId + "\",\"aud\":\"" + audience + "\",\"jti\":\"" + jti
                + "\",\"iat\":" + now + ",\"exp\":" + (now + 60) + "}").getBytes(StandardCharsets.UTF_8));
        String assertion;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(clientSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            assertion = header + "." + claims + "." + base64Url(mac.doFinal((header + "." + claims).getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        String form = "token=none&client_id=" + clientId + "&client_assertion_type="
                + URLEncoder.encode("urn:ietf:params:oauth:client-assertion-type:jwt-bearer", StandardCharsets.UTF_8) + "&client_assertion=" + assertion;
        URI uri = URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/protocol/openid-connect/token/introspect");
        try {
            return HTTP.send(HttpRequest.newBuilder(uri).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Map<String, String> parNotes(String redirectUri) {
        return Map.of("client_id", SwitchyardEnvironment.CLIENT_ID, "response_type", "code", "scope", "openid", "redirect_uri", redirectUri,
                "state", "s", "par.created.time", Long.toString(System.currentTimeMillis()));
    }

    private static int authorize(KeycloakNode node, String requestKey) {
        URI uri = URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/protocol/openid-connect/auth?client_id="
                + SwitchyardEnvironment.CLIENT_ID + "&request_uri=" + URLEncoder.encode("urn:ietf:params:oauth:request_uri:" + requestKey,
                StandardCharsets.UTF_8));
        try {
            HttpResponse<Void> response = HTTP.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding());
            // A valid request continues to the login form, possibly through a redirect; an invalid one shows an error
            boolean found = response.statusCode() == 200
                    || response.statusCode() == 302 && !response.headers().firstValue("Location").orElse("").contains("error=");
            return found ? 200 : response.statusCode();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void rejectionRollsBackTheWholeBatch() {
        String secret = environment.secrets().switchyardSecret();
        String userId = UUID.randomUUID().toString();
        int now = (int) (System.currentTimeMillis() / 1000);
        String username = "carol-" + userId;
        UserUpsert upsert = basic(userId, username, null, null, null, null, true, null, List.of());
        SessionSync sync = new SessionSync(UUID.randomUUID().toString(), userId, username, "127.0.0.1", "openid-connect", false, now, now, "LOGGED_IN", Map.of(),
                List.of(new ClientSessionSnapshot("no-such-client", null, null, now, now, Map.of())));

        HttpResponse<String> response = apply(target, secret, batch(upsert, sync));

        assertEquals(422, response.statusCode());
        JsonNode body = read(response.body());
        assertEquals("not_applicable", body.get("error").asText());
        assertEquals(1, body.get("item").asInt());
        assertTrue(body.get("reason").asText().contains("no-such-client"), body.toString());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty(), "nothing left behind");

        UserUpsert missingRole = basic(userId, username, null, null, null, null, true, null, List.of("no-such-role"));
        assertEquals(422, apply(target, secret, batch(missingRole)).statusCode());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty(), "nothing left behind");
    }

    /** R-DLV-18: a batch that cannot lock its user's row before its time answers 503 and changes nothing, and the user's next batch applies. */
    @Test
    void batchThatCannotApplyInTimeIsRefused() {
        String secret = environment.secrets().switchyardSecret();
        String userId = UUID.randomUUID().toString();
        String username = "late-" + userId;
        assertApplied(apply(target, secret, batch(basic(userId, username, "first@example.org", true, null, null, true, null, List.of()))));
        UserUpsert stale = basic(userId, username, "stale@example.org", true, null, null, true, null, List.of());

        CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase, "SELECT 1 FROM user_entity WHERE id = '" + userId + "' FOR UPDATE", "8.5");
        long started = System.currentTimeMillis();
        HttpResponse<String> refused;
        try {
            refused = apply(target, secret, batch(stale), started + 1_000);
        } finally {
            releaseInDatabase(environment::queryGreenDatabase, "8.5", lock);
        }

        assertEquals(503, refused.statusCode(), refused.body());
        assertEquals("apply_too_late", read(refused.body()).get("error").asText());
        assertTrue(System.currentTimeMillis() - started < 8_000, "the apply gave up at its time, not when the lock ended");
        assertEquals("first@example.org", email(username));

        assertApplied(apply(target, secret, batch(basic(userId, username, "next@example.org", true, null, null, true, null, List.of())),
                System.currentTimeMillis() + 25_000));
        assertEquals("next@example.org", email(username));

        HttpResponse<String> past = apply(target, secret, batch(stale), System.currentTimeMillis() - 1);
        assertEquals(503, past.statusCode(), past.body());
        assertEquals("next@example.org", email(username));
    }

    private static String email(String username) {
        return target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).get(0).get("email").asText();
    }

    @Test
    void wrongOrMissingSecretIsRejected() {
        String username = "mallory-" + UUID.randomUUID();
        UserUpsert upsert = basic(UUID.randomUUID().toString(), username, null, null, null, null, true, null, null);
        assertEquals(401, apply(target, "wrong", batch(upsert)).statusCode());
        assertEquals(401, apply(target, null, batch(upsert)).statusCode());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty());
        // R-LOG-2: the first failure from this address in a minute logs a WARN line, maybe from another test of this class;
        // R-LOG-7: it names the endpoint, not the path a caller chose, and quotes the address
        var warnings = target.logs().lines().filter(line -> line.contains("WARN") && line.contains("failed authentication")).toList();
        assertTrue(warnings.stream().anyMatch(line -> line.matches(".*A request to the (apply|capture|preflight) endpoint from \"[^\"]+\" failed authentication.*")),
                warnings.toString());
        assertTrue(warnings.stream().noneMatch(line -> line.contains("/switchyard/")), warnings.toString());
    }

    // R-CAP-1, R-CAP-6: the capture endpoint lives only in the admin realm, behind the shared secret
    @Test
    void captureEndpointNeedsTheAdminRealmAndTheSecret() {
        String secret = environment.secrets().switchyardSecret();
        assertEquals(404, SharedEnvironment.capture(target, SwitchyardEnvironment.REALM, secret, null).statusCode());
        assertEquals(401, SharedEnvironment.capture(target, "master", "wrong", null).statusCode());
        assertEquals(401, SharedEnvironment.capture(target, "master", null, "{\"state\":\"SLEEPING\"}").statusCode());
        HttpResponse<String> bad = SharedEnvironment.capture(target, "master", secret, "{\"state\":\"AWAKE\"}");
        assertEquals(400, bad.statusCode());
        assertEquals("invalid_request", read(bad.body()).get("error").asText());
        HttpResponse<String> report = SharedEnvironment.capture(target, "master", secret, null);
        assertEquals(200, report.statusCode());
        JsonNode body = read(report.body());
        assertEquals("GREEN", body.get("cluster").asText());
        assertEquals("RECORDING", body.get("record").get("state").asText());
        assertTrue(body.get("refreshIntervalMillis").asLong() > 0);
    }

    @Test
    void unknownItemTypeIsNotApplicable() {
        String body = """
                {"schemaVersion":2,"batchId":"%s","sourceCluster":"BLUE","sourceVersion":"26.6.4","realm":"%s","createdAt":0,"userIds":[],
                 "items":[{"type":"FUTURE_THING","userId":"x"}]}""".formatted(UUID.randomUUID(), SwitchyardEnvironment.REALM);
        double rejectedBefore = appliedBatches("rejected");
        HttpResponse<String> response = post(target, environment.secrets().switchyardSecret(), body);
        assertEquals(422, response.statusCode());
        assertEquals("not_applicable", read(response.body()).get("error").asText());
        assertEquals(rejectedBefore + 1, appliedBatches("rejected"), "R-MET-8");
    }

    @Test
    void batchWithoutSourceVersionIsRejected() {
        String username = "nova-" + UUID.randomUUID();
        String body = """
                {"schemaVersion":2,"batchId":"%s","sourceCluster":"BLUE","realm":"%s","createdAt":0,"userIds":["%s"],
                 "items":[{"type":"USER_UPSERT","userId":"%s","username":"%s","enabled":true}]}"""
                .formatted(UUID.randomUUID(), SwitchyardEnvironment.REALM, username, username, username);
        HttpResponse<String> response = post(target, environment.secrets().switchyardSecret(), body);
        assertEquals(400, response.statusCode());
        assertEquals("invalid_batch", read(response.body()).get("error").asText());
        assertTrue(target.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).isEmpty(), "nothing applied");
    }

    /** R-APL-19 … R-APL-21, D-94: an event of a type the target does not know is skipped and counted, and the batch's other items apply. */
    @Test
    void storedEventOfAnUnknownTypeIsSkippedAndCounted() {
        String realmId = target.admin().get("/" + SwitchyardEnvironment.REALM).get("id").asText();
        String userId = UUID.randomUUID().toString();
        long time = System.currentTimeMillis();
        StoredEvent known = new StoredEvent(new StoredEvent.Event(UUID.randomUUID().toString(), time, "LOGIN", realmId, SwitchyardEnvironment.CLIENT_ID,
                userId, null, "10.0.0.1", null, Map.of("username", "erin")));
        StoredEvent unknownType = new StoredEvent(new StoredEvent.Event(UUID.randomUUID().toString(), time, "FUTURE_LOGIN", realmId, null, userId,
                null, null, null, null));
        StoredAdminEvent unknownOperation = new StoredAdminEvent(new StoredAdminEvent.Event(UUID.randomUUID().toString(), time, realmId, null,
                "FUTURE_OPERATION", "USER", "users/" + userId, null, null, null));
        double userBefore = skippedEvents("user");
        double adminBefore = skippedEvents("admin");
        double appliedBefore = appliedBatches("applied");
        String sends = "switchyard_capture_send_seconds_count";
        double sendsBefore = scrape(target, sends);

        assertEquals(204, apply(target, environment.secrets().switchyardSecret(), batch(unknownType, known, unknownOperation)).statusCode());
        // R-TST-17: the known event applies with the mixed batch, not only with the batch below
        JsonNode mixed = events(target, userId);
        assertEquals(1, mixed.size(), mixed.toString());
        assertEquals(known.event().id(), mixed.get(0).get("id").asText());
        assertEquals(204, apply(target, environment.secrets().switchyardSecret(), batch(known)).statusCode(), "applying twice");

        JsonNode events = events(target, userId);
        assertEquals(1, events.size(), events.toString());
        assertEquals(known.event().id(), events.get(0).get("id").asText());
        assertEquals(time, events.get(0).get("time").asLong());
        assertEquals(userBefore + 1, skippedEvents("user"));
        assertEquals(adminBefore + 1, skippedEvents("admin"));
        // R-MET-8: at least, as the proxy may deliver other batches meanwhile
        assertTrue(appliedBatches("applied") >= appliedBefore + 2);
        // R-TST-17: the target captures nothing from the applies, as nothing else writes to it in this class
        assertEquals(sendsBefore, scrape(target, sends), "the target's sends");
        String logs = target.logs();
        assertTrue(logs.contains("Skipped the stored user event " + unknownType.event().id() + " of the unknown type FUTURE_LOGIN from Keycloak 26.6.4"),
                "the WARN line");
        assertTrue(logs.contains("Skipped the stored admin event " + unknownOperation.event().id() + " of the unknown type FUTURE_OPERATION"));
    }

    private static double skippedEvents(String kind) {
        return scrape(target, "switchyard_apply_skipped_events_total{kind=\"" + kind + "\"");
    }

    private static double appliedBatches(String outcome) {
        return scrape(target, "switchyard_apply_batches_total{outcome=\"" + outcome + "\"");
    }

    private static SwitchyardBatch batch(SwitchyardPayload... items) {
        return Sealing.batch(ClusterName.BLUE, "26.6.4", List.of(items).stream().map(SwitchyardPayload::userId).filter(Objects::nonNull).distinct().toList(), sessionIds(items), null, List.of(items),
                null, null);
    }

    private static KeycloakNode node(ClusterName cluster) {
        return cluster == ClusterName.BLUE ? environment.blueNode() : environment.greenNode();
    }

    private static CredentialSnapshot otp(String label) {
        return new CredentialSnapshot(UUID.randomUUID().toString(), "otp", label, System.currentTimeMillis(),
                "{\"value\":\"JBSWY3DPEHPK3PXP" + label.length() + "\"}",
                "{\"subType\":\"totp\",\"digits\":6,\"counter\":0,\"period\":30,\"algorithm\":\"HmacSHA1\"}");
    }

    private static UserUpsert full(String userId, String username, int notBefore, List<CredentialSnapshot> credentials,
            Map<String, List<String>> attributes, List<String> requiredActions, List<String> realmRoles, List<String> groups, IdentityProviderLink link,
            String membershipType, List<String> consentScopes) {
        return new UserUpsert(userId, username, username + "@example.org", true, "Dora", "Explorer", true, 1_700_000_000_000L, realmRoles,
                notBefore, null, attributes, requiredActions, credentials, link == null ? List.of() : List.of(link),
                membershipType == null ? Map.of() : Map.of(SwitchyardEnvironment.CLIENT_ID, List.of("viewer")), groups,
                membershipType == null ? List.of() : List.of(new OrganizationMembership(ORGANIZATION, membershipType)),
                membershipType == null ? List.of() : List.of(new OrganizationGroupMembership(ORGANIZATION, "/engineering")),
                consentScopes == null ? List.of() : List.of(new ConsentSnapshot(CONSENT_CLIENT, consentScopes)), null, null);
    }

    // Only the scalar fields and realm roles; all other fields are absent.
    private static UserUpsert basic(String userId, String username, String email, Boolean emailVerified, String firstName, String lastName,
            Boolean enabled, Long createdTimestamp, List<String> realmRoles) {
        return new UserUpsert(userId, username, email, emailVerified, firstName, lastName, enabled, createdTimestamp, realmRoles, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
    }

    private static UserUpsert with(UserUpsert base, Map<String, List<String>> clientRoles, List<String> groups,
            List<OrganizationMembership> organizations, List<OrganizationGroupMembership> organizationGroups, List<ConsentSnapshot> consents,
            List<IdentityProviderLink> links, String federationLink, String email) {
        return new UserUpsert(base.userId(), base.username(), email == null ? base.email() : email, base.emailVerified(), base.firstName(),
                base.lastName(), base.enabled(), base.createdTimestamp(), base.realmRoles(), base.notBefore(), federationLink, base.attributes(),
                base.requiredActions(), base.credentials(), links == null ? base.identityProviderLinks() : links,
                clientRoles == null ? base.clientRoles() : clientRoles, groups == null ? base.groups() : groups,
                organizations == null ? base.organizations() : organizations, organizationGroups == null ? base.organizationGroups() : organizationGroups,
                consents == null ? base.consents() : consents, null, null);
    }

    private static void assertUser(KeycloakNode node, UserUpsert expected) {
        String path = "/" + SwitchyardEnvironment.REALM + "/users/" + expected.userId();
        showUnmanagedAttributes(node);
        JsonNode user = node.admin().get(path);
        assertEquals(expected.username(), user.get("username").asText());
        assertEquals(expected.email(), user.get("email").asText());
        assertEquals(expected.createdTimestamp(), user.get("createdTimestamp").asLong());
        assertEquals(expected.notBefore(), user.get("notBefore").asInt(), "not-before");
        assertEquals(Set.copyOf(expected.requiredActions()), Set.copyOf(texts(user.get("requiredActions"), null)), "required actions");
        assertEquals(expected.attributes(), MAPPER.convertValue(node.admin().get(path + "/unmanagedAttributes"),
                new TypeReference<Map<String, List<String>>>() { }), "attributes");

        List<String> credentials = new ArrayList<>();
        for (JsonNode credential : node.admin().get(path + "/credentials")) {
            credentials.add(credential.get("id").asText() + " " + credential.get("type").asText() + " " + credential.path("userLabel").asText(null) + " "
                    + credential.get("createdDate").asLong());
        }
        assertEquals(expected.credentials().stream().map(c -> c.id() + " " + c.type() + " " + c.userLabel() + " " + c.createdDate()).toList(),
                credentials, "credentials in order");

        List<String> links = new ArrayList<>();
        node.admin().get(path + "/federated-identity").forEach(link -> links.add(link.get("identityProvider").asText() + " "
                + link.get("userId").asText() + " " + link.get("userName").asText()));
        assertEquals(expected.identityProviderLinks().stream().map(l -> l.alias() + " " + l.userId() + " " + l.username()).toList(), links, "links");

        assertEquals(Set.copyOf(expected.realmRoles()), Set.copyOf(texts(node.admin().get(path + "/role-mappings/realm"), "name")), "realm roles");
        String appId = node.admin().get("/" + SwitchyardEnvironment.REALM + "/clients?clientId=" + SwitchyardEnvironment.CLIENT_ID).get(0).get("id")
                .asText();
        assertEquals(expected.clientRoles().getOrDefault(SwitchyardEnvironment.CLIENT_ID, List.of()),
                texts(node.admin().get(path + "/role-mappings/clients/" + appId), "name"), "client roles");
        assertEquals(Set.copyOf(expected.groups()), Set.copyOf(texts(node.admin().get(path + "/groups"), "path")), "groups");

        String orgId = null;
        for (JsonNode organization : node.admin().get("/" + SwitchyardEnvironment.REALM + "/organizations")) {
            if (organization.get("alias").asText().equals(ORGANIZATION)) {
                orgId = organization.get("id").asText();
            }
        }
        assertNotNull(orgId, "organization " + ORGANIZATION);
        JsonNode member = node.admin().get("/" + SwitchyardEnvironment.REALM + "/organizations/" + orgId + "/members/" + expected.userId());
        assertEquals(expected.organizations().isEmpty() ? null : expected.organizations().get(0).membershipType(),
                member == null ? null : member.get("membershipType").asText(), "membership type");
        if (member != null) {
            assertEquals(expected.organizationGroups().stream().map(OrganizationGroupMembership::groupPath).toList(), texts(node.admin().get(
                    "/" + SwitchyardEnvironment.REALM + "/organizations/" + orgId + "/members/" + expected.userId() + "/groups"), "path"),
                    "organization groups");
        }

        Map<String, Set<String>> consents = new HashMap<>();
        node.admin().get(path + "/consents").forEach(consent -> consents.put(consent.get("clientId").asText(),
                Set.copyOf(texts(consent.get("grantedClientScopes"), null))));
        Map<String, Set<String>> expectedConsents = new HashMap<>();
        expected.consents().forEach(consent -> expectedConsents.put(consent.clientId(), Set.copyOf(consent.clientScopes())));
        assertEquals(expectedConsents, consents, "consents");
    }

    private static void assertApplied(HttpResponse<String> response) {
        assertEquals(204, response.statusCode(), response.body());
    }

    // The admin API hides attributes outside the user profile unless the realm's policy shows them.
    private static void showUnmanagedAttributes(KeycloakNode node) {
        String path = "/" + SwitchyardEnvironment.REALM + "/users/profile";
        ObjectNode profile = (ObjectNode) node.admin().get(path);
        if (!profile.has("unmanagedAttributePolicy")) {
            profile.put("unmanagedAttributePolicy", "ADMIN_VIEW");
            node.admin().put(path, profile);
        }
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> texts = new ArrayList<>();
        if (array != null) {
            array.forEach(item -> texts.add(field == null ? item.asText() : item.get(field).asText()));
        }
        return texts;
    }

    private static List<String> sessionIds(SwitchyardPayload... items) {
        return List.of(items).stream()
                .map(item -> switch (item) {
                    case SessionSync sync -> sync.sessionId();
                    case SessionLogout logout -> logout.sessionId();
                    default -> null;
                })
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private static String userId(KeycloakNode node, String username) {
        return node.admin().get("/" + SwitchyardEnvironment.REALM + "/users?exact=true&username=" + username).get(0).get("id").asText();
    }

    private static JsonNode session(KeycloakNode node, String userId, String sid) {
        for (JsonNode session : node.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        throw new AssertionError("No session " + sid + " on " + node.name());
    }

    private static boolean hasSession(String userId, String sid) {
        for (JsonNode session : target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/sessions")) {
            if (session.get("id").asText().equals(sid)) {
                return true;
            }
        }
        return false;
    }

    // the events on the node that its peer did not store first, as mirrored events keep their IDs (R-APL-19)
    private static List<String> ownEvents(KeycloakNode node, String userId) {
        KeycloakNode peer = node == environment.blueNode() ? environment.greenNode() : environment.blueNode();
        Set<String> peerIds = Set.copyOf(texts(events(peer, userId), "id"));
        return texts(events(node, userId), "id").stream().filter(id -> !peerIds.contains(id)).toList();
    }

    private static JsonNode events(KeycloakNode node, String userId) {
        return node.admin().get("/" + SwitchyardEnvironment.REALM + "/events?user=" + userId);
    }

    private static List<String> roleNames(String userId) {
        List<String> names = new ArrayList<>();
        target.admin().get("/" + SwitchyardEnvironment.REALM + "/users/" + userId + "/role-mappings/realm").forEach(role -> names.add(role.get("name").asText()));
        return names;
    }

    private static JsonNode read(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
