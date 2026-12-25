package com.ems.engagement_service;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.QueueFactory;
import com.ems.engagement_service.dashboard.DashboardProjector;
import java.util.ArrayList;
import java.util.List;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares engagement.q with its retry and parked queues. The dashboard projection
 * (docs/dashboard.md) consumes producer lifecycle events, rebuild pages and heartbeats.
 */
@Configuration
@ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class MessagingConfig {
    static final String SERVICE_NAME = "engagement";
    private final DashboardProjector dashboard;

    public MessagingConfig(DashboardProjector dashboard) {
        this.dashboard = dashboard;
    }

    static List<String> patterns() {
        var patterns = new ArrayList<>(DashboardProjector.LIFECYCLE);
        patterns.add(DashboardProjector.SNAPSHOT);
        patterns.add(DashboardProjector.HEARTBEAT);
        return patterns;
    }

    @Bean
    public Declarables engagementTopology() {
        return QueueFactory.declare(SERVICE_NAME, patterns());
    }

    @RabbitListener(queues = "engagement.q", autoStartup = "${ems.dashboard.listener-auto-startup:true}")
    public void event(EventEnvelope<tools.jackson.databind.JsonNode> event) {
        if (DashboardProjector.HEARTBEAT.equals(event.type())) dashboard.heartbeat(event);
        else dashboard.apply(event);
    }
}
