package com.ems.engagement_service;

import static com.ems.engagement_service.LegacyImport.*;

import com.ems.common.outbox.OutboxPublisher;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * All-or-nothing import. Per-record deduplication: the (owner, kind, localId) mapping row is
 * claimed with ON CONFLICT DO NOTHING before the record is inserted, so a retry or a
 * concurrent duplicate request reuses the first id instead of creating a copy.
 */
@Service
public class LegacyImportService {
    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;
    private final EngagementSettings settings;

    public LegacyImportService(JdbcTemplate jdbc, OutboxPublisher outbox, EngagementSettings settings) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.settings = settings;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private void checkDate(LocalDate date, String field) {
        if (date == null) return;
        LocalDate latest = LocalDate.now(settings.zone()).plusYears(PersonalService.MAX_YEARS_AHEAD);
        if (date.isBefore(PersonalService.EARLIEST) || date.isAfter(latest))
            throw bad(field + " must be between 2000-01-01 and ten years from today");
    }

    /** Returns the existing target id, or null after claiming the key for {@code fresh}. */
    private UUID claim(long owner, String kind, String localId, UUID fresh, UUID importId, Instant now) {
        int claimed = jdbc.update(
                "INSERT INTO legacy_import_record(owner_user_id,kind,local_id,target_id,import_id,imported_at)"
                        + " VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                owner,
                kind,
                localId,
                fresh,
                importId,
                Timestamp.from(now));
        if (claimed == 1) return null;
        return jdbc.queryForObject(
                "SELECT target_id FROM legacy_import_record WHERE owner_user_id=? AND kind=? AND local_id=?",
                UUID.class,
                owner,
                kind,
                localId);
    }

    @Transactional
    public Result importRecords(long owner, Request request) {
        var seen = new HashSet<String>();
        for (var goal : request.goals()) {
            if (!seen.add("G" + goal.localId())) throw bad("Duplicate goal localId " + goal.localId());
            checkDate(goal.targetDate(), "targetDate");
        }
        for (var todo : request.todos()) {
            if (!seen.add("T" + todo.localId())) throw bad("Duplicate todo localId " + todo.localId());
            checkDate(todo.dueDate(), "dueDate");
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var goalIds = new HashMap<String, UUID>();
        var goals = new ArrayList<Mapping>();
        int created = 0;
        for (var goal : request.goals()) {
            UUID fresh = UUID.randomUUID();
            UUID existing = claim(owner, "GOAL", goal.localId(), fresh, request.importId(), now);
            if (existing == null) {
                var status = goal.status() == null ? Personal.GoalStatus.ACTIVE : goal.status();
                boolean done = status == Personal.GoalStatus.COMPLETED;
                jdbc.update(
                        "INSERT INTO goal(id,owner_user_id,title,description,target_date,progress,status,"
                                + "created_at,updated_at,completed_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        fresh,
                        owner,
                        goal.title().strip(),
                        goal.description() == null ? "" : goal.description().strip(),
                        goal.targetDate() == null ? null : Date.valueOf(goal.targetDate()),
                        done ? 100 : goal.progress() == null ? 0 : goal.progress(),
                        status.name(),
                        Timestamp.from(now),
                        Timestamp.from(now),
                        done ? Timestamp.from(now) : null);
                created++;
            }
            // A previously imported goal the user has since deleted stays deleted; todos that
            // point at it are imported unlinked rather than resurrecting it.
            boolean live = existing == null
                    || jdbc.queryForObject(
                                    "SELECT count(*) FROM goal WHERE id=? AND owner_user_id=?",
                                    Integer.class,
                                    existing,
                                    owner)
                            > 0;
            goalIds.put(goal.localId(), live ? (existing == null ? fresh : existing) : null);
            goals.add(new Mapping(goal.localId(), existing == null ? fresh : existing, existing == null));
        }
        var todos = new ArrayList<Mapping>();
        for (var todo : request.todos()) {
            UUID goalId = null;
            if (todo.goalLocalId() != null) {
                if (goalIds.containsKey(todo.goalLocalId())) {
                    goalId = goalIds.get(todo.goalLocalId());
                } else {
                    // A goal imported by an earlier request; the mapping is scoped to this owner.
                    var earlier = jdbc.queryForList(
                            "SELECT m.target_id, g.id live FROM legacy_import_record m LEFT JOIN goal g"
                                    + " ON g.id=m.target_id AND g.owner_user_id=m.owner_user_id"
                                    + " WHERE m.owner_user_id=? AND m.kind='GOAL' AND m.local_id=?",
                            owner,
                            todo.goalLocalId());
                    if (earlier.isEmpty()) throw bad("Todo " + todo.localId() + " refers to an unknown goal");
                    goalId = (UUID) earlier.getFirst().get("live");
                }
            }
            UUID fresh = UUID.randomUUID();
            UUID existing = claim(owner, "TODO", todo.localId(), fresh, request.importId(), now);
            if (existing == null) {
                boolean done = Boolean.TRUE.equals(todo.completed());
                jdbc.update(
                        "INSERT INTO todo(id,owner_user_id,title,due_date,completed,completed_at,goal_id,created_at,"
                                + "updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
                        fresh,
                        owner,
                        todo.title().strip(),
                        todo.dueDate() == null ? null : Date.valueOf(todo.dueDate()),
                        done,
                        done ? Timestamp.from(now) : null,
                        goalId,
                        Timestamp.from(now),
                        Timestamp.from(now));
                created++;
            }
            todos.add(new Mapping(todo.localId(), existing == null ? fresh : existing, existing == null));
        }
        int total = goals.size() + todos.size();
        if (created > 0) {
            // One summary event per import that changed something; no titles or content.
            var payload = new LinkedHashMap<String, Object>();
            payload.put("importId", request.importId());
            payload.put("userId", owner);
            payload.put("created", created);
            payload.put("occurredAt", now.toString());
            outbox.publish("legacy-import", request.importId().toString(), "personal.imported", payload);
        }
        return new Result(request.importId(), goals, todos, created, total - created);
    }
}
