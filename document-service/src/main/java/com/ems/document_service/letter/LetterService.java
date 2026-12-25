package com.ems.document_service.letter;

import com.ems.common.outbox.OutboxPublisher;
import com.ems.document_service.document.DocumentService.Actor;
import com.ems.document_service.employee.EmployeeProjection;
import com.ems.document_service.letter.LetterFacts.Snapshot;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Letter requests and their HR review. Every operation that names a request id checks who is
 * asking: the owner, or HR_MANAGER / SYSTEM_ADMIN for review. Anyone else gets 404, exactly as
 * for an id that does not exist. Status changes are compare-and-set on (status, version) and
 * each one appends to the immutable history, so two reviewers cannot record contradictory
 * decisions.
 */
@Service
public class LetterService {
    public record TemplateRef(UUID id, int version, String title) {}

    public record HistoryEntry(
            long id, LetterStatus fromStatus, LetterStatus toStatus, long actorUserId, String reason, Instant at) {}

    public record LetterRequest(
            UUID id,
            long ownerUserId,
            LetterType type,
            String purpose,
            String recipient,
            LetterStatus status,
            long version,
            TemplateRef template,
            Snapshot requestedFacts,
            List<String> missingFacts,
            Snapshot approvedFacts,
            String rejectionReason,
            Long decidedBy,
            Instant decidedAt,
            Instant createdAt,
            Instant updatedAt,
            List<HistoryEntry> history) {}

    public record LetterPage(List<LetterRequest> items, int page, int limit, long total, boolean hasNext) {}

    public record TypeInfo(LetterType type, String label, Integer templateVersion, List<String> requiredFacts) {}

    public record Permissions(boolean requester, boolean reviewer, List<TypeInfo> types) {}

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final LetterTemplates templates;
    private final EmployeeProjection employees;
    private final OutboxPublisher outbox;

    public LetterService(
            JdbcTemplate jdbc,
            JsonMapper json,
            LetterTemplates templates,
            EmployeeProjection employees,
            OutboxPublisher outbox) {
        this.jdbc = jdbc;
        this.json = json;
        this.templates = templates;
        this.employees = employees;
        this.outbox = outbox;
    }

    // ---- requester ------------------------------------------------------------------------

    public Permissions permissions(Actor actor) {
        var types = Arrays.stream(LetterType.values())
                .map(t -> {
                    var template = templates.current(t);
                    return new TypeInfo(
                            t,
                            t.label(),
                            template.map(LetterTemplates.Template::version).orElse(null),
                            template.map(x -> x.placeholders().stream()
                                            .filter(LetterFacts::employmentFact)
                                            .toList())
                                    .orElse(List.of()));
                })
                .toList();
        return new Permissions(employees.isActiveEmployee(actor.userId()), actor.privileged(), types);
    }

