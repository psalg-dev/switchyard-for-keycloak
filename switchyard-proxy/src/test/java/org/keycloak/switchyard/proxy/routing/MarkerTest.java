// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.RawRequest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.StateStore;

/** R-PRX-3 … R-PRX-7 and the token body limit of R-PRX-16, against in-process Vert.x stubs. */
@QuarkusTest
@TestProfile(MarkerTest.Own.class)
class MarkerTest {

    /** Gives this class its own application, because a test sets the desired capture state, which others expect to be unknown. */
    public static class Own implements QuarkusTestProfile {
    }

    private static final String TOKEN = "/realms/master/protocol/openid-connect/token";
    private static final String LOGIN_ACTIONS = "/realms/master/login-actions/authenticate?session_code=s&tab_id=t";
    private static final String FORM = "application/x-www-form-urlencoded";

    private static final String FORM_POST_PAGE = """
            <html><head><title>Submitting</title></head>
            <body onload="javascript:document.forms[0].submit()">
            <form method="post" action="https://app.example/cb">
            <input type="hidden" name="code" value="abc.def-ghi_jkl"/>
            <input type="hidden" name="state" value="s&amp;1"/>
            <noscript><button type="submit">Continue</button></noscript>
            </form></body></html>
            """;

    record Seen(String cluster, String uri, String cookie, String repeated, String contentLength, String body) {
    }

    private static final List<Seen> seen = new CopyOnWriteArrayList<>();
    private static Vertx vertx;
    private static HttpServer blueStub;
    private static HttpServer greenStub;
    private static HttpClient vertxClient;

    @Inject
    StateStore modes;

    @TestHTTPResource
    URL publicUrl;

