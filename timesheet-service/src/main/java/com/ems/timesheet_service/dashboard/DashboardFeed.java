package com.ems.timesheet_service.dashboard;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import com.ems.common.outbox.OutboxPublisher;
import com.ems.timesheet_service.ReviewScope;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Replays submitted and decided timesheets to the engagement dashboard projection
 * (docs/dashboard.md). Drafts are private to their owner and are never replayed. Each page and
 * its continuation commit together, so a crash resumes from the last committed cursor.
 */
@Service
public class DashboardFeed {
    public static final String SOURCE = "timesheet";
    public static final String REQUESTED = "dashboard.rebuild.requested";
    public static final String CONTINUE = "dashboard.replay." + SOURCE;
    static final int PAGE = 200;

    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;
    private final ReviewScope scope;

    public DashboardFeed(JdbcTemplate jdbc, OutboxPublisher outbox, ReviewScope scope) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.scope = scope;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asString();
    }

    private static String instant(Timestamp value) {
        return value == null ? null : value.toInstant().toString();
    }

    @IdempotentConsumer("timesheet.dashboard-feed")
    @Transactional
    public void handle(EventEnvelope<JsonNode> event) {
        JsonNode p = Objects.requireNonNull(event.payload());
        UUID rebuild = UUID.fromString(p.path("rebuildId").asString());
        if (REQUESTED.equals(event.type())) {
            boolean mine = false;
            for (JsonNode source : p.path("sources")) mine |= SOURCE.equals(source.asString());
            if (!mine) return;
            JsonNode resume = p.path("resume").path(SOURCE);
            page(rebuild, text(resume.path("cursor")), resume.path("sent").asLong(0));
        } else if (CONTINUE.equals(event.type())) {
            page(rebuild, text(p.path("cursor")), p.path("sent").asLong(0));
        }
    }

    void page(UUID rebuild, String cursor, long sent) {
        UUID after = cursor == null || cursor.isEmpty() ? null : UUID.fromString(cursor);
        var rows = jdbc.queryForList(
                "SELECT id,employee_id,week_start,status,version,updated_at,submitted_at,reviewed_at FROM timesheet"
                        + " WHERE status<>'DRAFT' AND (?::uuid IS NULL OR id > ?::uuid) ORDER BY id LIMIT ?",
                after,
                after,
                PAGE);
        var items = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            long employee = ((Number) row.get("employee_id")).longValue();
            var data = new LinkedHashMap<String, Object>();
            data.put("id", row.get("id"));
            data.put("employeeId", employee);
            data.put("weekStart", row.get("week_start").toString());
            data.put("status", row.get("status"));
            data.put("version", ((Number) row.get("version")).longValue());
            data.put("updatedAt", instant((Timestamp) row.get("updated_at")));
            data.put("submittedAt", instant((Timestamp) row.get("submitted_at")));
            data.put("reviewedAt", instant((Timestamp) row.get("reviewed_at")));
            data.put("reviewerIds", "SUBMITTED".equals(row.get("status")) ? scope.reviewers(employee) : List.of());
            items.add(Map.of("kind", "timesheet", "data", data));
        }
        boolean done = rows.size() < PAGE;
        String next = done ? null : rows.getLast().get("id").toString();
        long total = jdbc.queryForObject("SELECT count(*) FROM timesheet WHERE status<>'DRAFT'", Long.class);
        var snapshot = new LinkedHashMap<String, Object>();
        snapshot.put("rebuildId", rebuild);
        snapshot.put("source", SOURCE);
        snapshot.put("items", items);
        snapshot.put("cursor", next);
        snapshot.put("sent", sent + items.size());
        snapshot.put("total", total);
        snapshot.put("done", done);
        outbox.publish("dashboard_feed", rebuild.toString(), "dashboard.snapshot", snapshot);
        if (!done) {
            var continuation = new LinkedHashMap<String, Object>();
            continuation.put("rebuildId", rebuild);
            continuation.put("cursor", next);
            continuation.put("sent", sent + items.size());
            outbox.publish("dashboard_feed", rebuild.toString(), CONTINUE, continuation);
        }
    }
}
