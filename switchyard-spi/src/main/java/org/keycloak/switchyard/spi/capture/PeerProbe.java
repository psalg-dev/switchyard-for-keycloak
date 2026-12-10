// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/** Checks the other cluster through its authenticated capture report (R-SPI-92, D-305). */
final class PeerProbe {

    static final String CAPTURE_PATH = "/realms/master/switchyard/capture";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final URI url;
    private final ClusterName peer;
    private final String secret;
    private final LongSupplier clock;
    private final HttpClient http;

    PeerProbe(SwitchyardConfig config) {
        this(config.peerUrl(), other(config.cluster()), config.secret(), System::currentTimeMillis);
    }

    PeerProbe(URI peerUrl, ClusterName peer, String secret, LongSupplier clock) {
        this.url = peerUrl == null ? null : URI.create(peerUrl.toString().replaceAll("/+$", "") + CAPTURE_PATH);
        this.peer = peer;
        this.secret = secret;
        this.clock = clock;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
    }

    Result probe() {
        if (url == null) {
            return new Result(false, clock.getAsLong());
        }
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + secret)
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            boolean reachable = response.statusCode() == 200
                    && MAPPER.readValue(response.body(), CaptureReport.class).cluster() == peer;
            return new Result(reachable, clock.getAsLong());
        } catch (IOException e) {
            return new Result(false, clock.getAsLong());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, clock.getAsLong());
        }
    }

    private static ClusterName other(ClusterName cluster) {
        return cluster == ClusterName.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
    }

    record Result(boolean reachable, long checkedAt) {
    }
}
