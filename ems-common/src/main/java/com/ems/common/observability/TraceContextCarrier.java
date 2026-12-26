package com.ems.common.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Carries a W3C trace context across a gap that is neither an HTTP call nor a message: a row
 * in the outbox, which may be published seconds or hours after the request that wrote it, and
 * by another thread or another instance.
 *
 * <p>{@link #current()} captures the {@code traceparent} of the active span when the row is
 * written; {@link #continueFrom} opens a span under that same parent when the row is finally
 * published. The broker send inside it is then a child of the original request, and the
 * consumer's span a child of that, so one trace runs from the HTTP call through every delayed
 * or retried publish to each consumer.
 *
 * <p>Only {@code traceparent} is kept: version, trace id, parent span id and flags, 55 fixed
 * characters. {@code tracestate} and baggage are free-form and are not persisted. A value that
 * is not a well-formed traceparent is ignored rather than trusted, and with no tracer (tests,
 * or tracing turned off) both methods quietly do nothing — telemetry never stops a write or a
 * publish.
 */
public final class TraceContextCarrier {

    /** W3C trace-context version 00: {@code 00-<32 hex trace id>-<16 hex span id>-<2 hex flags>}. */
    static final Pattern TRACEPARENT = Pattern.compile("00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}");

    static final String TRACEPARENT_HEADER = "traceparent";

    /** For callers with no tracer at all. */
    public static final TraceContextCarrier NOOP = new TraceContextCarrier(null, null);

    private final Tracer tracer;
    private final Propagator propagator;

    public TraceContextCarrier(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /** The {@code traceparent} of the span active on this thread, or {@code null} if none. */
    public String current() {
        if (tracer == null || propagator == null) {
            return null;
        }
        try {
            Span span = tracer.currentSpan();
            if (span == null) {
                return null;
            }
            Map<String, String> carrier = new HashMap<>();
            propagator.inject(span.context(), carrier, Map::put);
            String traceparent = carrier.get(TRACEPARENT_HEADER);
            return isValid(traceparent) ? traceparent : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Runs {@code action} inside a new span whose parent is {@code traceparent}, or a new root
     * span when there is none. The span records an exception and rethrows it unchanged.
     */
    public <T> T continueFrom(String traceparent, String name, Map<String, String> tags, Supplier<T> action) {
        Span span = start(traceparent, name, tags);
        if (span == null) {
            return action.get();
        }
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return action.get();
        } catch (RuntimeException ex) {
            span.error(ex);
            throw ex;
        } finally {
            span.end();
        }
    }

    private Span start(String traceparent, String name, Map<String, String> tags) {
        if (tracer == null || propagator == null) {
            return null;
        }
        try {
            Span.Builder builder = isValid(traceparent)
                    ? propagator.extract(Map.of(TRACEPARENT_HEADER, traceparent), (carrier, key) -> carrier.get(key))
                    : tracer.spanBuilder();
            builder.name(name);
            tags.forEach(builder::tag);
            return builder.start();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static boolean isValid(String traceparent) {
        return traceparent != null && TRACEPARENT.matcher(traceparent).matches();
    }
}
