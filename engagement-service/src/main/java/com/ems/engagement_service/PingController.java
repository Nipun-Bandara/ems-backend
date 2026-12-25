package com.ems.engagement_service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/engagement")
public class PingController {
    public record Ping(String service, String status, String userId) {}

    /** What clients need to render the time contract: stored instants are UTC, shown in {@code timezone}. */
    public record Settings(String timezone, Instant serverTime) {}

    private final EngagementSettings settings;

    public PingController(EngagementSettings settings) {
        this.settings = settings;
    }

    @GetMapping("/ping")
    public Ping ping(Authentication actor) {
        return new Ping("engagement-service", "ok", actor.getName());
    }

    @GetMapping("/admin/ping")
    @PreAuthorize("hasAnyRole('HR_MANAGER', 'SYSTEM_ADMIN')")
    public Ping administration(Authentication actor) {
        return ping(actor);
    }

    @GetMapping("/settings")
    public Settings settings() {
        return new Settings(settings.zone().getId(), Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }
}
