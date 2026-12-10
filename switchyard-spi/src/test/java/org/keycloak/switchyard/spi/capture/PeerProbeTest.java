// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

class PeerProbeTest {

    private static final String SECRET = "a-shared-secret-of-at-least-32-bytes";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private int status = 200;
    private String body;
    private String method;
    private String path;
    private String authorization;

    @BeforeEach
    void start() throws IOException {
        body = report(ClusterName.GREEN);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            method = exchange.getRequestMethod();
            path = exchange.getRequestURI().getPath();
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void authenticatesAndRequiresTheOtherClustersCaptureReport() {
        PeerProbe probe = probe(uri(), ClusterName.GREEN, () -> 123L);

        PeerProbe.Result result = probe.probe();

        assertTrue(result.reachable());
        assertEquals(123L, result.checkedAt());
        assertEquals("GET", method);
        assertEquals(PeerProbe.CAPTURE_PATH, path);
        assertEquals("Bearer " + SECRET, authorization);
    }

    @Test
    void nonSuccessAndWrongClusterReportsAreUnreachable() throws Exception {
        PeerProbe probe = probe(uri(), ClusterName.GREEN, () -> 456L);

        status = 503;
        PeerProbe.Result unavailable = probe.probe();
        assertFalse(unavailable.reachable());
        assertEquals(456L, unavailable.checkedAt());

        status = 200;
        body = report(ClusterName.BLUE);
        assertFalse(probe.probe().reachable());
    }

    @Test
    void absentPeerUrlReportsAnUnreachablePeerWithoutAnHttpCall() {
        PeerProbe probe = probe(null, ClusterName.GREEN, () -> 789L);

        PeerProbe.Result result = probe.probe();

        assertFalse(result.reachable());
        assertEquals(789L, result.checkedAt());
        assertNull(method);
    }

    @Test
    void invalidCaptureReportIsUnreachable() {
        body = "not-json";

        assertFalse(probe(uri(), ClusterName.GREEN, () -> 987L).probe().reachable());
    }

    private PeerProbe probe(URI peerUrl, ClusterName peer, LongSupplier clock) {
        return new PeerProbe(peerUrl, peer, SECRET, clock);
    }

    private URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static String report(ClusterName cluster) throws IOException {
        return MAPPER.writeValueAsString(new CaptureReport(cluster, new CaptureRecord(CaptureState.RECORDING, 1L), true, 0L, 1000L));
    }
}
