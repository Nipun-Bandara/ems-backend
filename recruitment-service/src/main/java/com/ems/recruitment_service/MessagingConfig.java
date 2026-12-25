package com.ems.recruitment_service;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.QueueFactory;
import java.util.List;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import tools.jackson.databind.JsonNode;

@Configuration
@ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class MessagingConfig {
    private final ProjectionHandler handler;
    private final com.ems.recruitment_service.dashboard.DashboardFeed dashboard;

    public MessagingConfig(ProjectionHandler handler, com.ems.recruitment_service.dashboard.DashboardFeed dashboard) {
        this.handler = handler;
        this.dashboard = dashboard;
    }

    @Bean
    public Declarables recruitmentTopology() {
        return QueueFactory.declare(
                "recruitment",
                List.of(
                        "department.created",
                        "department.renamed",
                        "department.deleted",
                        "user.verified",
                        com.ems.recruitment_service.dashboard.DashboardFeed.REQUESTED,
                        com.ems.recruitment_service.dashboard.DashboardFeed.CONTINUE));
    }

    @RabbitListener(queues = "recruitment.q")
    public void event(EventEnvelope<JsonNode> event) {
        if (event.type().startsWith("dashboard.")) dashboard.handle(event);
        else handler.apply(event);
    }
}
