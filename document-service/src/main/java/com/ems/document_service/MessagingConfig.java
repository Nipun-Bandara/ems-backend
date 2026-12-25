package com.ems.document_service;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.QueueFactory;
import com.ems.document_service.employee.EmployeeEventHandler;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;

/** document.q: only the source events the employee projection needs. */
@Configuration
@ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class MessagingConfig {
    static final String QUEUE = "document.q";

    private final EmployeeEventHandler employees;

    public MessagingConfig(EmployeeEventHandler employees) {
        this.employees = employees;
    }

    @Bean
    public Declarables documentTopology() {
        return QueueFactory.declare("document", EmployeeEventHandler.EVENTS);
    }

    /** Routes on the envelope type, so a retry under document.retry still reaches the handler. */
    @RabbitListener(queues = QUEUE)
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (EmployeeEventHandler.EVENTS.contains(event.type())) employees.apply(event);
    }
}
