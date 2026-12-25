package com.ems.recruitment_service.dashboard;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import com.ems.common.outbox.OutboxPublisher;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Replays published (OPEN and CLOSED) vacancies to the engagement dashboard projection
 * (docs/dashboard.md), in the same shape as the live vacancy.* events. Drafts are never
 * replayed. Referrals are personal recruitment data and are not part of the dashboard.
 */
@Service
public class DashboardFeed {
    public static final String SOURCE = "recruitment";
    public static final String REQUESTED = "dashboard.rebuild.requested";
    public static final String CONTINUE = "dashboard.replay." + SOURCE;
    static final int PAGE = 200;

    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;

    public DashboardFeed(JdbcTemplate jdbc, OutboxPublisher outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asString();
    }

    @IdempotentConsumer("recruitment.dashboard-feed")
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
                "SELECT id,version,status,title,department_id,location,employment_type,openings,closing_date"
                        + " FROM vacancy WHERE status<>'DRAFT' AND (?::uuid IS NULL OR id > ?::uuid) ORDER BY id LIMIT ?",
                after,
                after,
                PAGE);
        var items = new ArrayList<Map<String, Object>>();
        for (var row : rows) {
            var data = new LinkedHashMap<String, Object>();
            data.put("vacancyId", row.get("id"));
            data.put("version", ((Number) row.get("version")).longValue());
            data.put("status", row.get("status"));
            data.put("title", row.get("title"));
            data.put("departmentId", row.get("department_id"));
            data.put("location", row.get("location"));
            data.put("employmentType", row.get("employment_type"));
            data.put("openings", row.get("openings"));
            data.put("closingDate", row.get("closing_date").toString());
            items.add(Map.of("kind", "vacancy", "data", data));
        }
        boolean done = rows.size() < PAGE;
        String next = done ? null : rows.getLast().get("id").toString();
        long total = jdbc.queryForObject("SELECT count(*) FROM vacancy WHERE status<>'DRAFT'", Long.class);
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