    @Transactional
    public LetterRequest create(Actor actor, LetterType type, String purpose, String recipient) {
        if (type == null) throw bad("Choose a letter type");
        String cleanPurpose = text(purpose, "Purpose", 3, 500);
        String cleanRecipient = text(recipient, "Recipient", 2, 300);
        // Requests come only from employees the source services have verified.
        if (!employees.isActiveEmployee(actor.userId()))
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Your employment record is not available to the document service yet. Please contact HR.");
        var template = templates
                .current(type)
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.CONFLICT, "Letters of this type are not available yet"));
        Snapshot snapshot =
                LetterFacts.snapshot(employees.find(actor.userId()), template.placeholders(), Instant.now());
        UUID id = UUID.randomUUID();
        try {
            jdbc.update(
                    "INSERT INTO letter_request(id,owner_user_id,letter_type,purpose,recipient,template_id,status,requested_facts,missing_facts)"
                            + " VALUES (?,?,?,?,?,?,'REQUESTED',?::jsonb,?)",
                    ps -> {
                        ps.setObject(1, id);
                        ps.setLong(2, actor.userId());
                        ps.setString(3, type.name());
                        ps.setString(4, cleanPurpose);
                        ps.setString(5, cleanRecipient);
                        ps.setObject(6, template.id());
                        ps.setString(7, json.writeValueAsString(snapshot));
                        ps.setArray(
                                8,
                                ps.getConnection()
                                        .createArrayOf(
                                                "text", snapshot.missing().toArray()));
                    });
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "You already have an open request for this letter type");
        }
        history(id, null, LetterStatus.REQUESTED, actor.userId(), null);
        var created = load(id).orElseThrow();
        var payload = event(created);
        payload.put("missingFactCount", snapshot.missing().size());
        payload.put("reviewerIds", reviewers(actor.userId()));
        outbox.publish("letter-request", id.toString(), "letter.requested", payload);
        return withHistory(created);
    }

    public LetterPage mine(Actor actor, int page, int limit) {
        return page("WHERE owner_user_id=?", new Object[] {actor.userId()}, page, limit, "created_at DESC, id DESC");
    }

    public LetterRequest detail(Actor actor, UUID id) {
        return withHistory(readable(actor, id));
    }

    @Transactional
    public LetterRequest cancel(Actor actor, UUID id, long version) {
        LetterRequest r = lock(id);
        if (r.ownerUserId() != actor.userId()) throw notFound();
        if (!r.status().ownerCancellable())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This request can no longer be cancelled");
        move(r, version, LetterStatus.CANCELLED, actor.userId(), null, "");
        var done = load(id).orElseThrow();
        var payload = event(done);
        payload.put("previousStatus", r.status().name());
        outbox.publish("letter-request", id.toString(), "letter.cancelled", payload);
        return withHistory(done);
    }

    // ---- reviewer -------------------------------------------------------------------------

    public LetterPage reviewQueue(Actor actor, LetterStatus status, int page, int limit) {
        requireReviewer(actor);
        LetterStatus s = status == null ? LetterStatus.REQUESTED : status;
        return page("WHERE status=?", new Object[] {s.name()}, page, limit, "created_at, id");
    }

    @Transactional
    public LetterRequest approve(Actor actor, UUID id, long version) {
        requireReviewer(actor);
        LetterRequest r = reviewable(actor, id, version);
        var template = templates.get(r.template().id());
        // Facts are re-read at approval: what HR approves is current, and still never invented.
        Snapshot approved =
                LetterFacts.snapshot(employees.find(r.ownerUserId()), template.placeholders(), Instant.now());
        if (!approved.missing().isEmpty())
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Required employment facts are missing: "
                            + String.join(
                                    ", ",
                                    approved.missing().stream()
                                            .map(LetterFacts::label)
                                            .toList())
                            + ". Reject the request with a reason, or approve once the source record is complete.");
        move(
                r,
                version,
                LetterStatus.APPROVED_FOR_GENERATION,
                actor.userId(),
                null,
                ",approved_facts=?::jsonb",
                json.writeValueAsString(approved));
        return reviewed(id, "APPROVED");
    }

    @Transactional
    public LetterRequest reject(Actor actor, UUID id, long version, String reason) {
        requireReviewer(actor);
        String clean = text(reason, "A rejection reason", 3, 500);
        LetterRequest r = reviewable(actor, id, version);
        move(r, version, LetterStatus.REJECTED, actor.userId(), clean, ",rejection_reason=?", clean);
        return reviewed(id, "REJECTED");
    }

    @Transactional
    public void reviewer(long userId, boolean active, Instant asOf) {
        if (asOf.isAfter(Instant.now().plusSeconds(60))) throw bad("asOf cannot be in the future");
        jdbc.update(
                "INSERT INTO letter_reviewer(user_id,active,as_of) VALUES (?,?,?) ON CONFLICT(user_id) DO UPDATE"
                        + " SET active=excluded.active, as_of=excluded.as_of WHERE letter_reviewer.as_of<excluded.as_of",
                userId,
                active,
                Timestamp.from(asOf));
    }

    // ---- internals --------------------------------------------------------------------------

    private LetterRequest reviewed(UUID id, String outcome) {
        var done = load(id).orElseThrow();
        var payload = event(done);
        payload.put("outcome", outcome);
        outbox.publish("letter-request", id.toString(), "letter.reviewed", payload);
        return withHistory(done);
    }

    private LetterRequest reviewable(Actor actor, UUID id, long version) {
        LetterRequest r = lock(id);
        if (r.ownerUserId() == actor.userId())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot review your own request");
        if (r.status() != LetterStatus.REQUESTED)
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "This request was already "
                            + r.status().name().toLowerCase(Locale.ROOT).replace('_', ' '));
        return r;
    }

    /** Compare-and-set on status and version; appends history in the same transaction. */
    private void move(
            LetterRequest r,
            long version,
            LetterStatus to,
            long actor,
            String reason,
            String extraSet,
            Object... extra) {
        if (!r.status().canMoveTo(to)) throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid status change");
        boolean decision = to == LetterStatus.APPROVED_FOR_GENERATION || to == LetterStatus.REJECTED;
        var args = new ArrayList<Object>();
        args.add(to.name());
        args.addAll(Arrays.asList(extra));
        if (decision) args.add(actor);
        args.add(r.id());
        args.add(r.status().name());
        args.add(version);
        int n = jdbc.update(
                "UPDATE letter_request SET status=?" + extraSet
                        + (decision ? ",decided_by=?,decided_at=now()" : "")
                        + ",version=version+1,updated_at=now() WHERE id=? AND status=? AND version=?",
                args.toArray());
        if (n != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The request was changed; reload and try again");
        history(r.id(), r.status(), to, actor, reason);
    }

    private void history(UUID id, LetterStatus from, LetterStatus to, long actor, String reason) {
        jdbc.update(
                "INSERT INTO letter_request_history(request_id,from_status,to_status,actor_user_id,reason) VALUES (?,?,?,?,?)",
                id,
                from == null ? null : from.name(),
                to.name(),
                actor,
                reason);
    }

    private List<Long> reviewers(long owner) {
        return jdbc.queryForList(
                "SELECT user_id FROM letter_reviewer WHERE active AND user_id<>? ORDER BY user_id LIMIT 500",
                Long.class,
                owner);
    }

    private Map<String, Object> event(LetterRequest r) {
        // Ids and status only: purpose, recipient and facts stay in this service.
        var p = new LinkedHashMap<String, Object>();
        p.put("requestId", r.id().toString());
        p.put("employeeId", r.ownerUserId());
        p.put("letterType", r.type().name());
        p.put("status", r.status().name());
        p.put("version", r.version());
        return p;
    }

    private LetterRequest readable(Actor actor, UUID id) {
        var r = load(id).orElseThrow(LetterService::notFound);
        if (r.ownerUserId() != actor.userId() && !actor.privileged()) throw notFound();
        return r;
    }

    private LetterRequest lock(UUID id) {
        return jdbc.query("SELECT * FROM letter_request WHERE id=? FOR UPDATE", this::map, id).stream()
                .findFirst()
                .orElseThrow(LetterService::notFound);
    }

    private Optional<LetterRequest> load(UUID id) {
        return jdbc.query("SELECT * FROM letter_request WHERE id=?", this::map, id).stream()
                .findFirst();
    }

    private LetterPage page(String where, Object[] args, int page, int limit, String order) {
        if (page < 0 || page > 10_000 || limit < 1 || limit > 100) throw bad("page must be 0-10000 and limit 1-100");
        long total = jdbc.queryForObject("SELECT count(*) FROM letter_request " + where, Long.class, args);
        var all = new ArrayList<>(Arrays.asList(args));
        all.add(limit);
        all.add((long) page * limit);
        var items = jdbc.query(
                "SELECT * FROM letter_request " + where + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                this::map,
                all.toArray());
        return new LetterPage(items, page, limit, total, (long) (page + 1) * limit < total);
    }

    private LetterRequest withHistory(LetterRequest r) {
        var history = jdbc.query(
                "SELECT * FROM letter_request_history WHERE request_id=? ORDER BY at, id",
                (rs, n) -> new HistoryEntry(
                        rs.getLong("id"),
                        rs.getString("from_status") == null ? null : LetterStatus.valueOf(rs.getString("from_status")),
                        LetterStatus.valueOf(rs.getString("to_status")),
                        rs.getLong("actor_user_id"),
                        rs.getString("reason"),
                        rs.getTimestamp("at").toInstant()),
                r.id());
        return new LetterRequest(
                r.id(),
                r.ownerUserId(),
                r.type(),
                r.purpose(),
                r.recipient(),
                r.status(),
                r.version(),
                r.template(),
                r.requestedFacts(),
                r.missingFacts(),
                r.approvedFacts(),
                r.rejectionReason(),
                r.decidedBy(),
                r.decidedAt(),
                r.createdAt(),
                r.updatedAt(),
                history);
    }

    private LetterRequest map(ResultSet r, int n) throws SQLException {
        var template = templates.get(r.getObject("template_id", UUID.class));
        String approved = r.getString("approved_facts");
        Timestamp decided = r.getTimestamp("decided_at");
        return new LetterRequest(
                r.getObject("id", UUID.class),
                r.getLong("owner_user_id"),
                LetterType.valueOf(r.getString("letter_type")),
                r.getString("purpose"),
                r.getString("recipient"),
                LetterStatus.valueOf(r.getString("status")),
                r.getLong("version"),
                new TemplateRef(template.id(), template.version(), template.title()),
                json.readValue(r.getString("requested_facts"), Snapshot.class),
                List.of((String[]) r.getArray("missing_facts").getArray()),
                approved == null ? null : json.readValue(approved, Snapshot.class),
                r.getString("rejection_reason"),
                (Long) r.getObject("decided_by"),
                decided == null ? null : decided.toInstant(),
                r.getTimestamp("created_at").toInstant(),
                r.getTimestamp("updated_at").toInstant(),
                null);
    }

    private static void requireReviewer(Actor actor) {
        if (!actor.privileged()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
    }

    private static String text(String value, String name, int min, int max) {
        if (value == null) throw bad(name + " is required");
        String v = value.replaceAll("\\p{Cntrl}", " ").strip();
        if (v.length() < min || v.length() > max) throw bad(name + " must be " + min + "-" + max + " characters");
        return v;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Letter request not found");
    }
}