    private final java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        blueStub = listen(18081, "blue");
        greenStub = listen(18082, "green");
        vertxClient = vertx.createHttpClient();
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertxClient.close();
        CompletableFuture.allOf(blueStub.close().toCompletionStage().toCompletableFuture(),
                greenStub.close().toCompletionStage().toCompletableFuture()).get(20, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @BeforeEach
    @AfterEach
    void reset() {
        for (Mode mode : Mode.values()) {
            modes.compareAndSet(mode, Mode.BLUE, "test");
        }
        seen.clear();
        modes.setCapture(CaptureState.RECORDING, "test");
    }

    private static HttpServer listen(int port, String cluster) throws Exception {
        return vertx.createHttpServer().requestHandler(req -> handle(cluster, req)).listen(port)
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    /** Echoes the cluster; replies with the {@code X-Set-Cookie} header, split at {@code " | "}, as cookies and, for {@code /redirect}, with {@code to} as the Location. */
    private static void handle(String cluster, HttpServerRequest req) {
        // the proxy's own capture polls would land between a test's requests
        if (req.path().equals("/realms/master/switchyard/capture")) {
            req.response().setStatusCode(404).end();
            return;
        }
        req.body().onSuccess(body -> {
            seen.add(new Seen(cluster, req.uri(), String.join("|", req.headers().getAll("Cookie")),
                    String.join("|", req.headers().getAll("X-Repeat")),
                    req.getHeader("Content-Length"), body.toString()));
            var response = req.response();
            if (req.getHeader("X-Set-Cookie") != null) {
                for (String cookie : req.getHeader("X-Set-Cookie").split(" \\| ")) {
                    response.headers().add("Set-Cookie", cookie);
                }
            }
            if (req.path().equals("/form-post")) {
                response.putHeader("Content-Type", "text/html;charset=UTF-8").putHeader("Cache-Control", "no-store")
                        .end(FORM_POST_PAGE);
                return;
            }
            if (req.path().equals("/redirect")) {
                response.setStatusCode(302).putHeader("Location", req.getParam("to"));
            }
            response.putHeader("X-Cluster", cluster).end(cluster);
        });
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> redirect(Mode mode, String location) throws Exception {
        assertTrue(modes.compareAndSet(Mode.BLUE, mode, "test"));
        HttpResponse<String> response = send("GET", "/redirect?to=" + URLEncoder.encode(location, StandardCharsets.UTF_8), null);
        assertEquals(302, response.statusCode());
        return response;
    }

    private HttpResponse<String> token(String body) throws Exception {
        return send("POST", TOKEN, body, "Content-Type", FORM);
    }

    private void drain(Mode mode) {
        assertTrue(modes.compareAndSet(Mode.BLUE, mode, "test"));
    }

    @Test
    void addsNoMarkerWhileSleepingButStripsThoseOfRequests() throws Exception {
        modes.setCapture(CaptureState.SLEEPING, "test");
        var cookie = send("GET", "/", null, "X-Set-Cookie", "AUTH_SESSION_ID=abc.def; Path=/");
        assertEquals(List.of("AUTH_SESSION_ID=abc.def; Path=/"), cookie.headers().allValues("Set-Cookie"));
        assertEquals("https://app.example/cb?code=abc.def&state=s", redirect(Mode.BLUE, "https://app.example/cb?code=abc.def&state=s").headers().firstValue("Location").orElseThrow());

        send("GET", "/", null, "Cookie", "AUTH_SESSION_ID=abc.def~sy-green; other=1");
        assertEquals("AUTH_SESSION_ID=abc.def; other=1", seen.getLast().cookie());
        send("POST", TOKEN, "grant_type=authorization_code&code=abc.def~sy-green", "Content-Type", FORM);
        assertEquals("grant_type=authorization_code&code=abc.def", seen.getLast().body());
    }

    @Test
    void addsTheCookieMarkerOfTheRespondingUpstreamToEveryAuthSessionCookie() throws Exception {
        String cookies = String.join(" | ",
                "AUTH_SESSION_ID=abc.def; Version=1; Path=/realms/master/; Secure; HttpOnly; SameSite=None",
                "AUTH_SESSION_ID=\"quoted.value\"; Max-Age=60",
                "AUTH_SESSION_ID_LEGACY=abc; Path=/",
                "KC_RESTART=x~y; HttpOnly",
                "AUTH_SESSION_ID=; Max-Age=0",
                "AUTH_SESSION_ID=last");
        assertEquals(List.of("AUTH_SESSION_ID=abc.def~sy-blue; Version=1; Path=/realms/master/; Secure; HttpOnly; SameSite=None",
                "AUTH_SESSION_ID=\"quoted.value~sy-blue\"; Max-Age=60", "AUTH_SESSION_ID_LEGACY=abc; Path=/", "KC_RESTART=x~y; HttpOnly",
                "AUTH_SESSION_ID=; Max-Age=0", "AUTH_SESSION_ID=last~sy-blue"),
                send("GET", "/", null, "X-Set-Cookie", cookies).headers().allValues("Set-Cookie"));
        drain(Mode.DRAINING_TO_GREEN);
        assertEquals("AUTH_SESSION_ID=abc.def~sy-green; Version=1; Path=/realms/master/; Secure; HttpOnly; SameSite=None",
                send("GET", "/", null, "X-Set-Cookie", cookies).headers().allValues("Set-Cookie").get(0));
    }

    @Test
    void stripsKnownCookieMarkersInEveryModeAndLeavesUnknownOnesAndOtherCookies() throws Exception {
        for (Mode mode : Mode.values()) {
            reset();
            if (mode != Mode.BLUE) {
                drain(mode == Mode.GREEN ? Mode.DRAINING_TO_GREEN : mode);
                if (mode == Mode.GREEN) {
                    assertTrue(modes.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test"));
                }
            }
            send("GET", "/", null, "Cookie", "A=1; AUTH_SESSION_ID=abc.def~sy-blue; B=\"x~sy-green\"");
            send("GET", "/", null, "Cookie", "AUTH_SESSION_ID=\"abc~sy-green\"");
            send("GET", "/", null, "Cookie", "AUTH_SESSION_ID=abc~sy-other; AUTH_SESSION_ID_LEGACY=x~sy-blue");
            send("GET", "/", null, "Cookie", "AUTH_SESSION_ID=~sy-blue.route~sy-blue~sy-green");
            assertEquals(List.of("A=1; AUTH_SESSION_ID=abc.def; B=\"x~sy-green\"", "AUTH_SESSION_ID=\"abc\"",
                    "AUTH_SESSION_ID=abc~sy-other; AUTH_SESSION_ID_LEGACY=x~sy-blue", "AUTH_SESSION_ID=~sy-blue.route~sy-blue"),
                    seen.stream().map(Seen::cookie).toList(), mode.name());
        }
    }

    @Test
    void keepsRepeatedRequestHeadersAndStripsTheMarkerFromSeparateCookieHeaders() throws Exception {
        var done = new CompletableFuture<Integer>();
        vertxClient.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setURI("/"))
                .compose(request -> {
                    request.headers().add("Cookie", "A=1; B=2").add("Cookie", "AUTH_SESSION_ID=abc~sy-blue").add("Cookie", "C=3")
                            .add("X-Repeat", "one").add("X-Repeat", "two");
                    return request.send();
                }).onSuccess(response -> done.complete(response.statusCode())).onFailure(done::completeExceptionally);
        assertEquals(200, done.get(20, TimeUnit.SECONDS));
        assertEquals("A=1; B=2; AUTH_SESSION_ID=abc; C=3", seen.get(0).cookie().replace("|", "; "));
        assertEquals("one|two", seen.get(0).repeated());
    }

    @Test
    void marksTheCodeInTheLocationQueryOrFragment() throws Exception {
        assertEquals("https://app.example/cb?state=s%2F1&code=a.b-c_d~sy-blue&session_state=x",
                redirect(Mode.BLUE, "https://app.example/cb?state=s%2F1&code=a.b-c_d&session_state=x").headers().firstValue("Location").get());
        assertEquals("/cb#state=s&code=a.b~sy-green&iss=https%3A%2F%2Fkc",
                redirect(Mode.DRAINING_TO_GREEN, "/cb#state=s&code=a.b&iss=https%3A%2F%2Fkc").headers().firstValue("Location").get());
        reset();
        assertEquals("https://app.example/cb?%63ode=a%2Fb~sy-blue&x=1",
                redirect(Mode.BLUE, "https://app.example/cb?%63ode=a%2Fb&x=1").headers().firstValue("Location").get());
    }

    @Test
    void leavesHybridJarmFormPostAndUnrelatedResponsesUnchanged() throws Exception {
        for (String location : List.of("https://app.example/cb#code=a&id_token=t&state=s", "https://app.example/cb?code=a&id_token=t",
                "https://app.example/cb?code=a#id_token=t", "https://app.example/cb?response=eyJ.e.s", "https://app.example/cb#response=eyJ.e.s&code=a",
                "https://app.example/cb?session_code=a&error=access_denied", "https://app.example/cb?code=", "https://app.example/cb?state=s",
                "https://app.example/cb?code")) {
            reset();
            assertEquals(location, redirect(Mode.BLUE, location).headers().firstValue("Location").get(), location);
        }
        HttpResponse<String> formPost = send("GET", "/form-post", null);
        assertEquals(200, formPost.statusCode());
        assertEquals(FORM_POST_PAGE, formPost.body());
        assertEquals("text/html;charset=UTF-8", formPost.headers().firstValue("Content-Type").get());
        assertEquals("no-store", formPost.headers().firstValue("Cache-Control").get());
        assertNull(formPost.headers().firstValue("Location").orElse(null));
        assertEquals(String.valueOf(FORM_POST_PAGE.getBytes(StandardCharsets.UTF_8).length),
                formPost.headers().firstValue("Content-Length").get());
    }

    @Test
    void stripsTheCodeMarkerOfAnAuthorizationCodeRequestAndFixesTheContentLength() throws Exception {
        assertEquals("blue", token("grant_type=authorization_code&client_id=c&code=abc.def%7Eg~sy-blue&redirect_uri=https%3A%2F%2Fa%2Fcb").body());
        assertEquals("grant_type=authorization_code&client_id=c&code=abc.def%7Eg&redirect_uri=https%3A%2F%2Fa%2Fcb", seen.get(0).body());
        assertEquals(Integer.toString(seen.get(0).body().length()), seen.get(0).contentLength());
        seen.clear();
        token("code=x%2By~sy-green&grant_type=authorization_code");
        token("grant_type=authorization_code&code=abc%7Esy-blue");
        token("grant_type=authorization_code&code=abc~sy-other");
        token("grant_type=authorization_code&code=abc");
        token("grant_type=refresh_token&code=abc~sy-blue");
        send("POST", TOKEN + "x", "grant_type=authorization_code&code=abc~sy-blue", "Content-Type", FORM);
        send("POST", TOKEN, "grant_type=authorization_code&code=abc~sy-blue", "Content-Type", "application/json");
        assertEquals(List.of("code=x%2By&grant_type=authorization_code", "grant_type=authorization_code&code=abc",
                "grant_type=authorization_code&code=abc~sy-other",
                "grant_type=authorization_code&code=abc", "grant_type=refresh_token&code=abc~sy-blue",
                "grant_type=authorization_code&code=abc~sy-blue", "grant_type=authorization_code&code=abc~sy-blue"),
                seen.stream().map(Seen::body).toList());
    }

    @Test
    void stripsTheCodeMarkerOfATokenRequestWithAnAbsoluteFormTarget() throws Exception {
        drain(Mode.DRAINING_TO_GREEN);
        assertEquals(200, RawRequest.send(publicUrl.getPort(), "POST", "http://x" + TOKEN, FORM,
                "grant_type=authorization_code&code=abc~sy-blue"));
        assertEquals(List.of(new Seen("blue", TOKEN, "", "", "38", "grant_type=authorization_code&code=abc")), seen);
    }

    @Test
    void streamsATokenBodyOverTheLimitUnchangedAndRoutesByTheMode() throws Exception {
        String padding = "&padding=" + "x".repeat(64 * 1024);
        String body = "grant_type=authorization_code&code=abc~sy-blue" + padding;
        drain(Mode.DRAINING_TO_GREEN);
        assertEquals("green", token(body).body());
        assertEquals(body, seen.get(0).body());
        assertEquals("green", seen.get(0).cluster());
    }

    @Test
    void routesByMarkerWhileDrainingToGreen() throws Exception {
        drain(Mode.DRAINING_TO_GREEN);
        assertEquals("blue", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("blue", send("GET", "/realms/master/login-actions/restart?skip_logout=true", null, "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("blue", send("GET", "/realms/master/broker/idp/endpoint?state=s", null, "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("green", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-green").body());
        assertEquals("green", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-unknown").body());
        assertEquals("green", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a").body());
        assertEquals("green", send("POST", LOGIN_ACTIONS, "").body());
        // the cookie outlives the flow, so it doesn't pin requests that start a new flow or aren't part of one
        assertEquals("green", send("GET", "/realms/master/protocol/openid-connect/auth?client_id=c", null, "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("green", send("GET", "/realms/master/account/", null, "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("green", send("GET", "/realms/master/x/login-actions/authenticate", null, "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("blue", token("grant_type=authorization_code&code=abc~sy-blue").body());
        assertEquals("green", token("grant_type=authorization_code&code=abc~sy-green").body());
        assertEquals("green", token("grant_type=authorization_code&code=abc").body());
        assertEquals("blue", send("POST", TOKEN, "grant_type=authorization_code&code=abc~sy-blue", "Content-Type", FORM,
                "Cookie", "AUTH_SESSION_ID=a~sy-green").body());
        assertEquals("green", send("GET", "/?code=abc~sy-blue", null).body());
    }

    @Test
    void routesByMarkerWhileDrainingToBlue() throws Exception {
        drain(Mode.DRAINING_TO_GREEN);
        assertTrue(modes.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test"));
        assertTrue(modes.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE, "test"));
        assertEquals("green", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-green").body());
        assertEquals("blue", send("GET", "/realms/master/protocol/openid-connect/auth", null, "Cookie", "AUTH_SESSION_ID=a~sy-green").body());
        assertEquals("blue", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("blue", send("GET", "/", null).body());
        assertEquals("green", token("grant_type=authorization_code&code=abc~sy-green").body());
        assertEquals("blue", token("grant_type=authorization_code&code=abc~sy-blue").body());
        assertEquals("blue", token("grant_type=authorization_code&code=abc").body());
    }

    @Test
    void ignoresMarkersOutsideDraining() throws Exception {
        assertEquals("blue", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-green").body());
        assertEquals("blue", token("grant_type=authorization_code&code=abc~sy-green").body());
        assertTrue(modes.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test"));
        assertTrue(modes.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test"));
        assertEquals("green", send("POST", LOGIN_ACTIONS, "", "Cookie", "AUTH_SESSION_ID=a~sy-blue").body());
        assertEquals("green", token("grant_type=authorization_code&code=abc~sy-blue").body());
    }
}
