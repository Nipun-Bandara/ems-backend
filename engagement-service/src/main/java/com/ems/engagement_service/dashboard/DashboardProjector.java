package com.ems.engagement_service.dashboard;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies producer events to the dashboard projection. Every record carries its producer's
 * version and a write lands only if it is newer, so redelivered, duplicated and out-of-order
 * events cannot corrupt counts. The idempotent-consumer claim additionally skips exact repeats.
 */
@Service
public class DashboardProjector {
    private static final Logger log = LoggerFactory.getLogger(DashboardProjector.class);

    /** Lifecycle event types this projection consumes (bound on engagement.q). */
    public static final List<String> LIFECYCLE = List.of(
            "leave.request.changed",
            "leave.approved",
            "leave.balance.restored",
            "leave.balance.changed",
            "timesheet.submitted",
            "timesheet.decided",
            "claim.submitted",
            "claim.approved",
            "claim.rejected",
            "claim.withdrawn",
            "vacancy.opened",
            "vacancy.updated",
            "vacancy.closed");

    public static final String SNAPSHOT = "dashboard.snapshot";
    public static final String HEARTBEAT = "dashboard.heartbeat";
    public static final Set<String> SOURCES = Set.of("leave", "timesheet", "claim", "recruitment");

    record Item(
            String kind,
            String source,
            String id,
            Long owner,
            String status,
            long version,
            List<Long> reviewers,
            Map<String, Object> data) {}

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final DashboardRebuilds rebuilds;

    public DashboardProjector(JdbcTemplate jdbc, JsonMapper json, DashboardRebuilds rebuilds) {
        this.jdbc = jdbc;
        this.json = json;
        this.rebuilds = rebuilds;
    }

    // ---- entry points --------------------------------------------------------------------

    /** Heartbeats only move a timestamp forward, so they need no deduplication record. */
    @Transactional
    public void heartbeat(EventEnvelope<JsonNode> event) {
        String source =
                event.payload() == null ? null : event.payload().path("source").asString(null);
        if (source == null || !SOURCES.contains(source)) {
            log.warn("Ignoring heartbeat from unknown source {}", source);
            return;
        }
        heard(source, event.occurredAt());
    }

    @IdempotentConsumer("engagement.dashboard")
    @Transactional
    public void apply(EventEnvelope<JsonNode> event) {
        JsonNode p = Objects.requireNonNull(event.payload(), "payload");
        Instant at = Objects.requireNonNull(event.occurredAt(), "occurredAt");
        if (SNAPSHOT.equals(event.type())) {
            snapshot(p, at);
            return;
        }
        Item item = live(event.type(), p);
        heard(sourceOf(event.type()), at);
        if (item != null) upsert(item, at, null);
    }

    // ---- live events ---------------------------------------------------------------------

    private static String sourceOf(String type) {
        if (type.startsWith("leave.")) return "leave";
        if (type.startsWith("timesheet.")) return "timesheet";
        if (type.startsWith("claim.")) return "claim";
        if (type.startsWith("vacancy.")) return "recruitment";
        throw new IllegalArgumentException("Unsupported dashboard event " + type);
    }

    Item live(String type, JsonNode p) {
        return switch (type) {
            case "leave.request.changed" -> item("leave.request", p.path("request"));
            case "leave.approved", "leave.balance.restored" -> {
                // Older producers sent no request snapshot; the next versioned event or a rebuild
                // corrects the row, so skipping is safe and never invents a status.
                if (!p.has("request")) {
                    log.warn("{} without a request snapshot; waiting for a versioned event", type);
                    yield null;
                }
                yield item("leave.request", p.path("request"));
            }
            case "leave.balance.changed" -> item("leave.balance", p);
            case "timesheet.submitted" -> item("timesheet", p);
            case "timesheet.decided" -> {
                var data = new LinkedHashMap<String, Object>();
                data.put("weekStart", text(p, "weekStart"));
                yield new Item(
                        "timesheet",
                        "timesheet",
                        required(p, "sheetId"),
                        owner(p, "employeeId"),
                        required(p, "outcome"),
                        version(p),
                        List.of(),
                        data);
            }
            case "claim.submitted", "claim.approved", "claim.rejected", "claim.withdrawn" -> item("claim", p);
            case "vacancy.opened", "vacancy.updated", "vacancy.closed" -> item("vacancy", p);
            default -> throw new IllegalArgumentException("Unsupported dashboard event " + type);
        };
    }

