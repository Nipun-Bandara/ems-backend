package com.ems.engagement_service;

import static com.ems.engagement_service.Models.*;

import com.ems.common.outbox.OutboxPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Company events and RSVPs. Every RSVP change locks the event row, so capacity checks and the
 * attending counter are serialised per event; the counter's CHECK constraint backs that up.
 */
@Service
@Transactional
public class EventService {
    static final Duration MAX_DURATION = Duration.ofDays(14);
    static final Duration MAX_LEAD = Duration.ofDays(2 * 366);
    static final Duration MAX_WINDOW = Duration.ofDays(366);

    private static final String COLUMNS = "e.*, r.status my_rsvp";

    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;
    private final JsonMapper json;
    private final EngagementSettings settings;

    public EventService(JdbcTemplate jdbc, OutboxPublisher outbox, JsonMapper json, EngagementSettings settings) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.json = json;
        this.settings = settings;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static ResponseStatusException status(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    // ---- reads ---------------------------------------------------------------------------

    /**
     * Upcoming means "has not ended yet". A {@code from}/{@code to} window matches events that
     * overlap {@code [from, to)} and replaces the upcoming filter.
     */
    @Transactional(readOnly = true)
    public EventPage list(
            long viewer, boolean upcoming, Instant from, Instant to, EventStatus state, int page, int limit) {
        var where = new StringBuilder(" WHERE true");
        var args = new ArrayList<Object>();
        args.add(viewer);
        if (from != null || to != null) {
            if (from == null || to == null) throw status(HttpStatus.BAD_REQUEST, "Provide both from and to");
            if (!to.isAfter(from)) throw status(HttpStatus.BAD_REQUEST, "to must be after from");
            if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0)
                throw status(HttpStatus.BAD_REQUEST, "The date window can span at most 366 days");
            where.append(" AND e.starts_at < ? AND e.ends_at > ?");
            args.add(Timestamp.from(to));
            args.add(Timestamp.from(from));
        } else if (upcoming) {
            where.append(" AND e.ends_at > ?");
            args.add(Timestamp.from(now()));
        }
        if (state != null) {
            where.append(" AND e.status=?");
            args.add(state.name());
        }
        args.add(limit + 1);
        args.add((long) page * limit);
        var rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM company_event e"
                        + " LEFT JOIN event_rsvp r ON r.event_id=e.id AND r.user_id=?" + where
                        + " ORDER BY e.starts_at, e.id LIMIT ? OFFSET ?",
                this::event,
                args.toArray());
        boolean next = rows.size() > limit;
        return new EventPage(next ? rows.subList(0, limit) : rows, next, page > 0);
    }

    @Transactional(readOnly = true)
    public Event get(long viewer, UUID id) {
        return find(viewer, id).orElseThrow(() -> status(HttpStatus.NOT_FOUND, "Event not found"));
    }

    private Optional<Event> find(long viewer, UUID id) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM company_event e"
                                + " LEFT JOIN event_rsvp r ON r.event_id=e.id AND r.user_id=? WHERE e.id=?",
                        this::event,
                        viewer,
                        id)
                .stream()
                .findFirst();
    }

    @Transactional(readOnly = true)
    public AttendeePage attendees(UUID id, int page, int limit) {
        var attending = jdbc.query("SELECT attending FROM company_event WHERE id=?", (rs, i) -> rs.getInt(1), id);
        if (attending.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Event not found");
        var rows = jdbc.query(
                "SELECT user_id, updated_at FROM event_rsvp WHERE event_id=? AND status='GOING'"
                        + " ORDER BY updated_at, user_id LIMIT ? OFFSET ?",
                (rs, i) -> new Attendee(rs.getLong(1), rs.getTimestamp(2).toInstant()),
                id,
                limit + 1,
                (long) page * limit);
        boolean next = rows.size() > limit;
        return new AttendeePage(next ? rows.subList(0, limit) : rows, attending.getFirst(), next, page > 0);
    }

    @Transactional(readOnly = true)
    public List<History> history(UUID id) {
        if (jdbc.queryForObject("SELECT count(*) FROM company_event WHERE id=?", Long.class, id) == 0)
            throw status(HttpStatus.NOT_FOUND, "Event not found");
        return jdbc.query(
                "SELECT version, action, actor_user_id, reason, occurred_at FROM event_history"
                        + " WHERE event_id=? ORDER BY version",
                (rs, i) -> new History(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getLong(3),
                        rs.getString(4),
                        rs.getTimestamp(5).toInstant()),
                id);
    }

    // ---- HR writes -------------------------------------------------------------------------

    private void validateSchedule(Instant startsAt, Instant endsAt, Instant now) {
        if (!endsAt.isAfter(startsAt)) throw status(HttpStatus.BAD_REQUEST, "endsAt must be after startsAt");
        if (Duration.between(startsAt, endsAt).compareTo(MAX_DURATION) > 0)
            throw status(HttpStatus.BAD_REQUEST, "An event can last at most 14 days");
        if (!startsAt.isAfter(now)) throw status(HttpStatus.BAD_REQUEST, "startsAt must be in the future");
        if (startsAt.isAfter(now.plus(MAX_LEAD)))
            throw status(HttpStatus.BAD_REQUEST, "startsAt can be at most two years ahead");
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    public Event create(long actor, EventInput input) {
        Instant now = now();
        Instant startsAt = input.startsAt().truncatedTo(ChronoUnit.MILLIS);
        Instant endsAt = input.endsAt().truncatedTo(ChronoUnit.MILLIS);
        validateSchedule(startsAt, endsAt, now);
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO company_event(id,title,description,starts_at,ends_at,location,organizer,capacity,status,"
                        + "created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,'PUBLISHED',?,?,?)",
                id,
                input.title().strip(),
                clean(input.description()),
                Timestamp.from(startsAt),
                Timestamp.from(endsAt),
                input.location().strip(),
                input.organizer().strip(),
                input.capacity(),
                actor,
                Timestamp.from(now),
                Timestamp.from(now));
        var event = find(actor, id).orElseThrow();
        record(event, "CREATED", actor, null);
        outbox.publish("company-event", id.toString(), "event.created", payload(event, null));
        return event;
    }

    private Map<String, Object> lock(UUID id) {
        var rows = jdbc.queryForList("SELECT * FROM company_event WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Event not found");
        return rows.getFirst();
    }

    private static void requireVersion(Map<String, Object> row, long version) {
        if (((Number) row.get("version")).longValue() != version)
            throw status(HttpStatus.CONFLICT, "This event was changed by someone else. Reload and try again");
    }

    private static Instant instant(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value instanceof Timestamp t) return t.toInstant();
        if (value instanceof OffsetDateTime o) return o.toInstant();
        return (Instant) value;
    }

    public Event update(long actor, UUID id, EventUpdate input) {
        var row = lock(id);
        requireVersion(row, input.version());
        if (!"PUBLISHED".equals(row.get("status")))
            throw status(HttpStatus.CONFLICT, "A cancelled event cannot be edited");
        Instant now = now();
        if (!instant(row, "starts_at").isAfter(now))
            throw status(HttpStatus.CONFLICT, "An event that has started cannot be edited");
        Instant startsAt = input.startsAt().truncatedTo(ChronoUnit.MILLIS);
        Instant endsAt = input.endsAt().truncatedTo(ChronoUnit.MILLIS);
        validateSchedule(startsAt, endsAt, now);
        int attending = ((Number) row.get("attending")).intValue();
        if (input.capacity() != null && input.capacity() < attending)
            throw status(
                    HttpStatus.CONFLICT,
                    "Capacity cannot be lower than the " + attending + " people already attending");
        jdbc.update(
                "UPDATE company_event SET title=?,description=?,starts_at=?,ends_at=?,location=?,organizer=?,capacity=?,"
                        + "version=version+1,updated_at=? WHERE id=?",
                input.title().strip(),
                clean(input.description()),
                Timestamp.from(startsAt),
                Timestamp.from(endsAt),
                input.location().strip(),
                input.organizer().strip(),
                input.capacity(),
                Timestamp.from(now),
                id);
        var event = find(actor, id).orElseThrow();
        record(event, "UPDATED", actor, null);
        outbox.publish("company-event", id.toString(), "event.updated", payload(event, null));
        return event;
    }

    /**
     * Cancels for good. RSVPs are frozen as they were, and each person still going gets one
     * targeted notice: the list of attendees never travels in a shared message.
     */
    public Event cancel(long actor, UUID id, CancelInput input) {
        var row = lock(id);
        requireVersion(row, input.version());
        if (!"PUBLISHED".equals(row.get("status")))
            throw status(HttpStatus.CONFLICT, "This event is already cancelled");
        Instant now = now();
        if (!instant(row, "ends_at").isAfter(now))
            throw status(HttpStatus.CONFLICT, "An event that has ended cannot be cancelled");
        String reason = input.reason().strip();
        jdbc.update(
                "UPDATE company_event SET status='CANCELLED',cancelled_at=?,cancelled_by=?,cancellation_reason=?,"
                        + "version=version+1,updated_at=? WHERE id=?",
                Timestamp.from(now),
                actor,
                reason,
                Timestamp.from(now),
                id);
        var event = find(actor, id).orElseThrow();
        record(event, "CANCELLED", actor, reason);
        outbox.publish("company-event", id.toString(), "event.cancelled", payload(event, reason));
        var attendees = jdbc.queryForList(
                "SELECT user_id FROM event_rsvp WHERE event_id=? AND status='GOING' ORDER BY user_id", Long.class, id);
        for (long attendee : attendees) {
            var notice = new LinkedHashMap<String, Object>(payload(event, reason));
            notice.put("recipientUserId", attendee);
            outbox.publish("company-event", id.toString(), "event.cancellation-notice", notice);
        }
        return event;
    }

    private void record(Event event, String action, long actor, String reason) {
        jdbc.update(
                "INSERT INTO event_history(id,event_id,version,action,actor_user_id,reason,snapshot) VALUES (?,?,?,?,?,?,?::jsonb)",
                UUID.randomUUID(),
                event.id(),
                event.version(),
                action,
                actor,
                reason,
                json.writeValueAsString(snapshot(event)));
    }

    private static Map<String, Object> snapshot(Event event) {
        var map = new LinkedHashMap<String, Object>();
        map.put("title", event.title());
        map.put("description", event.description());
        map.put("startsAt", event.startsAt().toString());
        map.put("endsAt", event.endsAt().toString());
        map.put("location", event.location());
        map.put("organizer", event.organizer());
        map.put("capacity", event.capacity());
        map.put("status", event.status().name());
        return map;
    }

    /** Shared event payload: schedule and identity of the event only; no description or attendees. */
    private Map<String, Object> payload(Event event, String reason) {
        var map = new LinkedHashMap<String, Object>();
        map.put("eventId", event.id());
        map.put("title", event.title());
        map.put("startsAt", event.startsAt().toString());
        map.put("endsAt", event.endsAt().toString());
        map.put("location", event.location());
        map.put("capacity", event.capacity());
        map.put("status", event.status().name());
        map.put("version", event.version());
        map.put("timezone", settings.zone().getId());
        if (reason != null) map.put("reason", reason);
        return map;
    }

    // ---- RSVP ---------------------------------------------------------------------------

    /** Idempotent: answering GOING twice changes nothing and emits nothing the second time. */
    public Rsvp attend(long user, UUID id) {
        var row = lock(id);
        if (!"PUBLISHED".equals(row.get("status"))) throw status(HttpStatus.CONFLICT, "This event was cancelled");
        if (!instant(row, "starts_at").isAfter(now()))
            throw status(HttpStatus.CONFLICT, "This event has already started");
        String current = currentRsvp(id, user);
        if ("GOING".equals(current)) return rsvp(id, user);
        Integer capacity = (Integer) row.get("capacity");
        int attending = ((Number) row.get("attending")).intValue();
        if (capacity != null && attending >= capacity) throw status(HttpStatus.CONFLICT, "This event is full");
        Instant now = now();
        jdbc.update(
                "INSERT INTO event_rsvp(event_id,user_id,status,created_at,updated_at) VALUES (?,?,'GOING',?,?)"
                        + " ON CONFLICT (event_id,user_id) DO UPDATE SET status='GOING',updated_at=excluded.updated_at",
                id,
                user,
                Timestamp.from(now),
                Timestamp.from(now));
        jdbc.update("UPDATE company_event SET attending=attending+1 WHERE id=?", id);
        var result = rsvp(id, user);
        outbox.publish("company-event", id.toString(), "event.rsvp-confirmed", rsvpPayload(result, user, capacity));
        return result;
    }

    /** Idempotent: withdrawing when not attending is a no-op that still answers with the current state. */
    public Rsvp withdraw(long user, UUID id) {
        var row = lock(id);
        if (!"GOING".equals(currentRsvp(id, user))) return rsvp(id, user);
        if (!"PUBLISHED".equals(row.get("status"))) throw status(HttpStatus.CONFLICT, "This event was cancelled");
        if (!instant(row, "starts_at").isAfter(now()))
            throw status(HttpStatus.CONFLICT, "This event has already started");
        jdbc.update(
                "UPDATE event_rsvp SET status='WITHDRAWN',updated_at=? WHERE event_id=? AND user_id=?",
                Timestamp.from(now()),
                id,
                user);
        jdbc.update("UPDATE company_event SET attending=attending-1 WHERE id=?", id);
        var result = rsvp(id, user);
        outbox.publish("company-event", id.toString(), "event.rsvp-withdrawn", rsvpPayload(result, user, (Integer)
                row.get("capacity")));
        return result;
    }

    @Transactional(readOnly = true)
    public Rsvp myRsvp(long user, UUID id) {
        if (jdbc.queryForObject("SELECT count(*) FROM company_event WHERE id=?", Long.class, id) == 0)
            throw status(HttpStatus.NOT_FOUND, "Event not found");
        return rsvp(id, user);
    }

    private String currentRsvp(UUID id, long user) {
        return jdbc
                .query(
                        "SELECT status FROM event_rsvp WHERE event_id=? AND user_id=?",
                        (rs, i) -> rs.getString(1),
                        id,
                        user)
                .stream()
                .findFirst()
                .orElse(null);
    }

    private Rsvp rsvp(UUID id, long user) {
        return jdbc.queryForObject(
                "SELECT e.attending, e.capacity, r.status, r.updated_at FROM company_event e"
                        + " LEFT JOIN event_rsvp r ON r.event_id=e.id AND r.user_id=? WHERE e.id=?",
                (rs, i) -> {
                    int attending = rs.getInt(1);
                    Integer capacity = (Integer) rs.getObject(2);
                    String status = rs.getString(3);
                    Timestamp at = rs.getTimestamp(4);
                    return new Rsvp(
                            id,
                            status == null ? null : RsvpStatus.valueOf(status),
                            attending,
                            capacity == null ? null : capacity - attending,
                            at == null ? null : at.toInstant());
                },
                user,
                id);
    }

    private static Map<String, Object> rsvpPayload(Rsvp rsvp, long user, Integer capacity) {
        var map = new LinkedHashMap<String, Object>();
        map.put("eventId", rsvp.eventId());
        map.put("userId", user);
        map.put("status", rsvp.status().name());
        map.put("attending", rsvp.attending());
        map.put("capacity", capacity);
        return map;
    }

    private Event event(ResultSet rs, int row) throws SQLException {
        Integer capacity = (Integer) rs.getObject("capacity");
        int attending = rs.getInt("attending");
        var status = EventStatus.valueOf(rs.getString("status"));
        Instant startsAt = rs.getTimestamp("starts_at").toInstant();
        String mine = rs.getString("my_rsvp");
        Timestamp cancelled = rs.getTimestamp("cancelled_at");
        boolean full = capacity != null && attending >= capacity;
        return new Event(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getString("description"),
                startsAt,
                rs.getTimestamp("ends_at").toInstant(),
                rs.getString("location"),
                rs.getString("organizer"),
                capacity,
                attending,
                capacity == null ? null : capacity - attending,
                status,
                rs.getLong("version"),
                mine == null ? null : RsvpStatus.valueOf(mine),
                status == EventStatus.PUBLISHED && startsAt.isAfter(Instant.now()) && !full,
                cancelled == null ? null : cancelled.toInstant(),
                rs.getString("cancellation_reason"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
