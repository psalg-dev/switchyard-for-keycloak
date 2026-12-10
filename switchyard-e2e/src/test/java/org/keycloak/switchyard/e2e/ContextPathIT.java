// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * Both clusters serve Keycloak on the relative path {@code /my-keycloak}, the proxy's cluster URLs carry it and both sides read {@code X-Forwarded-*},
 * as behind a shared ingress that passes the path on (R-TST-6721, D-67305): a login, a refresh, a refused frozen write, the extension's {@code 404}
 * and a cutover with a drain run through the proxy while Switchyard records, and Keycloak's answers to the measured forms of a path are checked
 * straight at a node.
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class ContextPathIT {

    private static final String RELATIVE_PATH = "/my-keycloak";

    private static SwitchyardEnvironment environment;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxy(RELATIVE_PATH);
        environment.cloneBlueDatabase();
        environment.startGreen();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    void aLoginAcrossADrainRunsBelowTheRelativePathWhileRecording() throws Exception {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        assertTrue(proxy.publicUrl().endsWith(RELATIVE_PATH), proxy.publicUrl());
        assertEquals("RECORDING", proxy.status().path("capture").asText());
        TestUser user = createUser(environment.blueNode());
        awaitDelivered(environment);

        AdminClient adminViaProxy = new AdminClient(proxy.publicUrl(), environment.secrets().adminClientSecret());
        HttpResponse<String> role = adminViaProxy.send("POST", "/" + SwitchyardEnvironment.REALM + "/roles", "{\"name\":\"context-path-role\"}");
        assertEquals(409, role.statusCode(), role.body());
        for (KeycloakNode node : List.of(environment.blueNode(), environment.greenNode())) {
            assertNull(node.admin().get("/" + SwitchyardEnvironment.REALM + "/roles/context-path-role"), "the refused write reached " + node.name());
        }

        String capture = "/realms/master/switchyard/capture";
        assertNotEquals(404, send(environment.blueNode().baseUrl() + capture).statusCode(), "the node serves the extension's endpoint below the relative path");
        assertEquals(404, send(proxy.publicUrl() + capture).statusCode(), "the proxy blocks it below the relative path");

        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        assertTrue(browser.cookie("AUTH_SESSION_ID").endsWith("~sy-blue"), "the flow cookie names BLUE: " + browser.cookie("AUTH_SESSION_ID"));
        proxy.cutover("GREEN", Duration.ofSeconds(10));
        try {
            assertEquals("DRAINING_TO_GREEN", proxy.status().get("mode").asText());
            // the flow continues on BLUE by its cookie's marker, and BLUE accepts the code only once the proxy removed the code's marker
            String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
            assertNotNull(code, "the login ends with a code");
            assertTrue(code.endsWith("~sy-blue"), "the code names BLUE: " + code);
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
            assertEquals(proxy.publicUrl() + "/realms/" + SwitchyardEnvironment.REALM, Browser.claims(tokens.get("access_token").asText()).get("iss").asText());
            // during the drain the refresh goes to GREEN, held until the batch with the session arrived there
            JsonNode refreshed = new Browser(proxy.publicUrl(), proxy.publicUrl()).refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the session on GREEN");
            proxy.awaitMode("GREEN");
            assertTrue(proxy.status().get("timeline").toString().contains("CLOSING"), "the switch drained and closed: " + proxy.status().get("timeline"));
            new Browser(proxy.publicUrl(), proxy.publicUrl()).refresh(refreshed.get("refresh_token").asText(), clientSecret);
        } finally {
            awaitDelivered(environment);
            proxy.cutover("BLUE");
        }
    }

    /** Keycloak's answers that D-67301 and D-67302 rely on, on both versions; a minor that starts to serve one of these forms fails here (plan of 67026). */
    @Test
    void keycloakServesNothingOutsideItsRelativePathAndRefusesPathsThatAreNotNormalized() throws Exception {
        for (KeycloakNode keycloak : List.of(environment.blueNode(), environment.greenNode())) {
            String node = keycloak.baseUrl().substring(0, keycloak.baseUrl().length() - RELATIVE_PATH.length());
            assertEquals(302, send(node + "/").statusCode(), keycloak.name());
            assertEquals(302, send("POST", node + "/").statusCode(), keycloak.name());
            assertEquals(200, send(node + RELATIVE_PATH + "/realms/master").statusCode(), keycloak.name());
            assertEquals(404, send("POST", node + "/realms/master/protocol/openid-connect/token").statusCode(), keycloak.name());
            for (String path : List.of("/realms/master", "/admin/", "/resources/x", "/my-keycloak-old/realms/master", "/MY-KEYCLOAK/realms/master",
                    "/my-keycloak;x=1/realms/master", "/my-keycloak%2Frealms/master", "/my-keycloak/%2e%2e/realms/master")) {
                assertEquals(404, send(node + path).statusCode(), keycloak.name() + " " + path);
            }
            for (String path : List.of("/foo/../my-keycloak/realms/master", "/foo/%2e%2e/my-keycloak/realms/master", "//my-keycloak/realms/master",
                    "/my-keycloak//realms/master", "/my-keycloak/./realms/master", "/my%2Dkeycloak/realms/master",
                    "/my-keycloak/realms/master/%73witchyard/capture", "/my-keycloak/realms/master;x/account", "/my-keycloak/realms//master",
                    "/my-keycloak/realms/x/../master")) {
                assertEquals(400, send(node + path).statusCode(), keycloak.name() + " " + path);
            }
            assertEquals(404, send(keycloak.managementUrl() + "/health/ready").statusCode(), keycloak.name());
            assertEquals(200, send(keycloak.managementUrl() + RELATIVE_PATH + "/health/ready").statusCode(), keycloak.name());
        }
    }

    private HttpResponse<String> send(String method, String url) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String url) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
