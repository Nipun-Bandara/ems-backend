package com.ems.engagement_service;

import static com.ems.engagement_service.Models.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/engagement")
public class EventController {
    static final String MANAGER = "hasAnyRole('HR_MANAGER', 'SYSTEM_ADMIN')";

    private final EventService events;

    public EventController(EventService events) {
        this.events = events;
    }

    private static long user(Authentication actor) {
        return Long.parseLong(actor.getName());
    }

    @GetMapping("/events")
    public EventPage list(
            Authentication actor,
            @RequestParam(defaultValue = "true") boolean upcoming,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(required = false) EventStatus status,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return events.list(user(actor), upcoming, from, to, status, page, limit);
    }

    @GetMapping("/events/{id}")
    public Event get(Authentication actor, @PathVariable UUID id) {
        return events.get(user(actor), id);
    }

    @PostMapping("/events")
    @PreAuthorize(MANAGER)
    public ResponseEntity<Event> create(Authentication actor, @Valid @RequestBody EventInput input) {
        var event = events.create(user(actor), input);
        return ResponseEntity.created(URI.create("/api/engagement/events/" + event.id()))
                .body(event);
    }

    @PutMapping("/events/{id}")
    @PreAuthorize(MANAGER)
    public Event update(Authentication actor, @PathVariable UUID id, @Valid @RequestBody EventUpdate input) {
        return events.update(user(actor), id, input);
    }

    @PostMapping("/events/{id}/cancel")
    @PreAuthorize(MANAGER)
    public Event cancel(Authentication actor, @PathVariable UUID id, @Valid @RequestBody CancelInput input) {
        return events.cancel(user(actor), id, input);
    }

    @GetMapping("/events/{id}/rsvp")
    public Rsvp myRsvp(Authentication actor, @PathVariable UUID id) {
        return events.myRsvp(user(actor), id);
    }

    @PostMapping("/events/{id}/rsvp")
    public Rsvp attend(Authentication actor, @PathVariable UUID id) {
        return events.attend(user(actor), id);
    }

    @DeleteMapping("/events/{id}/rsvp")
    public Rsvp withdraw(Authentication actor, @PathVariable UUID id) {
        return events.withdraw(user(actor), id);
    }

    @GetMapping("/admin/events/{id}/attendees")
    @PreAuthorize(MANAGER)
    public AttendeePage attendees(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return events.attendees(id, page, limit);
    }

    @GetMapping("/admin/events/{id}/history")
    @PreAuthorize(MANAGER)
    public List<History> history(@PathVariable UUID id) {
        return events.history(id);
    }
}
