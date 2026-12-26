package com.ems.common.observability;

import io.micrometer.observation.ObservationFilter;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/** Shared observation tweaks for every EMS service (docs/observability.md). */
@AutoConfiguration
@ConditionalOnClass({ObservationFilter.class, org.springframework.amqp.rabbit.core.RabbitTemplate.class})
public class ObservabilityAutoConfiguration {

    /** Boot registers every ObservationFilter bean with the ObservationRegistry. */
    @Bean
    ObservationFilter emsCorrelationIdObservationFilter() {
        return new CorrelationIdObservationFilter();
    }

    /**
     * For services that keep work for later outside the outbox (leave's approval workflow) and
     * must resume it in the trace that started it. A no-op when tracing is not configured.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(Tracer.class)
    TraceContextCarrier emsTraceContextCarrier(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        Tracer t = tracer.getIfAvailable();
        Propagator p = propagator.getIfAvailable();
        return t == null || p == null ? TraceContextCarrier.NOOP : new TraceContextCarrier(t, p);
    }
}
