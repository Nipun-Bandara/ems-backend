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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 *
 * <p>A row that fails because no connection to the broker could be opened backs off like
 * any other failure, so an outage costs it few attempts. But that backoff says nothing about
 * the row, only about the broker: once this instance publishes again, or finds that a
 * connection opens, the rows it backed off for that reason are made due at once instead of
 * waiting out up to {@code backoff-max} more (docs/performance.md). The poller remembers
 * them in memory; after a restart they simply wait out their backoff.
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

    /**
     * How many rows backed off for an unreachable broker this instance remembers. An outage
     * adds at most one per pass, so this is hours of outage; past it, rows wait out their
     * backoff as before.
     */
    static final int MAX_REMEMBERED = 10_000;

    /** Chunk size for {@link OutboxRepository#makeDueNow}, to keep the IN list bounded. */
    private static final int RELEASE_CHUNK = 1_000;

    /** Rows this instance backed off only because the broker was unreachable. */
    private final Set<UUID> backedOffForOutage = ConcurrentHashMap.newKeySet();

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
            // Nothing due, but rows held back by an outage may be waiting on a broker that is
            // back. One connection check per pass, as an outage already costs.
            if (!backedOffForOutage.isEmpty() && brokerReachable()) {
                releaseBackedOff();
            }
            return;
        }
        // Whatever happens to these rows now sets their state afresh.
        due.forEach(event -> backedOffForOutage.remove(event.getId()));

        int sent = 0;
        int tried = 0;
        boolean unreachable = false;
        for (OutboxEvent event : due) {
            tried++;
            Outcome outcome = publish(event);
            if (outcome == Outcome.SENT) {
                sent++;
            } else if (outcome == Outcome.BROKER_UNREACHABLE) {
                remember(event);
                unreachable = true;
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
        if (sent > 0 && !unreachable && !backedOffForOutage.isEmpty()) {
            releaseBackedOff();
        }
        log.debug("Outbox pass published {} of {} claimed events", sent, due.size());
    }

    private void remember(OutboxEvent event) {
        if (backedOffForOutage.size() < MAX_REMEMBERED) {
            backedOffForOutage.add(event.getId());
        }
    }

    /** Opens (or reuses) a connection and a channel without publishing anything. */
    private boolean brokerReachable() {
        try {
            rabbitTemplate.execute(channel -> channel.isOpen());
            return true;
        } catch (RuntimeException ex) {
            log.debug("Broker still unreachable: {}", ex.toString());
            return false;
        }
    }

    /**
     * Makes the remembered rows due now; the next pass publishes them. Runs in the pass's
     * transaction, after its own rows were flushed, and none of them is in the set.
     */
    private void releaseBackedOff() {
        List<UUID> ids = List.copyOf(backedOffForOutage);
        int released = 0;
        for (int from = 0; from < ids.size(); from += RELEASE_CHUNK) {
            released += repository.makeDueNow(
                    ids.subList(from, Math.min(ids.size(), from + RELEASE_CHUNK)), properties.getMaxAttempts());
        }
        ids.forEach(backedOffForOutage::remove);
        log.info("Broker reachable again; made {} outbox events that backed off during the outage due now", released);
    }

    /** For tests: rows waiting on the broker rather than on their own backoff. */
    int rememberedForOutage() {
        return backedOffForOutage.size();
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
            return isBrokerUnreachable(ex) ? Outcome.BROKER_UNREACHABLE : Outcome.FAILED;
        }
    }

    /**
     * Whether a failure says the broker cannot be talked to at all, rather than something
     * about this row: refused or unroutable (connect); accepted but never answering the
     * handshake (timeout); or accepted and then reset or closed, which is what a stopped
     * broker looks like behind a port proxy or load balancer (I/O). A message that cannot be
     * built or converted is none of these.
     */
    static boolean isBrokerUnreachable(RuntimeException ex) {
        return ex instanceof org.springframework.amqp.AmqpConnectException
                || ex instanceof org.springframework.amqp.AmqpTimeoutException
                || ex instanceof org.springframework.amqp.AmqpIOException;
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
