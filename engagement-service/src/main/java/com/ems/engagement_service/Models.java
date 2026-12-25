package com.ems.engagement_service;

import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class Models {
    private Models() {}

    /** Printable text: no control characters except newline and tab in descriptions. */
    static final String LINE = "^[^\\p{Cntrl}]*$";

    static final String TEXT = "^(?:[^\\p{Cntrl}]|[\\r\\n\\t])*$";

    public enum EventStatus {
        PUBLISHED,
        CANCELLED
    }

    public enum RsvpStatus {
        GOING,
        WITHDRAWN
    }

    public record EventInput(
            @NotBlank @Size(max = 200) @Pattern(regexp = LINE)
            String title,

            @Size(max = 5000) @Pattern(regexp = TEXT) String description,
            @NotNull Instant startsAt,
            @NotNull Instant endsAt,

            @NotBlank @Size(max = 200) @Pattern(regexp = LINE)
            String location,

            @Min(1) @Max(100000) Integer capacity,

            @NotBlank @Size(max = 200) @Pattern(regexp = LINE)
            String organizer) {}

    public record EventUpdate(
            @NotNull @PositiveOrZero Long version,

            @NotBlank @Size(max = 200) @Pattern(regexp = LINE)
            String title,

            @Size(max = 5000) @Pattern(regexp = TEXT) String description,
            @NotNull Instant startsAt,
            @NotNull Instant endsAt,

            @NotBlank @Size(max = 200) @Pattern(regexp = LINE)
            String location,

            @Min(1) @Max(100000) Integer capacity,

            @NotBlank @Size(max = 200) @Pattern(regexp = LINE)
            String organizer) {}

    public record CancelInput(
            @NotNull @PositiveOrZero Long version,

            @NotBlank @Size(max = 500) @Pattern(regexp = TEXT)
            String reason) {}

    /**
     * What every authenticated user may see. {@code remaining} is null for uncapped events;
     * {@code myRsvp} is the caller's own answer only. No attendee identities.
     */
    public record Event(
            UUID id,
            String title,
            String description,
            Instant startsAt,
            Instant endsAt,
            String location,
            String organizer,
            Integer capacity,
            int attending,
            Integer remaining,
            EventStatus status,
            long version,
            RsvpStatus myRsvp,
            boolean rsvpOpen,
            Instant cancelledAt,
            String cancellationReason,
            Instant createdAt,
            Instant updatedAt) {}

    public record EventPage(List<Event> items, boolean hasNext, boolean hasPrevious) {}

    public record Rsvp(UUID eventId, RsvpStatus status, int attending, Integer remaining, Instant updatedAt) {}

    public record Attendee(long userId, Instant respondedAt) {}

    public record AttendeePage(List<Attendee> items, int attending, boolean hasNext, boolean hasPrevious) {}

    public record History(long version, String action, long actorUserId, String reason, Instant occurredAt) {}
}
