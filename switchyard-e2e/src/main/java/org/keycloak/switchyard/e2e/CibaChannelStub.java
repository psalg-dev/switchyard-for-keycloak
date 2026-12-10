// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Keycloak's CIBA HTTP authentication channel for the tests (T-192): it accepts each authentication request with {@code 201} and keeps the bearer token
 * that Keycloak sends with it per {@code login_hint}; {@code GET /token?login_hint=…} returns the latest one, with which a test approves the request at
 * Keycloak's callback endpoint.
 * <p>
 * It runs with {@code java -cp} in a container of the Keycloak image, so it uses only the JDK.
 */
public final class CibaChannelStub {

    static final int PORT = 8080;
    private static final Pattern LOGIN_HINT = Pattern.compile("\"login_hint\"\\s*:\\s*\"([^\"]*)\"");
    private static final Map<String, String> TOKENS = new ConcurrentHashMap<>();

    private CibaChannelStub() {
    }

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", CibaChannelStub::handle);
        server.createContext("/health/ready", CibaChannelStub::readiness);
        server.start();
    }

    private static void readiness(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(200, -1);
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if ("POST".equals(exchange.getRequestMethod())) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Matcher hint = LOGIN_HINT.matcher(body);
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (!hint.find() || authorization == null || !authorization.startsWith("Bearer ")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                TOKENS.put(hint.group(1), authorization.substring("Bearer ".length()));
                exchange.sendResponseHeaders(201, -1);
                return;
            }
            String query = exchange.getRequestURI().getRawQuery();
            String token = query == null || !query.startsWith("login_hint=") ? null
                    : TOKENS.get(URLDecoder.decode(query.substring("login_hint=".length()), StandardCharsets.UTF_8));
            if (token == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }
}
