// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * One running Keycloak cluster of the environment, reachable from the test JVM through mapped ports.
 */
public final class KeycloakNode {

    private final String name;
    private final GenericContainer<?> container;
    private final AdminClient admin;
    private final String relativePath;

    KeycloakNode(String name, GenericContainer<?> container, String adminClientSecret) {
        this(name, container, adminClientSecret, "");
    }

    KeycloakNode(String name, GenericContainer<?> container, String adminClientSecret, String relativePath) {
        this.name = name;
        this.container = container;
        this.relativePath = relativePath;
        this.admin = new AdminClient(baseUrl(), adminClientSecret);
    }

    public String name() {
        return name;
    }

    /** The node's HTTP listener as mapped to the test JVM, with Keycloak's relative path. */
    public String baseUrl() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8080) + relativePath;
    }

    /** The node's management interface as mapped to the test JVM. */
    public String managementUrl() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(9000);
    }

    public AdminClient admin() {
        return admin;
    }

    /**
     * Shifts the node's Keycloak clock by the given seconds; tests reset it to 0 when done (D-11).
     */
    public void setTimeOffset(int seconds) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/realms/master/testing-timeoffset"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .PUT(HttpRequest.BodyPublishers.ofString("{\"offset\":" + seconds + "}"))
                .build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Setting the time offset on " + name + " returned " + response.statusCode());
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public String logs() {
        return container.getLogs();
    }

    /** Freezes the node with {@code docker pause}, so the proxy's readiness checks and deliveries to it time out. */
    public void pause() {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    /** Unfreezes the node if it is paused, so a test's cleanup can call it again. */
    public void unpause() {
        if (Boolean.TRUE.equals(DockerClientFactory.instance().client().inspectContainerCmd(container.getContainerId()).exec().getState().getPaused())) {
            DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
        }
    }

    GenericContainer<?> container() {
        return container;
    }
}
