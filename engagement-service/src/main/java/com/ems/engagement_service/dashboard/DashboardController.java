package com.ems.engagement_service.dashboard;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
public class DashboardController {
    private final DashboardQuery query;
    private final DashboardRebuilds rebuilds;

    public DashboardController(DashboardQuery query, DashboardRebuilds rebuilds) {
        this.query = query;
        this.rebuilds = rebuilds;
    }

    /** The caller's own dashboard. There is no user parameter: identity is the gateway user. */
    @GetMapping("/api/engagement/dashboard/me")
    public DashboardModels.Dashboard me(Authentication actor) {
        return query.forUser(Long.parseLong(actor.getName()));
    }

    public record RebuildRequest(List<String> sources) {}

    /**
     * Rebuilds replay every employee's records from the producers, so only system administrators
     * may start or resume one (HR can manage events but not trigger a company-wide replay).
     */
    @PostMapping("/api/engagement/admin/dashboard/rebuilds")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public DashboardRebuilds.Rebuild rebuild(Authentication actor, @RequestBody(required = false) RebuildRequest body) {
        return rebuilds.request(Long.parseLong(actor.getName()), body == null ? null : body.sources(), "MANUAL");
    }

    @PostMapping("/api/engagement/admin/dashboard/rebuilds/{id}/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public DashboardRebuilds.Rebuild resume(@PathVariable UUID id) {
        return rebuilds.resume(id);
    }

    @GetMapping("/api/engagement/admin/dashboard/rebuilds")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public List<DashboardRebuilds.Rebuild> recent() {
        return rebuilds.recent();
    }

    @GetMapping("/api/engagement/admin/dashboard/rebuilds/{id}")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public DashboardRebuilds.Rebuild get(@PathVariable UUID id) {
        return rebuilds.get(id);
    }
}
