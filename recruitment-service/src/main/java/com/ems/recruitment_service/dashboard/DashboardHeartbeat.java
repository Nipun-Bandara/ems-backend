package com.ems.recruitment_service.dashboard;

import com.ems.common.outbox.OutboxPublisher;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Liveness signal for the dashboard's freshness metadata. It travels through this service's
 * outbox and the broker, so it proves the whole publishing path works, not just the process.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
public class DashboardHeartbeat {
    private final OutboxPublisher outbox;

    public DashboardHeartbeat(OutboxPublisher outbox) {
        this.outbox = outbox;
    }

    @Scheduled(
            fixedDelayString = "${ems.dashboard.heartbeat-interval:60s}",
            initialDelayString = "${ems.dashboard.heartbeat-initial-delay:10s}")
    @Transactional
    public void beat() {
        outbox.publish(
                "dashboard_feed",
                DashboardFeed.SOURCE,
                "dashboard.heartbeat",
                Map.of("source", DashboardFeed.SOURCE, "sentAt", Instant.now().toString()));
    }
}
