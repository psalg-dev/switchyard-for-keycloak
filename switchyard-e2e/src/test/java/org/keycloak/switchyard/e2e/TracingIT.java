// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.Jaeger.tag;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.Jaeger.Trace;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * A login while recording yields one trace from the Keycloak request through the proxy to the apply on the other cluster (D-82).
 */
class TracingIT {

    private static final List<String> HOPS = List.of("switchyard dispatch", "switchyard ingest", "switchyard deliver", "switchyard apply");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void loginIsTracedFromRequestToApply() {
        ProxyNode proxy = environment.proxy();
        assertEquals("BLUE", proxy.status().get("mode").asText());
        TestUser user = createUser(environment.blueNode());
        long startMicros = System.currentTimeMillis() * 1000;
        JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

        Trace trace = awaitTrace(startMicros);
        Map<String, JsonNode> hops = new HashMap<>();
        for (String hop : HOPS) {
            hops.put(hop, trace.single(hop));
        }

        JsonNode dispatch = hops.get("switchyard dispatch");
        assertEquals("keycloak-blue", trace.service(dispatch));
        JsonNode request = trace.parent(dispatch);
        assertNotNull(request, "the dispatch is a child of the Keycloak request's span");
        assertEquals("keycloak-blue", trace.service(request));
        assertTrue(trace.isAncestor(dispatch, hops.get("switchyard ingest")), "dispatch → ingest");
        assertTrue(trace.isAncestor(hops.get("switchyard ingest"), hops.get("switchyard deliver")), "ingest → deliver");
        assertTrue(trace.isAncestor(hops.get("switchyard deliver"), hops.get("switchyard apply")), "deliver → apply");
        assertEquals("switchyard-proxy", trace.service(hops.get("switchyard ingest")));
        assertEquals("switchyard-proxy", trace.service(hops.get("switchyard deliver")));
        assertEquals("keycloak-green", trace.service(hops.get("switchyard apply")));

        String batchId = tag(dispatch, "switchyard.batch.id");
        assertNotNull(batchId);
        for (JsonNode span : hops.values()) {
            String name = span.get("operationName").asText();
            assertEquals(batchId, tag(span, "switchyard.batch.id"), name);
            assertEquals(SwitchyardEnvironment.REALM, tag(span, "switchyard.realm"), name);
            assertEquals("BLUE", tag(span, "switchyard.source"), name);
            assertEquals("GREEN", tag(span, "switchyard.target"), name);
            assertNotNull(tag(span, "switchyard.source_version"), name);
            assertTrue(tag(span, "switchyard.items").contains("SESSION_SYNC=1"), name + ": " + tag(span, "switchyard.items"));
            assertEquals("true", tag(span, "switchyard.guarded"), name);
        }
        assertEquals("sent", tag(dispatch, "switchyard.outcome"));
        // The ingestion delivers right away and reports the delivery's outcome unless the delivery takes longer than its wait.
        assertTrue(List.of("applied", "queued").contains(tag(hops.get("switchyard ingest"), "switchyard.outcome")));
        assertEquals("applied", tag(hops.get("switchyard deliver"), "switchyard.outcome"));
        assertEquals("applied", tag(hops.get("switchyard apply"), "switchyard.outcome"));
        String seqId = tag(hops.get("switchyard ingest"), "switchyard.seq_id");
        assertNotNull(seqId);
        assertEquals(seqId, tag(hops.get("switchyard deliver"), "switchyard.seq_id"));

        // R-TRC-4: no user or session ID in any of switchyard's attributes.
        for (JsonNode span : trace.spans()) {
            if (!span.get("operationName").asText().startsWith("switchyard ")) {
                continue;
            }
            for (JsonNode tag : span.get("tags")) {
                String value = tag.get("value").asText();
                assertFalse(value.contains(user.id()) || value.contains(sid), span.get("operationName").asText() + " " + tag);
            }
        }
    }

    /**
     * Waits until Jaeger has the login's trace with all its hops and the spans between them, as the services export in batches:
     * a hop can arrive before a span that links it to the hop before, such as {@code GREEN}'s request span between deliver and apply.
     */
    private Trace awaitTrace(long startMicros) {
        Jaeger jaeger = new Jaeger(environment);
        AtomicReference<Trace> found = new AtomicReference<>();
        Await.until(TIMEOUT, "the login's trace in Jaeger", () -> {
            for (Trace candidate : jaeger.traces("keycloak-blue", "switchyard dispatch", startMicros)) {
                Trace trace = jaeger.trace(candidate.id());
                JsonNode dispatch = trace.first("switchyard dispatch");
                if (dispatch != null && tag(dispatch, "switchyard.items").contains("SESSION_SYNC")
                        && HOPS.stream().allMatch(hop -> trace.first(hop) != null) && trace.parent(dispatch) != null
                        && IntStream.range(1, HOPS.size()).allMatch(i -> trace.isAncestor(trace.first(HOPS.get(i - 1)), trace.first(HOPS.get(i))))) {
                    found.set(trace);
                    return true;
                }
            }
            return false;
        });
        return found.get();
    }
}
