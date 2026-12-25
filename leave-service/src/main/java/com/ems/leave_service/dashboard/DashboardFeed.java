package com.ems.leave_service.dashboard;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import com.ems.common.outbox.OutboxPublisher;
import com.ems.leave_service.balance.LeaveBalanceService;
import com.ems.leave_service.request.LeaveRequestService;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Replays leave records to the engagement dashboard projection (docs/dashboard.md). A rebuild
 * request starts a chain of pages: each page is published with the next continuation in one
 * transaction, so a crash resumes from the last committed cursor and duplicates are harmless
 * (the projection keeps the highest record version). Balances are replayed first, then requests.
 */
@Service
public class DashboardFeed {
    public static final String SOURCE = "leave";
    public static final String REQUESTED = "dashboard.rebuild.requested";
    public static final String CONTINUE = "dashboard.replay." + SOURCE;
    static final int PAGE = 200;

    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;
    private final LeaveBalanceService balances;
    private final LeaveRequestService requests;

    public DashboardFeed(
            JdbcTemplate jdbc, OutboxPublisher outbox, LeaveBalanceService balances, LeaveRequestService requests) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.balances = balances;
        this.requests = requests;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asString();
    }

    @IdempotentConsumer("leave.dashboard-feed")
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

    /** Cursor "B:&lt;entitlementId&gt;" or "R:&lt;requestId&gt;" (empty id = start of that phase). */
    void page(UUID rebuild, String cursor, long sent) {
        String phase = cursor == null ? "B" : cursor.substring(0, 1);
        String afterText = cursor == null || cursor.length() <= 2 ? null : cursor.substring(2);
        UUID after = afterText == null ? null : UUID.fromString(afterText);
        String table = phase.equals("B") ? "leave_entitlement" : "leave_request";
        List<UUID> ids = jdbc.query(
                "SELECT id FROM " + table + " WHERE ?::uuid IS NULL OR id > ?::uuid ORDER BY id LIMIT ?",
                (r, n) -> r.getObject(1, UUID.class),
                after,
                after,
                PAGE);
        var items = new ArrayList<Map<String, Object>>();
        for (UUID id : ids)
            items.add(
                    phase.equals("B")
                            ? Map.of("kind", "leave.balance", "data", balances.snapshot(id))
                            : Map.of("kind", "leave.request", "data", requests.load(id, false)));
        String next;
        boolean done = false;
        if (ids.size() == PAGE) next = phase + ":" + ids.getLast();
        else if (phase.equals("B")) next = "R:";
        else {
            next = null;
            done = true;
        }
        long total = jdbc.queryForObject(
                "SELECT (SELECT count(*) FROM leave_entitlement) + (SELECT count(*) FROM leave_request)", Long.class);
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
