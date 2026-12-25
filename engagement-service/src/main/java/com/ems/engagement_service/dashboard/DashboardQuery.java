package com.ems.engagement_service.dashboard;

import static com.ems.engagement_service.dashboard.DashboardModels.*;

import com.ems.engagement_service.EngagementSettings;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds one user's dashboard from local tables only: the projection plus engagement's own
 * events and goals. No producer is called, so one producer being down cannot fail the read.
 * Every owned query filters by the caller; review counts use the producer-supplied reviewer list.
 */
@Service
public class DashboardQuery {
    private final JdbcTemplate jdbc;
    private final EngagementSettings settings;
    private final Duration staleAfter;

    public DashboardQuery(
            JdbcTemplate jdbc,
            EngagementSettings settings,
            @Value("${ems.dashboard.stale-after:3m}") Duration staleAfter) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.staleAfter = staleAfter;
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static int count(Number value) {
        return value == null ? 0 : value.intValue();
    }

    /** A consistent snapshot of every table the dashboard reads. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard forUser(long user) {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(settings.zone());
        var sources = freshness(now);
        var bySource = new HashMap<String, Freshness>();
        sources.forEach(s -> bySource.put(s.source(), s));
        boolean leave = usable(bySource.get("leave"));
        boolean timesheet = usable(bySource.get("timesheet"));
        boolean claim = usable(bySource.get("claim"));
        boolean recruitment = usable(bySource.get("recruitment"));
        return new Dashboard(
                now,
                settings.zone().getId(),
                today,
                sources,
                leave ? leave(user, today) : null,
                timesheet ? timesheets(user) : null,
                claim ? claims(user) : null,
                new ReviewCard(
                        leave ? reviews(user, "leave.request", "PENDING") : null,
                        timesheet ? reviews(user, "timesheet", "SUBMITTED") : null,
                        claim ? reviews(user, "claim", "SUBMITTED") : null),
                recruitment ? vacancies(today) : null,
                events(user, now),
                goals(user, today));
    }

    /** Values exist once a rebuild completed, even while stale or rebuilding (flagged, not hidden). */
    private static boolean usable(Freshness freshness) {
        return freshness != null && freshness.initializedAt() != null;
    }

    List<Freshness> freshness(Instant now) {
        return jdbc.query(
                "SELECT s.*, r.received, r.total, r.rebuild_id IS NOT NULL AS rebuilding FROM dashboard_source s"
                        + " LEFT JOIN (SELECT rs.* FROM dashboard_rebuild_source rs JOIN dashboard_rebuild b ON b.id=rs.rebuild_id"
                        + "  WHERE b.completed_at IS NULL AND rs.state<>'COMPLETED') r ON r.source=s.source"
                        + " ORDER BY s.source",
                (r, n) -> {
                    Instant heard = instant(r.getTimestamp("last_heard_at"));
                    Instant initialized = instant(r.getTimestamp("initialized_at"));
                    boolean rebuilding = r.getBoolean("rebuilding");
                    SourceStatus status;
                    if (initialized == null) status = rebuilding ? SourceStatus.REBUILDING : SourceStatus.UNINITIALIZED;
                    else if (heard == null || heard.plus(staleAfter).isBefore(now)) status = SourceStatus.STALE;
                    else if (rebuilding) status = SourceStatus.REBUILDING;
                    else status = SourceStatus.FRESH;
                    return new Freshness(
                            r.getString("source"),
                            status,
                            heard,
                            instant(r.getTimestamp("last_event_at")),
                            initialized,
                            rebuilding ? new Progress(r.getLong("received"), (Long) r.getObject("total")) : null);
                });
    }

    private LeaveCard leave(long user, LocalDate today) {
        int year = today.getYear();
        var balances = jdbc
                .query(
                        "SELECT data FROM dashboard_item WHERE kind='leave.balance' AND owner_user_id=? AND (data->>'year')::int=?"
                                + " ORDER BY data->>'typeName', item_id",
                        (r, n) -> r.getString(1),
                        user,
                        year)
                .stream()
                .map(this::balance)
                .toList();
        var counts = jdbc.queryForMap(
                "SELECT count(*) FILTER (WHERE status='PENDING') pending,"
                        + " count(*) FILTER (WHERE status='APPROVAL_IN_PROGRESS') finalizing,"
                        + " count(*) FILTER (WHERE status='APPROVED' AND (data->>'endDate')::date >= ?) upcoming"
                        + " FROM dashboard_item WHERE kind='leave.request' AND owner_user_id=?",
                Date.valueOf(today),
                user);
        var next = jdbc.query(
                "SELECT (data->>'startDate')::date s, (data->>'endDate')::date e FROM dashboard_item"
                        + " WHERE kind='leave.request' AND owner_user_id=? AND status='APPROVED' AND (data->>'endDate')::date >= ?"
                        + " ORDER BY (data->>'startDate')::date, item_id LIMIT 1",
                (r, n) -> new LeavePeriod(
                        r.getDate("s").toLocalDate(), r.getDate("e").toLocalDate()),
                user,
                Date.valueOf(today));
        return new LeaveCard(
                year,
                balances,
                count((Number) counts.get("pending")),
                count((Number) counts.get("finalizing")),
                count((Number) counts.get("upcoming")),
                next.isEmpty() ? null : next.getFirst());
    }

