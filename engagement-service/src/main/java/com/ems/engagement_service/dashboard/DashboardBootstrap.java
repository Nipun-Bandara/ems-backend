package com.ems.engagement_service.dashboard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * On startup, asks producers to replay any source that has never been initialized, so existing
 * users do not get dashboards built only from events published after this service appeared.
 * Needs messaging; disable with ems.dashboard.auto-bootstrap=false (rebuilds stay available).
 */
@Component
@ConditionalOnProperty(
        name = {"ems.messaging.enabled", "ems.dashboard.auto-bootstrap"},
        havingValue = "true",
        matchIfMissing = true)
public class DashboardBootstrap {
    private static final Logger log = LoggerFactory.getLogger(DashboardBootstrap.class);
    private final DashboardRebuilds rebuilds;

    public DashboardBootstrap(DashboardRebuilds rebuilds) {
        this.rebuilds = rebuilds;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void bootstrap() {
        rebuilds.bootstrapIfNeeded()
                .ifPresent(rebuild ->
                        log.info("Dashboard bootstrap {} requested for {}", rebuild.id(), rebuild.sources()));
    }
}
