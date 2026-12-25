package com.ems.engagement_service;

import static com.ems.engagement_service.Personal.*;

import com.ems.common.outbox.OutboxPublisher;
import java.sql.Date;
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

/**
 * Goals and todos, always scoped to the caller. Every query filters by owner, so another
 * user's id behaves exactly like an id that does not exist (404). Links are additionally
 * protected by the (goal_id, owner_user_id) foreign key.
 */
@Service
@Transactional
public class PersonalService {
    static final LocalDate EARLIEST = LocalDate.of(2000, 1, 1);
    static final int MAX_YEARS_AHEAD = 10;

    private static final String GOAL_SELECT = "SELECT g.*,"
            + " (SELECT count(*) FROM todo t WHERE t.goal_id=g.id AND NOT t.completed) open_todos,"
            + " (SELECT count(*) FROM todo t WHERE t.goal_id=g.id AND t.completed) done_todos FROM goal g";
    private static final String TODO_SELECT =
            "SELECT t.*, g.title goal_title FROM todo t LEFT JOIN goal g ON g.id=t.goal_id AND g.owner_user_id=t.owner_user_id";

    private final JdbcTemplate jdbc;
    private final OutboxPublisher outbox;
    private final EngagementSettings settings;

    public PersonalService(JdbcTemplate jdbc, OutboxPublisher outbox, EngagementSettings settings) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.settings = settings;
    }

    private static ResponseStatusException status(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private LocalDate today() {
        return LocalDate.now(settings.zone());
    }

    private void checkDate(LocalDate date, String field) {
        if (date == null) return;
        if (date.isBefore(EARLIEST) || date.isAfter(today().plusYears(MAX_YEARS_AHEAD)))
            throw status(HttpStatus.BAD_REQUEST, field + " must be between 2000-01-01 and ten years from today");
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static void requireVersion(Map<String, Object> row, long version) {
        if (((Number) row.get("version")).longValue() != version)
            throw status(HttpStatus.CONFLICT, "This was changed elsewhere. Reload and try again");
    }

    /** Lifecycle only: no titles, descriptions or progress steps leave the service. */
    private void publish(String type, String aggregate, UUID id, long owner, Instant at) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put(aggregate + "Id", id);
        payload.put("userId", owner);
        payload.put("occurredAt", at.toString());
        outbox.publish(aggregate, id.toString(), type, payload);
    }

    // ---- goals -------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public GoalPage goals(long owner, List<GoalStatus> statuses, int page, int limit) {
        var states =
                statuses == null || statuses.isEmpty() ? List.of(GoalStatus.ACTIVE, GoalStatus.COMPLETED) : statuses;
        var args = new ArrayList<Object>();
        args.add(owner);
        states.forEach(s -> args.add(s.name()));
        args.add(limit + 1);
        args.add((long) page * limit);
        // Active first, then by target date (none last), then creation: stable across pages.
        var rows = jdbc.query(
                GOAL_SELECT + " WHERE g.owner_user_id=? AND g.status IN ("
                        + String.join(",", Collections.nCopies(states.size(), "?")) + ")"
                        + " ORDER BY CASE g.status WHEN 'ACTIVE' THEN 0 WHEN 'COMPLETED' THEN 1 ELSE 2 END,"
                        + " g.target_date NULLS LAST, g.created_at, g.id LIMIT ? OFFSET ?",
                this::goal,
                args.toArray());
        boolean next = rows.size() > limit;
        return new GoalPage(next ? rows.subList(0, limit) : rows, next, page > 0);
    }

    @Transactional(readOnly = true)
    public Goal goal(long owner, UUID id) {
        return jdbc.query(GOAL_SELECT + " WHERE g.id=? AND g.owner_user_id=?", this::goal, id, owner).stream()
                .findFirst()
                .orElseThrow(() -> status(HttpStatus.NOT_FOUND, "Goal not found"));
    }

    public Goal createGoal(long owner, GoalInput input) {
        checkDate(input.targetDate(), "targetDate");
        UUID id = UUID.randomUUID();
        Instant now = now();
        jdbc.update(
                "INSERT INTO goal(id,owner_user_id,title,description,target_date,progress,status,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?,?,'ACTIVE',?,?)",
                id,
                owner,
                input.title().strip(),
                clean(input.description()),
                input.targetDate() == null ? null : Date.valueOf(input.targetDate()),
                input.progress() == null ? 0 : input.progress(),
                Timestamp.from(now),
                Timestamp.from(now));
        publish("goal.created", "goal", id, owner, now);
        return goal(owner, id);
    }

    private Map<String, Object> lockGoal(long owner, UUID id) {
        var rows = jdbc.queryForList("SELECT * FROM goal WHERE id=? AND owner_user_id=? FOR UPDATE", id, owner);
        if (rows.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Goal not found");
        return rows.getFirst();
    }

    /**
     * Full replacement with a version check. Completing a goal sets progress to 100; the
     * service publishes only when the status actually changes, never for edits or progress.
     */
    public Goal updateGoal(long owner, UUID id, GoalUpdate input) {
        var row = lockGoal(owner, id);
        requireVersion(row, input.version());
        checkDate(input.targetDate(), "targetDate");
        var previous = GoalStatus.valueOf((String) row.get("status"));
        var next = input.status();
        int progress = next == GoalStatus.COMPLETED ? 100 : input.progress();
        Instant now = now();
        Instant completedAt = next != GoalStatus.COMPLETED
                ? null
                : previous == GoalStatus.COMPLETED ? ((Timestamp) row.get("completed_at")).toInstant() : now;
        jdbc.update(
                "UPDATE goal SET title=?,description=?,target_date=?,progress=?,status=?,completed_at=?,"
                        + "version=version+1,updated_at=? WHERE id=?",
                input.title().strip(),
                clean(input.description()),
                input.targetDate() == null ? null : Date.valueOf(input.targetDate()),
                progress,
                next.name(),
                completedAt == null ? null : Timestamp.from(completedAt),
                Timestamp.from(now),
                id);
        if (next != previous && next == GoalStatus.COMPLETED) publish("goal.completed", "goal", id, owner, now);
        if (next != previous && next == GoalStatus.ARCHIVED) publish("goal.archived", "goal", id, owner, now);
        return goal(owner, id);
    }

    /** Linked todos stay, unlinked, through ON DELETE SET NULL (goal_id). */
    public void deleteGoal(long owner, UUID id, long version) {
        var row = lockGoal(owner, id);
        requireVersion(row, version);
        jdbc.update("DELETE FROM goal WHERE id=? AND owner_user_id=?", id, owner);
    }

    // ---- todos -------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public TodoPage todos(long owner, TodoFilter filter, UUID goalId, int page, int limit) {
        var where = new StringBuilder(" WHERE t.owner_user_id=?");
        var args = new ArrayList<Object>();
        args.add(owner);
        if (filter == TodoFilter.OPEN) where.append(" AND NOT t.completed");
        if (filter == TodoFilter.DONE) where.append(" AND t.completed");
        if (goalId != null) {
            where.append(" AND t.goal_id=?");
            args.add(goalId);
        }
        args.add(limit + 1);
        args.add((long) page * limit);
        var rows = jdbc.query(
                TODO_SELECT + where
                        + " ORDER BY t.completed, t.due_date NULLS LAST, t.created_at, t.id LIMIT ? OFFSET ?",
                this::todo,
                args.toArray());
        boolean next = rows.size() > limit;
        return new TodoPage(next ? rows.subList(0, limit) : rows, next, page > 0);
    }

    @Transactional(readOnly = true)
    public Todo todo(long owner, UUID id) {
        return jdbc.query(TODO_SELECT + " WHERE t.id=? AND t.owner_user_id=?", this::todo, id, owner).stream()
                .findFirst()
                .orElseThrow(() -> status(HttpStatus.NOT_FOUND, "Todo not found"));
    }

    /** The goal must be the caller's own and not archived. Someone else's goal is "not found". */
    private void checkLink(long owner, UUID goalId, UUID current) {
        if (goalId == null || goalId.equals(current)) return;
        var state = jdbc.query(
                "SELECT status FROM goal WHERE id=? AND owner_user_id=? FOR SHARE",
                (rs, i) -> rs.getString(1),
                goalId,
                owner);
        if (state.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Goal not found");
        if ("ARCHIVED".equals(state.getFirst()))
            throw status(HttpStatus.CONFLICT, "Todos cannot be added to an archived goal");
    }

    public Todo createTodo(long owner, TodoInput input) {
        checkDate(input.dueDate(), "dueDate");
        checkLink(owner, input.goalId(), null);
        UUID id = UUID.randomUUID();
        Instant now = now();
        jdbc.update(
                "INSERT INTO todo(id,owner_user_id,title,due_date,goal_id,created_at,updated_at) VALUES (?,?,?,?,?,?,?)",
                id,
                owner,
                input.title().strip(),
                input.dueDate() == null ? null : Date.valueOf(input.dueDate()),
                input.goalId(),
                Timestamp.from(now),
                Timestamp.from(now));
        return todo(owner, id);
    }

    public Todo updateTodo(long owner, UUID id, TodoUpdate input) {
        var rows = jdbc.queryForList("SELECT * FROM todo WHERE id=? AND owner_user_id=? FOR UPDATE", id, owner);
        if (rows.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Todo not found");
        var row = rows.getFirst();
        requireVersion(row, input.version());
        checkDate(input.dueDate(), "dueDate");
        checkLink(owner, input.goalId(), (UUID) row.get("goal_id"));
        boolean was = (Boolean) row.get("completed");
        boolean done = input.completed();
        Instant now = now();
        Instant completedAt = !done ? null : was ? ((Timestamp) row.get("completed_at")).toInstant() : now;
        jdbc.update(
                "UPDATE todo SET title=?,due_date=?,completed=?,completed_at=?,goal_id=?,version=version+1,updated_at=?"
                        + " WHERE id=? AND owner_user_id=?",
                input.title().strip(),
                input.dueDate() == null ? null : Date.valueOf(input.dueDate()),
                done,
                completedAt == null ? null : Timestamp.from(completedAt),
                input.goalId(),
                Timestamp.from(now),
                id,
                owner);
        if (done && !was) publish("todo.completed", "todo", id, owner, now);
        return todo(owner, id);
    }

    public void deleteTodo(long owner, UUID id, long version) {
        var rows = jdbc.queryForList("SELECT version FROM todo WHERE id=? AND owner_user_id=? FOR UPDATE", id, owner);
        if (rows.isEmpty()) throw status(HttpStatus.NOT_FOUND, "Todo not found");
        requireVersion(rows.getFirst(), version);
        jdbc.update("DELETE FROM todo WHERE id=? AND owner_user_id=?", id, owner);
    }

    // ---- mapping -----------------------------------------------------------------------

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Goal goal(ResultSet rs, int row) throws SQLException {
        Date target = rs.getDate("target_date");
        var status = GoalStatus.valueOf(rs.getString("status"));
        LocalDate date = target == null ? null : target.toLocalDate();
        return new Goal(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getString("description"),
                date,
                rs.getInt("progress"),
                status,
                status == GoalStatus.ACTIVE && date != null && date.isBefore(today()),
                rs.getInt("open_todos"),
                rs.getInt("done_todos"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                instant(rs, "completed_at"));
    }

    private Todo todo(ResultSet rs, int row) throws SQLException {
        Date due = rs.getDate("due_date");
        boolean completed = rs.getBoolean("completed");
        LocalDate date = due == null ? null : due.toLocalDate();
        return new Todo(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                date,
                completed,
                !completed && date != null && date.isBefore(today()),
                rs.getObject("goal_id", UUID.class),
                rs.getString("goal_title"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                instant(rs, "completed_at"));
    }
}
