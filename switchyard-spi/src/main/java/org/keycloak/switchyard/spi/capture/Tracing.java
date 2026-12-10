// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.net.http.HttpRequest;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import org.keycloak.models.KeycloakSession;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.tracing.TracingProvider;

/**
 * The spans of the dispatch and the apply of a batch, recorded with Keycloak's tracer (R-TRC-1, R-TRC-3, D-76).
 * <p>
 * The attributes name the batch, never a user, session, single-use key or credential (R-TRC-4); with Keycloak's tracing
 * disabled, the spans are invalid, so nothing is recorded and no {@code traceparent} is sent (R-TRC-6).
 */
public final class Tracing {

    static final String TRACER = "org.keycloak.switchyard";
    public static final String DISPATCH_SPAN = "switchyard dispatch";
    public static final String APPLY_SPAN = "switchyard apply";
    public static final String RELAY_SPAN = "switchyard relay";
    /** The most traces of outbox entries a relay span links to (R-TRC-9). */
    static final int MAX_LINKS = 10;

    static final AttributeKey<String> BATCH_ID = AttributeKey.stringKey("switchyard.batch.id");
    static final AttributeKey<String> REALM = AttributeKey.stringKey("switchyard.realm");
    static final AttributeKey<String> SOURCE = AttributeKey.stringKey("switchyard.source");
    static final AttributeKey<String> TARGET = AttributeKey.stringKey("switchyard.target");
    static final AttributeKey<String> SOURCE_VERSION = AttributeKey.stringKey("switchyard.source_version");
    static final AttributeKey<String> ITEMS = AttributeKey.stringKey("switchyard.items");
    static final AttributeKey<Boolean> GUARDED = AttributeKey.booleanKey("switchyard.guarded");
    static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("switchyard.outcome");

    private Tracing() {
    }

    /** Starts the dispatch span as a child of the current span, for example the span of the request that committed the change. */
    static Span startDispatch(KeycloakSession session) {
        return tracer(session).spanBuilder(DISPATCH_SPAN).setSpanKind(SpanKind.CLIENT).setParent(Context.current()).startSpan();
    }

    /**
     * Starts the span of a batch of the outbox relay, which starts a trace of its own, and links it to the traces of the requests that wrote
     * the entries, as their W3C trace contexts give them, the first {@link #MAX_LINKS} distinct ones (R-TRC-9).
     */
    static Span startRelay(KeycloakSession session, Collection<String> traceparents) {
        SpanBuilder builder = tracer(session).spanBuilder(RELAY_SPAN).setSpanKind(SpanKind.CLIENT).setNoParent();
        traceparents.stream().map(Tracing::spanContext).filter(SpanContext::isValid).distinct().limit(MAX_LINKS).forEach(builder::addLink);
        return builder.startSpan();
    }

    /** The span context of a W3C {@code traceparent}, invalid when it is missing or malformed. */
    static SpanContext spanContext(String traceparent) {
        if (traceparent == null) {
            return SpanContext.getInvalid();
        }
        Context context = W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, TRACEPARENT);
        return Span.fromContext(context).getSpanContext();
    }

    private static final TextMapGetter<String> TRACEPARENT = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String carrier) {
            return List.of("traceparent");
        }

        @Override
        public String get(String carrier, String key) {
            return "traceparent".equals(key) ? carrier : null;
        }
    };

    /** Starts the apply span as a child of the span that Keycloak's HTTP server continued from the delivery. */
    public static Span startApply(KeycloakSession session) {
        return tracer(session).spanBuilder(APPLY_SPAN).setSpanKind(SpanKind.INTERNAL).setParent(Context.current()).startSpan();
    }

    // The provider can be missing when the session is closing; the span is then a no-op.
    private static Tracer tracer(KeycloakSession session) {
        try {
            TracingProvider provider = session == null ? null : session.getProvider(TracingProvider.class);
            if (provider != null) {
                return provider.getTracer(TRACER);
            }
        } catch (RuntimeException e) {
            // fall through
        }
        return OpenTelemetry.noop().getTracer(TRACER);
    }

    /** Sets the attributes that describe a batch; the target of a dispatch is the source's peer. */
    public static void describe(Span span, UUID batchId, String realm, ClusterName source, ClusterName target, String sourceVersion,
            List<SwitchyardItem> items, boolean guarded) {
        if (!span.isRecording()) {
            return;
        }
        if (batchId != null) {
            span.setAttribute(BATCH_ID, batchId.toString());
        }
        if (realm != null) {
            span.setAttribute(REALM, realm);
        }
        if (source != null) {
            span.setAttribute(SOURCE, source.name());
        }
        if (target != null) {
            span.setAttribute(TARGET, target.name());
        }
        if (sourceVersion != null) {
            span.setAttribute(SOURCE_VERSION, sourceVersion);
        }
        span.setAttribute(ITEMS, BatchSummary.itemCounts(items));
        span.setAttribute(GUARDED, guarded);
    }

    public static void outcome(Span span, String outcome) {
        span.setAttribute(OUTCOME, outcome);
    }

    /** The W3C {@code traceparent} of the current span, or {@code null} when tracing is off (R-TRC-9). */
    static String traceparent() {
        Map<String, String> carrier = new HashMap<>();
        W3CTraceContextPropagator.getInstance().inject(Context.current(), carrier, Map::put);
        return carrier.get("traceparent");
    }

    /** Adds the W3C {@code traceparent} of the current span; the propagator writes nothing for an invalid span context. */
    static void inject(HttpRequest.Builder request) {
        W3CTraceContextPropagator.getInstance().inject(Context.current(), request, HttpRequest.Builder::header);
    }
}