    /** One mapping for live payloads and replayed snapshot items; only dashboard fields are kept. */
    Item item(String kind, JsonNode d) {
        if (d == null || d.isMissingNode() || d.isNull()) throw new IllegalArgumentException(kind + " data missing");
        var data = new LinkedHashMap<String, Object>();
        switch (kind) {
            case "leave.request" -> {
                String status = required(d, "status");
                for (String f : List.of("typeId", "startDate", "endDate", "dayFraction", "calculatedDays"))
                    data.put(f, text(d, f));
                List<Long> reviewers = "PENDING".equals(status) ? List.of(owner(d, "approverId")) : List.of();
                return new Item(
                        kind, "leave", required(d, "id"), owner(d, "employeeId"), status, version(d), reviewers, data);
            }
            case "leave.balance" -> {
                JsonNode b = d.path("balance");
                for (String f :
                        List.of("typeId", "typeName", "entitlement", "adjustments", "taken", "reserved", "available"))
                    data.put(f, text(b, f));
                data.put("year", b.path("year").asInt());
                return new Item(
                        kind,
                        "leave",
                        required(b, "id"),
                        owner(b, "employeeId"),
                        "ACTIVE",
                        version(d),
                        List.of(),
                        data);
            }
            case "timesheet" -> {
                data.put("weekStart", text(d, "weekStart"));
                return new Item(
                        kind,
                        "timesheet",
                        required(d, "id"),
                        owner(d, "employeeId"),
                        required(d, "status"),
                        version(d),
                        reviewers(d),
                        data);
            }
            case "claim" -> {
                data.put("currency", text(d, "currency"));
                data.put("total", text(d, "total"));
                return new Item(
                        kind,
                        "claim",
                        required(d, "id"),
                        owner(d, "employeeId"),
                        required(d, "status"),
                        version(d),
                        reviewers(d),
                        data);
            }
            case "vacancy" -> {
                String status = required(d, "status");
                // Drafts are not company-visible; they are never projected.
                if ("DRAFT".equals(status)) return null;
                for (String f : List.of("title", "closingDate", "location")) data.put(f, text(d, f));
                return new Item(
                        kind, "recruitment", required(d, "vacancyId"), null, status, version(d), List.of(), data);
            }
            default -> throw new IllegalArgumentException("Unsupported dashboard item kind " + kind);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asString();
    }

    private static String required(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static long owner(JsonNode node, String field) {
        long value = node.path(field).asLong(0);
        if (value <= 0) throw new IllegalArgumentException(field + " must be a positive user id");
        return value;
    }

    private static long version(JsonNode node) {
        JsonNode value = node.path("version");
        if (!value.isIntegralNumber() || value.asLong() < 0)
            throw new IllegalArgumentException("version must be a non-negative integer");
        return value.asLong();
    }

    private static List<Long> reviewers(JsonNode node) {
        var ids = new ArrayList<Long>();
        for (JsonNode id : node.path("reviewerIds")) if (id.asLong(0) > 0) ids.add(id.asLong());
        return ids;
    }

    // ---- storage -------------------------------------------------------------------------

    /**
     * Newer versions replace the row. A rebuild snapshot of the same version refreshes reviewers
     * (they can change without the record changing) and marks the row as seen by that rebuild.
     */
    void upsert(Item item, Instant at, UUID rebuild) {
        if (item == null) return;
        String reviewers =
                item.reviewers().stream().distinct().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
        int changed = jdbc.update(
                "INSERT INTO dashboard_item(kind,item_id,source,owner_user_id,status,version,reviewer_ids,data,"
                        + "source_updated_at,projected_at,seen_rebuild) VALUES (?,?,?,?,?,?,?::bigint[],?::jsonb,?,now(),?)"
                        + " ON CONFLICT (kind,item_id) DO UPDATE SET status=excluded.status,version=excluded.version,"
                        + " reviewer_ids=excluded.reviewer_ids,data=excluded.data,source_updated_at=excluded.source_updated_at,"
                        + " projected_at=now(),seen_rebuild=COALESCE(excluded.seen_rebuild,dashboard_item.seen_rebuild)"
                        + " WHERE dashboard_item.version < excluded.version"
                        + " OR (excluded.seen_rebuild IS NOT NULL AND dashboard_item.version = excluded.version)",
                item.kind(),
                item.id(),
                item.source(),
                item.owner(),
                item.status(),
                item.version(),
                reviewers,
                json.writeValueAsString(item.data()),
                Timestamp.from(at),
                rebuild);
        if (changed == 0 && rebuild != null)
            jdbc.update(
                    "UPDATE dashboard_item SET seen_rebuild=? WHERE kind=? AND item_id=?",
                    rebuild,
                    item.kind(),
                    item.id());
        if (changed > 0)
            jdbc.update(
                    "UPDATE dashboard_source SET last_event_at=GREATEST(COALESCE(last_event_at,'-infinity'),?) WHERE source=?",
                    Timestamp.from(at),
                    item.source());
    }

    void heard(String source, Instant at) {
        jdbc.update(
                "UPDATE dashboard_source SET last_heard_at=GREATEST(COALESCE(last_heard_at,'-infinity'),?) WHERE source=?",
                Timestamp.from(at),
                source);
    }

    // ---- rebuild pages -------------------------------------------------------------------

    private void snapshot(JsonNode p, Instant at) {
        String source = required(p, "source");
        if (!SOURCES.contains(source)) throw new IllegalArgumentException("Unknown dashboard source " + source);
        UUID rebuild = UUID.fromString(required(p, "rebuildId"));
        heard(source, at);
        // Rows are marked as seen only for the rebuild that is currently running for this source,
        // so a late page of an older rebuild cannot protect a row from reconciliation.
        boolean active = rebuilds.running(rebuild, source);
        for (JsonNode entry : p.path("items")) {
            Item item = item(required(entry, "kind"), entry.path("data"));
            if (item != null && !item.source().equals(source))
                throw new IllegalArgumentException("Item kind " + item.kind() + " does not belong to " + source);
            upsert(item, at, active ? rebuild : null);
        }
        if (active)
            rebuilds.progress(
                    rebuild,
                    source,
                    p.path("sent").asLong(0),
                    p.path("total").isIntegralNumber() ? p.path("total").asLong() : null,
                    text(p, "cursor"),
                    p.path("done").asBoolean(false));
    }
}
