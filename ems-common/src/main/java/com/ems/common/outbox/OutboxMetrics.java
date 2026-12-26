package com.ems.common.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.function.ToDoubleFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The state of this service's outbox, read from its own {@code outbox_event} table at scrape
 * time: how much is waiting, how long the oldest of it has waited, and how much has given up.
 *
 * <p>Read from the table rather than counted in memory so the numbers are right after a
 * restart and across instances (each instance reports the same table; dashboards take the
 * max). Each query is cheap — the pending ones use the partial index on unsent rows — and a
 * failing query reports NaN instead of failing the scrape.
 */
public class OutboxMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final OutboxRepository repository;
    private final OutboxProperties properties;

    public OutboxMetrics(OutboxRepository repository, OutboxProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        gauge(
                registry,
                "ems.outbox.pending",
                "Unsent outbox events still being retried",
                null,
                r -> r.countPending(properties.getMaxAttempts()));
        gauge(
                registry,
                "ems.outbox.oldest.age",
                "Age of the oldest unsent outbox event still being retried",
                "seconds",
                r -> r.oldestPendingAgeSeconds(properties.getMaxAttempts()));
        gauge(
                registry,
                "ems.outbox.exhausted",
                "Unsent outbox events that used up every attempt",
                null,
                r -> r.countExhausted(properties.getMaxAttempts()));
    }

    private void gauge(
            MeterRegistry registry,
            String name,
            String description,
            String unit,
            ToDoubleFunction<OutboxRepository> query) {
        Gauge.builder(name, repository, r -> {
                    try {
                        return query.applyAsDouble(r);
                    } catch (RuntimeException ex) {
                        log.debug("Could not read {}: {}", name, ex.getMessage());
                        return Double.NaN;
                    }
                })
                .description(description)
                .baseUnit(unit)
                .register(registry);
    }
}