    private Balance balance(String data) {
        var node = tools.jackson.databind.json.JsonMapper.shared().readTree(data);
        return new Balance(
                node.path("typeId").asString(),
                node.path("typeName").asString(),
                node.path("year").asInt(),
                node.path("entitlement").asString(),
                node.path("adjustments").asString(),
                node.path("taken").asString(),
                node.path("reserved").asString(),
                node.path("available").asString());
    }

    private TimesheetCard timesheets(long user) {
        var counts = jdbc.queryForMap(
                "SELECT count(*) FILTER (WHERE status='SUBMITTED') submitted, count(*) FILTER (WHERE status='REJECTED') returned"
                        + " FROM dashboard_item WHERE kind='timesheet' AND owner_user_id=?",
                user);
        return new TimesheetCard(count((Number) counts.get("submitted")), count((Number) counts.get("returned")));
    }

    private ClaimCard claims(long user) {
        var totals = jdbc.query(
                "SELECT data->>'currency' currency, sum((data->>'total')::numeric) total, count(*) n FROM dashboard_item"
                        + " WHERE kind='claim' AND owner_user_id=? AND status='SUBMITTED' GROUP BY 1 ORDER BY 1",
                (r, n) -> new Object[] {r.getString("currency"), r.getBigDecimal("total"), r.getInt("n")},
                user);
        int submitted = totals.stream().mapToInt(t -> (Integer) t[2]).sum();
        return new ClaimCard(
                submitted,
                totals.stream()
                        .map(t -> new Amount(
                                (String) t[0],
                                ((java.math.BigDecimal) t[1]).setScale(2).toPlainString()))
                        .toList());
    }

    /** Items the producer says the caller may review, never the caller's own. */
    private int reviews(long user, String kind, String status) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM dashboard_item WHERE kind=? AND status=? AND reviewer_ids @> ARRAY[?]::bigint[]"
                        + " AND owner_user_id<>?",
                Integer.class,
                kind,
                status,
                user,
                user);
    }

    private VacancyCard vacancies(LocalDate today) {
        return new VacancyCard(jdbc.queryForObject(
                "SELECT count(*) FROM dashboard_item WHERE kind='vacancy' AND status='OPEN'"
                        + " AND (data->>'closingDate')::date >= ?",
                Integer.class,
                Date.valueOf(today)));
    }

    /** Published events that have not ended and start within 30 days. */
    private EventCard events(long user, Instant now) {
        Timestamp from = Timestamp.from(now), to = Timestamp.from(now.plus(Duration.ofDays(30)));
        var counts = jdbc.queryForMap(
                "SELECT count(*) upcoming, count(r.user_id) going FROM company_event e"
                        + " LEFT JOIN event_rsvp r ON r.event_id=e.id AND r.user_id=? AND r.status='GOING'"
                        + " WHERE e.status='PUBLISHED' AND e.ends_at > ? AND e.starts_at < ?",
                user,
                from,
                to);
        var next = jdbc.query(
                "SELECT e.id,e.title,e.starts_at,e.ends_at,e.location,r.user_id IS NOT NULL going FROM company_event e"
                        + " LEFT JOIN event_rsvp r ON r.event_id=e.id AND r.user_id=? AND r.status='GOING'"
                        + " WHERE e.status='PUBLISHED' AND e.ends_at > ? AND e.starts_at < ? ORDER BY e.starts_at, e.id LIMIT 3",
                (r, n) -> new UpcomingEvent(
                        r.getObject("id", UUID.class),
                        r.getString("title"),
                        instant(r.getTimestamp("starts_at")),
                        instant(r.getTimestamp("ends_at")),
                        r.getString("location"),
                        r.getBoolean("going")),
                user,
                from,
                to);
        return new EventCard(count((Number) counts.get("upcoming")), count((Number) counts.get("going")), next);
    }

    private GoalCard goals(long user, LocalDate today) {
        Date day = Date.valueOf(today);
        var goals = jdbc.queryForMap(
                "SELECT count(*) FILTER (WHERE status='ACTIVE') active,"
                        + " count(*) FILTER (WHERE status='ACTIVE' AND target_date < ?) overdue FROM goal WHERE owner_user_id=?",
                day,
                user);
        var todos = jdbc.queryForMap(
                "SELECT count(*) FILTER (WHERE NOT completed) open,"
                        + " count(*) FILTER (WHERE NOT completed AND due_date < ?) overdue,"
                        + " count(*) FILTER (WHERE NOT completed AND due_date = ?) today FROM todo WHERE owner_user_id=?",
                day,
                day,
                user);
        return new GoalCard(
                count((Number) goals.get("active")),
                count((Number) goals.get("overdue")),
                count((Number) todos.get("open")),
                count((Number) todos.get("overdue")),
                count((Number) todos.get("today")));
    }
}
