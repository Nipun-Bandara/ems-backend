package com.ems.engagement_service;

import static org.assertj.core.api.Assertions.assertThat;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Queue;

class MessagingConfigTest {
    @Test
    void declaresEngagementQueuesWithoutDomainEventPatternsYet() {
        var topology = new MessagingConfig().engagementTopology();
        assertThat(topology.getDeclarablesByType(Queue.class))
                .extracting(Queue::getName)
                .containsExactlyInAnyOrder("engagement.q", "engagement.retry", "engagement.parked");
        assertThat(topology.getDeclarablesByType(Binding.class))
                .filteredOn(binding -> binding.getDestination().equals("engagement.q"))
                .extracting(Binding::getExchange, Binding::getRoutingKey)
                .containsExactly(Tuple.tuple("ems.events", "engagement.retry"));
    }
}
