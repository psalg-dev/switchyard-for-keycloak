// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;

/**
 * The proxy container of the environment, reachable from the test JVM through mapped ports (D-10).
 */
public final class ProxyNode {

    /** The proxy's rules file in the tests' environments, empty at the proxy's start. */
    static final String RULES_FILE = "/home/build/data/switchyard-rules.yaml";
    public static final String EMPTY_RULES = "rules: []\n";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final GenericContainer<?> container;
    private final String secret;
    private final String publicUrl;
    private final String managementUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    ProxyNode(GenericContainer<?> container, String secret, String relativePath) {
        this.container = container;
        this.secret = secret;
        this.publicUrl = "http://" + container.getHost() + ":" + container.getMappedPort(8080) + relativePath;
        this.managementUrl = "http://" + container.getHost() + ":" + container.getMappedPort(9000);
    }

    /** The public listener as mapped to the test JVM, with Keycloak's relative path; it is also the {@code --hostname} of both clusters. */
    public String publicUrl() {
        return publicUrl;
    }

    /** The management interface as mapped to the test JVM. */
    public String managementUrl() {
        return managementUrl;
    }

    /** The body of {@code GET /q/switchyard/status}. */
    public JsonNode status() {
        HttpResponse<String> response = send(authorized("/q/switchyard/status").GET());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Status returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body());
    }

    /** Sets the desired capture state ({@code RECORDING} or {@code SLEEPING}) as an operator would; returns the capture status of both clusters. */
    public JsonNode capture(String state) {
        HttpResponse<String> response = send(authorized("/q/switchyard/capture")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}")));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Capture " + state + " returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body());
    }

    /** Sets the desired capture state and returns the response, also when the proxy refuses. */
    public HttpResponse<String> captureResponse(String state) {
        return send(authorized("/q/switchyard/capture")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}")));
    }

    /** Runs {@code POST /q/switchyard/preflight} and returns its result. */
    public JsonNode preflight() {
        HttpResponse<String> response = send(authorized("/q/switchyard/preflight").POST(HttpRequest.BodyPublishers.noBody()));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Preflight returned " + response.statusCode() + ": " + response.body());
        }
        return read(response.body());
    }

    /** Chooses the route of replication, {@code proxy} or {@code direct}, as an operator would, and returns the response, also when the proxy refuses. */
    public HttpResponse<String> requestRoute(String route) {
        return send(authorized("/q/switchyard/route")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"route\":\"" + route + "\"}")));
    }

    /** Chooses the route of replication; throws when the proxy refuses it. */
    public void route(String route) {
        HttpResponse<String> response = requestRoute(route);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Route " + route + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Requests {@code BLUE} or {@code GREEN} with the drain {@code 0s} and waits until the proxy is in that mode; throws when the proxy refuses it. */
    public void cutover(String mode) {
        cutover(mode, Duration.ZERO);
        awaitMode(mode);
    }

    /** Requests a mode with a drain time and returns once the proxy answers; throws when it refuses. */
    public void cutover(String mode, Duration drain) {
        HttpResponse<String> response = send(cutoverRequest("{\"mode\":\"" + mode + "\",\"drain\":\"" + drain.toMillis() + "ms\"}"));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Cutover to " + mode + " returned " + response.statusCode() + ": " + response.body());
        }
    }

    /** Requests a mode and returns the response, for a test of a refusal. */
    public HttpResponse<String> requestCutover(String mode) {
        return send(cutoverRequest("{\"mode\":\"" + mode + "\"}"));
    }

    private HttpRequest.Builder cutoverRequest(String body) {
        return authorized("/q/switchyard/cutover").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    /** Requests a forced cutover with the drain {@code 0s} and returns the response, which a test reads for a refusal. */
    public HttpResponse<String> requestForcedCutover(String mode) {
        return send(cutoverRequest("{\"mode\":\"" + mode + "\",\"drain\":\"0s\",\"force\":true}"));
    }

    /** Waits until the proxy is in {@code mode}. */
    public void awaitMode(String mode) {
        Await.until(Duration.ofSeconds(60), "the proxy in mode " + mode, () -> mode.equals(status().get("mode").asText()));
    }

    /** Requests {@code POST /q/switchyard/queue/purge} for a target cluster and returns the response. */
    public HttpResponse<String> purge(String target) {
        return send(authorized("/q/switchyard/queue/purge")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"target\":\"" + target + "\"}")));
    }

    /** Replaces the rules file in the container with {@code yaml} and reloads it through {@code POST /q/switchyard/rules/reload}; returns the answer. */
    public HttpResponse<String> replaceRules(String yaml) {
        container.copyFileToContainer(Transferable.of(yaml.getBytes(StandardCharsets.UTF_8), 0666), RULES_FILE);
        return send(authorized("/q/switchyard/rules/reload").POST(HttpRequest.BodyPublishers.noBody()));
    }

    /** Freezes the proxy with {@code docker pause}, so its ports accept connections but nothing answers. */
    public void pause() {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    public void unpause() {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }

    GenericContainer<?> container() {
        return container;
    }

    public String logs() {
        return container.getLogs();
    }

    private HttpRequest.Builder authorized(String path) {
        return HttpRequest.newBuilder(URI.create(managementUrl() + path))
                .header("Authorization", "Bearer " + secret)
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode read(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
