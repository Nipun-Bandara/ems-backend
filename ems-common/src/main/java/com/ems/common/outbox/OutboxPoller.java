package com.ems.common.outbox;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.RabbitTopologyConfig;
import com.ems.common.observability.TraceContextCarrier;
import com.ems.common.web.CorrelationIdFilter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Drains {@code outbox_event} onto {@value RabbitTopologyConfig#EVENTS_EXCHANGE}, turning
 * rows that a business transaction committed into messages on the broker.
 *
 * <p>Each pass claims a batch with {@code FOR UPDATE SKIP LOCKED} and publishes it inside
 * one transaction, so several instances of a service can poll at once without duplicating
 * work, and an instance that dies mid-batch releases its rows for the next poll rather than
 * stranding them.
 *
 * <p>Delivery is at-least-once by design. A crash between the broker accepting a message
 * and the transaction committing leaves {@code sent_at} null and the event is published
 * again — which is why consumers get {@link IdempotentConsumer}.
 */
public class OutboxPoller {

    /** Span tags for one publish attempt; the correlation id makes it findable in Tempo. */
    private static Map<String, String> publishTags(OutboxEvent event) {
        Map<String, String> tags = new java.util.HashMap<>();
        tags.put("ems.event.type", event.getType());
        tags.put("ems.outbox.attempt", String.valueOf(event.getAttempts() + 1));
        if (event.getCorrelationId() != null) {
            tags.put("ems.correlation_id", event.getCorrelationId());
        }
        return tags;
    }

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);

    private final OutboxRepository repository;
    private final RabbitTemplate rabbitTemplate;
    private final JsonMapper jsonMapper;
    private final OutboxProperties properties;
    private final TraceContextCarrier traceContext;
    private final MeterRegistry meterRegistry;

    public OutboxPoller(
            OutboxRepository repository,
            RabbitTemplate rabbitTemplate,
            JsonMapper jsonMapper,
            OutboxProperties properties) {
        this(repository, rabbitTemplate, jsonMapper, properties, TraceContextCarrier.NOOP, null);
    }

    public OutboxPoller(
            OutboxRepository repository,
            RabbitTemplate rabbitTemplate,
            JsonMapper jsonMapper,
            OutboxProperties properties,
            TraceContextCarrier traceContext,
            MeterRegistry meterRegistry) {
        this.repository = repository;
        this.rabbitTemplate = rabbitTemplate;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.traceContext = traceContext;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Publishes everything currently due.
     *
     * <p>A failure is handled per row and never rethrown: the whole point of the pass is to
     * commit the {@code attempts} and {@code next_attempt_at} it worked out, and rolling
     * back would throw that away and leave the poller retrying a broken row at full speed.
     * With the broker down every row in the batch simply fails and backs off together.
     */
    @Scheduled(fixedDelayString = "${ems.outbox.poll-interval:2s}")
    @Transactional
    public void publishPending() {
        List<OutboxEvent> due = repository.claimDue(properties.getMaxAttempts(), properties.getBatchSize());
        if (due.isEmpty()) {
            return;
        }

        int sent = 0;
        int tried = 0;
        for (OutboxEvent event : due) {
            tried++;
            Outcome outcome = publish(event);
            if (outcome == Outcome.SENT) {
                sent++;
            } else if (outcome == Outcome.BROKER_UNREACHABLE) {
                // No connection could be opened, so every other row would fail the same way,
                // each after its own connect timeout. Stop here: the failed row has backed
                // off, the rest are left untouched (attempts unchanged) for the next pass.
                // During an outage that is one connection attempt per poll interval per
                // instance, however many rows are waiting.
                break;
            }
        }
        if (tried < due.size()) {
            log.warn("Broker unreachable; left {} claimed outbox events for the next pass", due.size() - tried);
        }
        log.debug("Outbox pass published {} of {} claimed events", sent, due.size());
    }

    private enum Outcome {
        SENT,
        FAILED,
        /** No connection to the broker could be opened (refused, unroutable or handshake timed out). */
        BROKER_UNREACHABLE
    }

    private Outcome publish(OutboxEvent event) {
        Instant now = Instant.now();
        try {
            // The poller runs on a scheduler thread with an empty MDC and no span, so both
            // are put back for the duration of the send. The correlation id is what the
            // outbound post processor copies onto the message; the span, opened under the
            // traceparent stored with the row, makes the RabbitTemplate's send span (and its
            // traceparent header) part of the original request's trace — on every attempt.
            withCorrelationId(
                    event.getCorrelationId(),
                    () -> traceContext.continueFrom(
                            event.getTraceParent(), "outbox publish", publishTags(event), () -> {
                                rabbitTemplate.convertAndSend(
                                        RabbitTopologyConfig.EVENTS_EXCHANGE, event.getType(), envelopeFor(event));
                                return null;
                            }));
            event.markSent(now);
            count(event, "sent");
            return Outcome.SENT;
        } catch (RuntimeException ex) {
            count(event, "failed");
            event.markFailed(properties.nextAttemptAfter(event.getAttempts() + 1, now));
            log.warn(
                    "Could not publish outbox event {} ({}), attempt {} of {}; next attempt at {}",
                    event.getId(),
                    event.getType(),
                    event.getAttempts(),
                    properties.getMaxAttempts(),
                    event.getNextAttemptAt(),
                    ex);
            // Refused or unroutable (connect), or accepted but never answering the handshake
            // (timeout): either way no connection was opened.
            return ex instanceof org.springframework.amqp.AmqpConnectException
                            || ex instanceof org.springframework.amqp.AmqpTimeoutException
                    ? Outcome.BROKER_UNREACHABLE
                    : Outcome.FAILED;
        }
    }

    /** Publish attempts by outcome and event type; both are small, fixed sets. */
    private void count(OutboxEvent event, String result) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("ems.outbox.publish")
                .description("Outbox publish attempts")
                .tag("result", result)
                .tag("event.type", event.getType())
                .register(meterRegistry)
                .increment();
    }

    /**
     * Rebuilds the envelope {@link OutboxPublisher} would have sent, with the payload as a
     * tree so it lands in the message as the object it was, not as an escaped string.
     */
    private EventEnvelope<JsonNode> envelopeFor(OutboxEvent event) {
        return new EventEnvelope<>(
                event.getId(),
                event.getType(),
                event.getCreatedAt(),
                event.getCorrelationId(),
                jsonMapper.readTree(event.getPayload()));
    }

    private void withCorrelationId(String correlationId, Runnable action) {
        if (correlationId == null || correlationId.isBlank()) {
            action.run();
            return;
        }
        MDC.put(CorrelationIdFilter.CORRELATION_ID_MDC_KEY, correlationId);
        try {
            action.run();
        } finally {
            MDC.remove(CorrelationIdFilter.CORRELATION_ID_MDC_KEY);
        }
    }
}
