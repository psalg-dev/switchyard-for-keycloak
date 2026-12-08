// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.httpproxy.Body;
import io.vertx.httpproxy.ProxyContext;
import io.vertx.httpproxy.ProxyRequest;
import io.vertx.httpproxy.ProxyResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.proxy.common.BearerCaller;
import org.keycloak.switchyard.proxy.common.KeycloakPath;
import org.keycloak.switchyard.proxy.common.KeycloakRoot;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.RequestTarget;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Classifies the writes of the public listener as open, frozen or unknown and refuses the frozen and unknown ones while Switchyard records
 * (R-PRX-53, R-PRX-56 to R-PRX-60, D-193, D-195, D-197, D-198, D-204); it runs before the cutover's admission and the hold.
 */
@ApplicationScoped
public class WriteGate {

    private static final int DEFAULT_STATUS = 409;
    private static final int KEY_LIMIT = 200;
    private static final Logger LOG = Logger.getLogger(WriteGate.class);
    private static final String PENDING_KEY = "switchyard.unknown-write";
    private static final int LOGGED_KEY_CHARS = 200;

    @Inject
    SwitchyardConfig config;

    @Inject
    StateStore modes;

    @Inject
    WriteStats stats;

    @Inject
    FreezeMetrics metrics;

    @Inject
    OperatorRules operatorRules;

    @Inject
    KeycloakRoot root;

    private final RateLimitedLog refusals = new RateLimitedLog(LOG);
    private final RateLimitedLog sleepingWrites = new RateLimitedLog(LOG);
    /** Replaced in a rule's own body with the reference (R-CFG-12). */
    static final String REFERENCE_PLACEHOLDER = "{reference}";

    private final SecretKeySpec referenceKey = newReferenceKey();

    /** Fails the start when the refusal message is blank (R-CFG-14). */
    void validate(@Observes StartupEvent event) {
        validateMessage(config.freeze().message());
    }

