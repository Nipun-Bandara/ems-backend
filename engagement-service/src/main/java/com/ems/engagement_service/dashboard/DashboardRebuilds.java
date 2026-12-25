package com.ems.engagement_service.dashboard;

import com.ems.common.outbox.OutboxPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bootstrap and rebuild of the dashboard projection from the producers' own records. A rebuild
 * asks each producer (through the outbox, never a direct call) to replay its records in pages.
 * Progress is recorded per page; an interrupted source resumes from its last committed cursor.
 * When a source finishes, rows it did not replay and that predate the rebuild are removed, and
 * the source counts as initialized from then on.
 */
@Service
public class DashboardRebuilds {
    private static final Logger log = LoggerFactory.getLogger(DashboardRebuilds.class);
    public static final String REQUESTED = "dashboard.rebuild.requested";

    public record SourceProgress(
            String source,
            String state,
            long received,
            Long total,
            int pages,
            long removed,
            Instant lastProgressAt,
            Instant completedAt,
            boolean stalled) {}

    public record Rebuild(
            UUID id,
            String reason,
            long requestedBy,
            Instant requestedAt,
            Instant completedAt,
            List<SourceProgress> sources) {}

    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;
    private final Duration stallAfter;

    public DashboardRebuilds(
            JdbcTemplate jdbc,
            OutboxPublisher outbox,
            @Value("${ems.dashboard.rebuild-stall-after:2m}") Duration stallAfter) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.stallAfter = stallAfter;
    }

    private static ResponseStatusException status(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    /** Starts a rebuild of the given sources (all when empty). Only one rebuild runs at a time. */
    @Transactional
    public Rebuild request(long actor, Collection<String> requested, String reason) {
        var sources = new TreeSet<>(requested == null || requested.isEmpty() ? DashboardProjector.SOURCES : requested);
        if (!DashboardProjector.SOURCES.containsAll(sources))
            throw status(HttpStatus.BAD_REQUEST, "Unknown source; use " + new TreeSet<>(DashboardProjector.SOURCES));
        UUID id = UUID.randomUUID();
        // The single-active unique index turns a concurrent second request into a no-op insert.
        if (jdbc.update(
                        "INSERT INTO dashboard_rebuild(id,requested_by,reason,requested_at) VALUES (?,?,?,now())"
                                + " ON CONFLICT DO NOTHING",
                        id,
                        actor,
                        reason)
                == 0)
            throw status(HttpStatus.CONFLICT, "A dashboard rebuild is already running; resume or wait for it");
        for (String source : sources)
            jdbc.update(
                    "INSERT INTO dashboard_rebuild_source(rebuild_id,source,state) VALUES (?,?,'REQUESTED')",
                    id,
                    source);
        publish(id, sources, Map.of());
        return get(id);
    }

    /**
     * Re-asks every unfinished source to continue from its last recorded cursor. Safe to repeat:
     * a page that is delivered twice only re-applies versions the projection already holds.
     */
    @Transactional
    public Rebuild resume(UUID id) {
        Rebuild rebuild = get(id);
        if (rebuild.completedAt() != null) throw status(HttpStatus.CONFLICT, "This rebuild has already completed");
        var resume = new LinkedHashMap<String, Object>();
        var sources = new ArrayList<String>();
        for (var row : jdbc.queryForList(
                "SELECT source,received,resume_cursor FROM dashboard_rebuild_source WHERE rebuild_id=? AND state<>'COMPLETED'"
                        + " ORDER BY source",
                id)) {
            String source = (String) row.get("source");
            sources.add(source);
            var position = new LinkedHashMap<String, Object>();
            position.put("cursor", row.get("resume_cursor"));
            position.put("sent", row.get("received"));
            resume.put(source, position);
        }
        publish(id, sources, resume);
        return get(id);
    }

    private void publish(UUID id, Collection<String> sources, Map<String, Object> resume) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("rebuildId", id);
        payload.put("sources", List.copyOf(sources));
        payload.put("resume", resume);
        outbox.publish("dashboard_rebuild", id.toString(), REQUESTED, payload);
    }

    @Transactional(readOnly = true)
    public Rebuild get(UUID id) {
        var rows = jdbc.query("SELECT * FROM dashboard_rebuild WHERE id=?", (r, n) -> rebuild(r), id);
        if (rows.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Rebuild not found");
        return rows.getFirst();
    }

    @Transactional(readOnly = true)
    public List<Rebuild> recent() {
        return jdbc.query(
                "SELECT * FROM dashboard_rebuild ORDER BY requested_at DESC, id LIMIT 10", (r, n) -> rebuild(r));
    }

    private Rebuild rebuild(ResultSet r) throws SQLException {
        UUID id = r.getObject("id", UUID.class);
        Instant now = Instant.now();
        var sources = jdbc.query(
                "SELECT * FROM dashboard_rebuild_source WHERE rebuild_id=? ORDER BY source",
                (s, n) -> {
                    Instant progress = instant(s.getTimestamp("last_progress_at"));
                    String state = s.getString("state");
                    Instant reference = progress != null ? progress : instant(r.getTimestamp("requested_at"));
                    return new SourceProgress(
                            s.getString("source"),
                            state,
                            s.getLong("received"),
                            (Long) s.getObject("total"),
                            s.getInt("pages"),
                            s.getLong("removed"),
                            progress,
                            instant(s.getTimestamp("completed_at")),
                            !"COMPLETED".equals(state)
                                    && reference.plus(stallAfter).isBefore(now));
                },
                id);
        return new Rebuild(
                id,
                r.getString("reason"),
                r.getLong("requested_by"),
                instant(r.getTimestamp("requested_at")),
                instant(r.getTimestamp("completed_at")),
                sources);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    /** True when this rebuild is the running one and has not finished this source. */
    boolean running(UUID rebuild, String source) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM dashboard_rebuild b JOIN dashboard_rebuild_source s ON s.rebuild_id=b.id"
                        + " WHERE b.id=? AND s.source=? AND b.completed_at IS NULL AND s.state<>'COMPLETED')",
                Boolean.class,
                rebuild,
                source));
    }

    /** Records one page. The last page reconciles removals and marks the source initialized. */
    void progress(UUID rebuild, String source, long sent, Long total, String cursor, boolean done) {
        jdbc.update(
                "UPDATE dashboard_rebuild_source SET state='RUNNING',received=GREATEST(received,?),total=COALESCE(?,total),"
                        + "pages=pages+1,resume_cursor=COALESCE(?,resume_cursor),last_progress_at=now()"
                        + " WHERE rebuild_id=? AND source=? AND state<>'COMPLETED'",
                sent,
                total,
                cursor,
                rebuild,
                source);
        if (!done) return;
        int finished = jdbc.update(
                "UPDATE dashboard_rebuild_source SET state='COMPLETED',completed_at=now()"
                        + " WHERE rebuild_id=? AND source=? AND state<>'COMPLETED'",
                rebuild,
                source);
        if (finished == 0) return;
        // Rows projected before the rebuild started that the producer no longer has (deleted or
        // back in a private draft state). Rows written live after the request are kept.
        int removed = jdbc.update(
                "DELETE FROM dashboard_item WHERE source=? AND seen_rebuild IS DISTINCT FROM ?"
                        + " AND projected_at < (SELECT requested_at FROM dashboard_rebuild WHERE id=?)",
                source,
                rebuild,
                rebuild);
        jdbc.update(
                "UPDATE dashboard_rebuild_source SET removed=? WHERE rebuild_id=? AND source=?",
                removed,
                rebuild,
                source);
        jdbc.update(
                "UPDATE dashboard_source SET initialized_at=COALESCE(initialized_at,now()),last_completed_rebuild=?,"
                        + "last_event_at=GREATEST(COALESCE(last_event_at,'-infinity'),now()) WHERE source=?",
                rebuild,
                source);
        jdbc.update(
                "UPDATE dashboard_rebuild SET completed_at=now() WHERE id=? AND completed_at IS NULL AND NOT EXISTS"
                        + " (SELECT 1 FROM dashboard_rebuild_source WHERE rebuild_id=? AND state<>'COMPLETED')",
                rebuild,
                rebuild);
        log.info("Dashboard rebuild {} completed {}; {} stale rows removed", rebuild, source, removed);
    }

    /** Requests a bootstrap of sources that have never completed a rebuild, unless one is running. */
    @Transactional
    public Optional<Rebuild> bootstrapIfNeeded() {
        var missing = jdbc.queryForList(
                "SELECT source FROM dashboard_source WHERE initialized_at IS NULL ORDER BY source", String.class);
        if (missing.isEmpty()) return Optional.empty();
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM dashboard_rebuild WHERE completed_at IS NULL)", Boolean.class)))
            return Optional.empty();
        try {
            return Optional.of(request(0, missing, "BOOTSTRAP"));
        } catch (ResponseStatusException raced) {
            // Another instance started one between the check and the insert (a no-op insert).
            return Optional.empty();
        }
    }
}
