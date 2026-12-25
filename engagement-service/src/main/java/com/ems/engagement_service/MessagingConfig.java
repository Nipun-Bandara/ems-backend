package com.ems.engagement_service;

import com.ems.common.messaging.QueueFactory;
import java.util.List;
import org.springframework.amqp.core.Declarables;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares engagement.q with its retry and parked queues. No event is consumed yet: items 40–41
 * add their patterns here together with an @IdempotentConsumer listener.
 */
@Configuration
@ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class MessagingConfig {
    static final String SERVICE_NAME = "engagement";

    @Bean
    public Declarables engagementTopology() {
        return QueueFactory.declare(SERVICE_NAME, List.of());
    }
}