    static void validateMessage(String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalStateException("switchyard.freeze.message must not be blank; the proxy refuses to start without a message for refused writes");
        }
    }

    private static SecretKeySpec newReferenceKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return new SecretKeySpec(key, "HmacSHA256");
    }

    /** The first 32 bits of an HMAC-SHA256 of the input under a key drawn once per start, as 8 lowercase hex digits (R-LOG-8). */
    String reference(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(referenceKey);
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)), 0, 4);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An unknown write forwarded while Switchyard sleeps, counted and warned about once the response's status is known. */
    private record Pending(String key, String caller) {
    }

    /** Makes the next line of every key log at once, as a valid reload of the rules does (R-CFG-13). */
    public void resetLogs() {
        refusals.reset();
        sleepingWrites.reset();
    }

    /** How a write is classified; {@code rule} is the frozen rule, {@code key} the unknown write's key. */
    record Classification(Kind kind, WriteRules.Rule rule, String key) {
        enum Kind { OPEN, FROZEN, UNKNOWN }

        static final Classification OPEN = new Classification(Kind.OPEN, null, null);
    }

    /** What the proxy answers instead of forwarding. */
    public record Refusal(int status, StatusCode code, String message, String errorStyle, String mediaType, String body) {
    }

    /**
     * Completes with the refusal of a write that is frozen or unknown while Switchyard records, otherwise with {@code null}, and then the request is forwarded.
     * The capture state is read once (D-193).
     */
    public Future<Refusal> check(ProxyContext context) {
        ProxyRequest request = context.request();
        String method = request.getMethod().name();
        if (!WriteRules.WRITE_METHODS.contains(method)) {
            return Future.succeededFuture();
        }
        List<List<String>> forms;
        try {
            forms = root.forms(RequestTarget.path(request));
        } catch (KeycloakPath.MalformedPathException e) {
            return Future.succeededFuture();
        }
        forms = forms.stream().filter(WriteGate::underWritePrefix).toList();
        if (forms.isEmpty()) {
            return Future.succeededFuture();
        }
        StateStore.State state = modes.current();
        // without a state file, the freeze holds until the first round of reports has told whether a cluster records (R-PRX-100)
        boolean recording = state.capture() == CaptureState.RECORDING || !state.captureDecided();
        WriteRules.Rule frozen = null;
        WriteRules.Rule membersCandidate = null;
        String unknown = null;
        for (List<String> form : forms) {
            Optional<WriteRules.Rule> match = match(method, form);
            if (match.isEmpty()) {
                unknown = unknown == null ? key(method, form) : unknown;
            } else if (match.get().category() == WriteRules.Category.FROZEN) {
                if (isScimGroupPatch(method, form, match.get())) {
                    membersCandidate = membersCandidate == null ? match.get() : membersCandidate;
                } else {
                    frozen = frozen == null ? match.get() : frozen;
                }
            }
        }
        if (frozen != null || membersCandidate == null) {
            return Future.succeededFuture(decide(context, recording, classification(frozen, unknown)));
        }
        if (!recording) {
            return Future.succeededFuture(decide(context, false, classification(membersCandidate, unknown)));
        }
        WriteRules.Rule candidate = membersCandidate;
        String unknownKey = unknown;
        return readMembersPatch(request).map(membersOnly -> decide(context, true,
                classification(membersOnly ? null : candidate, unknownKey)));
    }

    /** Answers the refusal from the interceptor without sending upstream and keeps the connection open (D-204). */
    public ProxyResponse respond(ProxyContext context, Refusal refusal) {
        ProxyRequest request = context.request();
        String origin = request.headers().get("Origin");
        ProxyResponse response = request.release().response().setStatusCode(refusal.status());
        if (refusal.mediaType() != null) {
            response.putHeader("Content-Type", refusal.mediaType()).setBody(Body.body(Buffer.buffer(refusal.body(), "UTF-8")));
        } else {
            response.putHeader("Content-Type", "application/json").setBody(Body.body(Buffer.buffer(json(refusal).encode(), "UTF-8")));
        }
        response.putHeader("Cache-Control", "no-store");
        if (origin != null) {
            try {
                response.putHeader("Access-Control-Allow-Origin", origin).putHeader("Vary", "Origin");
            } catch (IllegalArgumentException e) {
                // an origin that is no header value cannot be echoed
            }
        }
        return response;
    }

    private static JsonObject json(Refusal refusal) {
        if ("oauth".equals(refusal.errorStyle())) {
            return new JsonObject().put("error", "temporarily_unavailable").put("error_description", refusal.message());
        }
        return new JsonObject().put("errorMessage", refusal.message());
    }

    /**
     * Counts and warns about an unknown write that was forwarded while Switchyard sleeps, once the cluster answered with a status other than
     * {@code 404} and {@code 405}, so a path that matches no endpoint does not warn (R-PRX-57, R-LOG-4).
     */
    public void responded(ProxyContext context, int status) {
        Pending pending = context.get(PENDING_KEY, Pending.class);
        if (pending == null || status == 404 || status == 405) {
            return;
        }
        metrics.writeUnknown(stats.unknown(pending.key()));
        sleepingWrites.warnCounted(pending.key(), count -> "Forwarded an unknown write " + LogValues.quote(pending.key(), LOGGED_KEY_CHARS)
                + " while Switchyard sleeps: " + count + " since the last line" + pending.caller()
                + "; add a rule for it to the rules file before waking Switchyard");
    }

    private Refusal decide(ProxyContext context, boolean recording, Classification classification) {
        if (classification.kind() == Classification.Kind.OPEN) {
            return null;
        }
        ProxyRequest request = context.request();
        String method = request.getMethod().name();
        String caller = BearerCaller.of(request.headers().get("Authorization")).map(c -> ", " + c).orElse("");
        if (!recording) {
            if (classification.kind() == Classification.Kind.UNKNOWN) {
                context.set(PENDING_KEY, new Pending(classification.key(), caller));
            }
            return null;
        }
        String path = RequestTarget.path(request);
        if (classification.kind() == Classification.Kind.UNKNOWN) {
            String reference = reference("unknown:" + classification.key());
            metrics.writeRefused(stats.unknown(classification.key()));
            stats.refused(StatusCode.UNKNOWN_WRITE);
            refusals.warnCounted("unknown:" + classification.key(), count -> "Refused an unknown write " + LogValues.quote(classification.key(), LOGGED_KEY_CHARS)
                    + ": " + count + " refused since the last line, reference " + reference + caller);
            debug(reference, method, path, caller);
            return new Refusal(DEFAULT_STATUS, StatusCode.UNKNOWN_WRITE, withReference(config.freeze().message(), reference), null, null, null);
        }
        WriteRules.Rule rule = classification.rule();
        WriteRules.Response own = rule.response();
        StatusCode code = rule.code() == null ? StatusCode.STRUCTURAL_FREEZE : StatusCode.valueOf(rule.code());
        String reference = reference("rule:" + rule.name());
        stats.refused(code);
        metrics.writeRefused(rule.name());
        refusals.infoCounted("rule:" + rule.name(), count -> "Refused a write with " + code + " by the rule " + LogValues.quote(rule.name(), LOGGED_KEY_CHARS)
                + ": " + count + " refused since the last line, reference " + reference + caller);
        debug(reference, method, path, caller);
        int status = own.status() != null ? own.status() : DEFAULT_STATUS;
        String message = own.message() != null ? own.message() : config.freeze().message();
        return new Refusal(status, code, withReference(message, reference), rule.errorStyle(), own.mediaType(),
                own.body() == null ? null : own.body().replace(REFERENCE_PLACEHOLDER, reference));
    }

    private static String withReference(String message, String reference) {
        return message + " (reference " + reference + ")";
    }

    /** One line per refusal, not throttled, so an operator can find the refusal a user quotes by its reference (R-LOG-8). */
    private static void debug(String reference, String method, String path, String caller) {
        if (LOG.isDebugEnabled()) {
            LOG.debugf("Refused %s %s, reference %s%s", method, LogValues.quote(path, LOGGED_KEY_CHARS), reference, caller);
        }
    }

    private static Classification classification(WriteRules.Rule frozen, String unknown) {
        if (frozen != null) {
            return new Classification(Classification.Kind.FROZEN, frozen, null);
        }
        return unknown != null ? new Classification(Classification.Kind.UNKNOWN, null, unknown) : Classification.OPEN;
    }

    private Optional<WriteRules.Rule> match(String method, List<String> form) {
        Optional<WriteRules.Rule> operator = operatorRules.rules().flatMap(rules -> rules.match(method, form));
        return operator.isPresent() ? operator : WriteRules.builtin().match(method, form);
    }

    private static boolean underWritePrefix(List<String> form) {
        return form.size() >= 2 && form.get(0).equals("admin") || form.size() >= 3 && form.get(0).equals("realms");
    }

    /** The built-in frozen rule of SCIM's groups, which a members-only {@code PATCH} of one group leaves open (R-PRX-55, D-198). */
    private static boolean isScimGroupPatch(String method, List<String> form, WriteRules.Rule rule) {
        return method.equals("PATCH") && rule.code() != null && form.size() == 6 && form.get(0).equals("realms")
                && form.get(2).equals("scim") && form.get(3).equals("v2") && form.get(4).equals("Groups");
    }

    /** The unknown write's key: the method and the path up to and including the provider segment (R-PRX-57). */
    static String key(String method, List<String> form) {
        boolean admin = form.get(0).equals("admin");
        boolean inRealm = admin ? form.size() >= 3 && form.get(1).equals("realms") : true;
        int provider = admin ? (inRealm ? 3 : 1) : 2;
        int realm = admin ? 2 : 1;
        var path = new StringBuilder();
        for (int i = 0; i <= Math.min(provider, form.size() - 1); i++) {
            path.append('/').append(inRealm && i == realm ? "{realm}" : form.get(i));
        }
        if (form.size() > provider + 1) {
            path.append("/…");
        }
        String text = method + " " + path;
        return text.length() <= KEY_LIMIT ? text : text.substring(0, KEY_LIMIT) + "…";
    }

    /** Reads the body up to {@link ScimMembersPatch#MAX_BODY_BYTES} and sets it back, so it still reaches the upstream whole (D-198, D-204). */
    private static Future<Boolean> readMembersPatch(ProxyRequest request) {
        Body body = request.getBody();
        if (body == null) {
            return Future.succeededFuture(false);
        }
        Buffer buffer = Buffer.buffer();
        Promise<Boolean> done = Promise.promise();
        var stream = body.stream();
        stream.handler(chunk -> {
            buffer.appendBuffer(chunk);
            if (buffer.length() > ScimMembersPatch.MAX_BODY_BYTES) {
                stream.handler(null);
                done.tryComplete(false);
            }
        }).endHandler(v -> done.tryComplete(true)).exceptionHandler(done::tryFail).resume();
        return done.future().map(fits -> {
            if (!fits) {
                return false;
            }
            request.setBody(Body.body(buffer));
            return ScimMembersPatch.isMembersOnly(buffer.getBytes(), request.headers().get("Content-Encoding"));
        });
    }
}
