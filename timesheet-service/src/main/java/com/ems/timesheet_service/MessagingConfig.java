package com.ems.timesheet_service;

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
    private final com.ems.timesheet_service.dashboard.DashboardFeed dashboard;

    public MessagingConfig(ProjectionHandler handler, com.ems.timesheet_service.dashboard.DashboardFeed dashboard) {
        this.handler = handler;
        this.dashboard = dashboard;
    }

    @Bean
    public Declarables timesheetTopology() {
        return QueueFactory.declare(
                "timesheet",
                List.of(
                        "user.verified",
                        "user.assignment.updated",
                        "employee.profile.updated",
                        "project.created",
                        "project.updated",
                        "project.deleted",
                        "team.member.added",
                        "team.member.removed",
                        com.ems.timesheet_service.dashboard.DashboardFeed.REQUESTED,
                        com.ems.timesheet_service.dashboard.DashboardFeed.CONTINUE));
    }

    @RabbitListener(queues = "timesheet.q")
    public void event(EventEnvelope<JsonNode> event) {
        if (event.type().startsWith("dashboard.")) dashboard.handle(event);
        else handler.apply(event);
    }
}
