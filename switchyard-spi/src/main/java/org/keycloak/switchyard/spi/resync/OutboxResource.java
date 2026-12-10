// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.resync;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.keycloak.common.util.Time;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.switchyard.common.OutboxEntryView;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.Outbox;
import org.keycloak.switchyard.spi.outbox.OutboxEntry;

/**
 * {@code /admin/realms/{realm}/switchyard/outbox}: lists, requeues and removes the outbox entries of the node's cluster in the realm, for an
 * administrator with the role of the resync endpoint; no call creates an entry (R-APL-33).
 */
public final class OutboxResource {

    static final int DEFAULT_MAX = 100;
    static final int MAX = 1000;

    private static final Logger LOG = Logger.getLogger(OutboxResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeycloakSession session;
    private final RealmModel realm;
    private final AdminPermissionEvaluator auth;
    private final Optional<Outbox> outbox;
    private final SwitchyardMetrics metrics;

    OutboxResource(KeycloakSession session, RealmModel realm, AdminPermissionEvaluator auth, Optional<Outbox> outbox, SwitchyardMetrics metrics) {
        this.session = session;
        this.realm = realm;
        this.auth = auth;
        this.outbox = outbox;
        this.metrics = metrics;
    }

    /** An answer before JAX-RS turns it into a response. */
    record Answer(int status, Map<String, Object> body) {
    }

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Response list(@QueryParam("max") Integer max) {
        return response(listed(max));
    }

    @POST
    @Path("requeue")
    @Produces(MediaType.APPLICATION_JSON)
    public Response requeue(@QueryParam("id") List<String> ids, @QueryParam("all") boolean all) {
        return response(requeued(ids, all));
    }

    @DELETE
    @Produces(MediaType.APPLICATION_JSON)
    public Response remove(@QueryParam("id") List<String> ids, @QueryParam("all") boolean all) {
        return response(removed(ids, all));
    }

    /** The realm's entries, oldest first, by status, without their payloads. */
    Answer listed(Integer max) {
        auth.users().requireManage();
        Answer refusal = unavailable();
        if (refusal != null) {
            return refusal;
        }
        if (max != null && (max < 1 || max > MAX)) {
            return error(400, "invalid_request", "max must be between 1 and " + MAX);
        }
        int limit = max == null ? DEFAULT_MAX : max;
        List<OutboxEntry> entries = outbox.get().list(session, realm.getId(), limit);
        List<OutboxEntryView> pending = new ArrayList<>();
        List<OutboxEntryView> deadLetters = new ArrayList<>();
        for (OutboxEntry entry : entries) {
            (entry.status() == OutboxEntryView.Status.DEAD_LETTER ? deadLetters : pending).add(entry.view());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pending", pending);
        body.put("deadLetters", deadLetters);
        body.put("truncated", entries.size() >= limit);
        return new Answer(200, body);
    }

    /** Makes the named entries, or every dead letter, pending again with their time restarted. */
    Answer requeued(List<String> ids, boolean all) {
        auth.users().requireManage();
        Answer refusal = selection(ids, all);
        if (refusal != null) {
            return refusal;
        }
        int count = outbox.get().requeue(session, realm.getId(), all ? null : List.copyOf(ids), Instant.ofEpochMilli(Time.currentTimeMillis()));
        LOG.infof("An administrator requeued %d outbox entries of realm %s", count, realm.getName());
        return new Answer(200, Map.of("requeued", count));
    }

    /** Removes the named entries, or every dead letter. */
    Answer removed(List<String> ids, boolean all) {
        auth.users().requireManage();
        Answer refusal = selection(ids, all);
        if (refusal != null) {
            return refusal;
        }
        int count = outbox.get().remove(session, realm.getId(), all ? null : List.copyOf(ids));
        metrics.outboxRemoved(count);
        LOG.infof("An administrator removed %d outbox entries of realm %s", count, realm.getName());
        return new Answer(200, Map.of("removed", count));
    }

    private Answer selection(List<String> ids, boolean all) {
        Answer refusal = unavailable();
        if (refusal != null) {
            return refusal;
        }
        boolean named = ids != null && !ids.isEmpty();
        if (named == all) {
            return error(400, "invalid_request", "name the entries with id, or take every dead letter with all=true, not both");
        }
        return null;
    }

    private Answer unavailable() {
        if (outbox.isEmpty()) {
            return error(503, "not_configured", "switchyard is not configured on this node");
        }
        if (!outbox.get().durable()) {
            return error(409, "no_outbox", "this Keycloak version has no outbox table; the extension logs what it cannot send instead");
        }
        return null;
    }

    private static Answer error(int status, String error, String reason) {
        return new Answer(status, Map.of("error", error, "reason", reason));
    }

    private static Response response(Answer answer) {
        try {
            return Response.status(answer.status()).type(MediaType.APPLICATION_JSON).entity(MAPPER.writeValueAsString(answer.body())).build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
