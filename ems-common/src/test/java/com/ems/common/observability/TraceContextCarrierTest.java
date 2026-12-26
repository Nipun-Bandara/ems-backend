package com.ems.common.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TraceContextCarrierTest {

    private InMemorySpanExporter exported;
    private SdkTracerProvider provider;
    private OtelTracer tracer;
    private TraceContextCarrier carrier;

    @BeforeEach
    void setUp() {
        exported = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exported))
                .build();
        var otel = provider.get("test");
        tracer = new OtelTracer(otel, new OtelCurrentTraceContext(), event -> {});
        carrier = new TraceContextCarrier(
                tracer, new OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel));
    }

    @AfterEach
    void tearDown() {
        provider.close();
    }

    @Test
    void capturesTheActiveSpanAsATraceparent() {
        Span request = tracer.nextSpan().name("request").start();
        String traceparent;
        try (Tracer.SpanInScope ignored = tracer.withSpan(request)) {
            traceparent = carrier.current();
        } finally {
            request.end();
        }
        assertThat(traceparent)
                .isEqualTo("00-" + request.context().traceId() + "-"
                        + request.context().spanId() + "-01");
        assertThat(carrier.current()).as("no span active any more").isNull();
    }

    @Test
    void aLatePublishContinuesTheOriginalTraceAsAChildOfTheWritingSpan() {
        String stored = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

        String inside = carrier.continueFrom(
                stored, "outbox publish", Map.of("ems.event.type", "leave.approved"), () -> carrier.current());

        SpanData publish = exported.getFinishedSpanItems().getFirst();
        assertThat(publish.getName()).isEqualTo("outbox publish");
        assertThat(publish.getTraceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(publish.getParentSpanId()).isEqualTo("00f067aa0ba902b7");
        assertThat(publish.getAttributes().asMap().values()).contains("leave.approved");
        // Work done inside (the RabbitTemplate send) sees the publish span as current.
        assertThat(inside).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-" + publish.getSpanId() + "-01");
    }

    @Test
    void eachRetryIsAnotherChildOfTheSameOrigin() {
        String stored = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        assertThatThrownBy(() -> carrier.continueFrom(stored, "outbox publish", Map.of(), () -> {
                    throw new IllegalStateException("broker down");
                }))
                .hasMessage("broker down");
        carrier.continueFrom(stored, "outbox publish", Map.of(), () -> null);

        assertThat(exported.getFinishedSpanItems()).hasSize(2).allSatisfy(s -> {
            assertThat(s.getTraceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
            assertThat(s.getParentSpanId()).isEqualTo("00f067aa0ba902b7");
        });
        assertThat(exported.getFinishedSpanItems()
                        .getFirst()
                        .getStatus()
                        .getStatusCode()
                        .name())
                .isEqualTo("ERROR");
    }

    @Test
    void malformedOrMissingContextStartsAFreshTraceInsteadOfBeingTrusted() {
        for (String bad : new String[] {
            null,
            "",
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01\nX-Injected: yes"
        }) {
            carrier.continueFrom(bad, "outbox publish", Map.of(), () -> null);
        }
        assertThat(exported.getFinishedSpanItems()).hasSize(6).allSatisfy(s -> {
            assertThat(s.getTraceId()).isNotEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
            assertThat(s.getParentSpanContext().isValid()).isFalse();
        });
    }

    @Test
    void withoutATracerNothingIsRecordedAndTheWorkStillRuns() {
        assertThat(TraceContextCarrier.NOOP.current()).isNull();
        assertThat(TraceContextCarrier.NOOP.continueFrom(
                        "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", "x", Map.of(), () -> "done"))
                .isEqualTo("done");
    }
}
