package com.ems.engagement_service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Queue;

class MessagingConfigTest {
    @Test
    void declaresEngagementQueuesWithDashboardPatterns() {
        var topology = new MessagingConfig(null).engagementTopology();
        assertThat(topology.getDeclarablesByType(Queue.class))
                .extracting(Queue::getName)
                .containsExactlyInAnyOrder("engagement.q", "engagement.retry", "engagement.parked");
        var expected = new ArrayList<Tuple>();
        expected.add(Tuple.tuple("ems.events", "engagement.retry"));
        for (String pattern : MessagingConfig.patterns()) expected.add(Tuple.tuple("ems.events", pattern));
        assertThat(topology.getDeclarablesByType(Binding.class))
                .filteredOn(binding -> binding.getDestination().equals("engagement.q"))
                .extracting(Binding::getExchange, Binding::getRoutingKey)
                .containsExactlyInAnyOrderElementsOf(expected);
        // Only finalized or versioned lifecycle events, rebuild pages and heartbeats; no chat or
        // provisional workflow steps (leave.workflow.step) are consumed.
        assertThat(MessagingConfig.patterns())
                .contains("leave.approved", "leave.balance.changed", "claim.withdrawn", "dashboard.snapshot")
                .doesNotContain("leave.workflow.step");
    }
}
