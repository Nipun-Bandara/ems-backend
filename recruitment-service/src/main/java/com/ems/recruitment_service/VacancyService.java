package com.ems.recruitment_service;

import static com.ems.recruitment_service.Models.*;

import com.ems.common.outbox.OutboxPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
@Transactional
public class VacancyService {
    static final int MAX_OPENINGS = 1000;

    private static final String SELECT = "SELECT v.*,d.name department_name FROM vacancy v"
            + " LEFT JOIN department_projection d ON d.department_id=v.department_id";

    private final JdbcTemplate jdbc;
    private final DepartmentProjection departments;
    private final OutboxPublisher outbox;
    private final JsonMapper json;
    private final ZoneId zone;

    public VacancyService(
            JdbcTemplate jdbc,
            DepartmentProjection departments,
            OutboxPublisher outbox,
            JsonMapper json,
            @Value("${ems.recruitment.timezone:Asia/Colombo}") String zone) {
        this.jdbc = jdbc;
        this.departments = departments;
        this.outbox = outbox;
        this.json = json;
        this.zone = ZoneId.of(zone);
    }

    private LocalDate today() {
        return LocalDate.now(zone);
    }

    /**
     * Non-administrators, and anyone asking for published vacancies, see only OPEN vacancies
     * that have not passed their closing date. Filtering happens in SQL, before pagination.
     */
    @Transactional(readOnly = true)
    public VacancyPage list(
            boolean administrator,
            boolean published,
            Status status,
            Long departmentId,
            EmploymentType employmentType,
            String search,
            int page,
            int limit) {
        var where = new StringBuilder(" WHERE true");
        var args = new ArrayList<>();
        if (!administrator || published) {
            where.append(" AND v.status='OPEN' AND v.closing_date>=?");
            args.add(today());
        }
        if (status != null) {
            where.append(" AND v.status=?");
            args.add(status.name());
        }
        if (departmentId != null) {
            where.append(" AND v.department_id=?");
            args.add(departmentId);
        }
        if (employmentType != null) {
            where.append(" AND v.employment_type=?");
            args.add(employmentType.name());
        }
        if (search != null && !search.isBlank()) {
            where.append(" AND (strpos(lower(v.title),lower(?))>0 OR strpos(lower(v.location),lower(?))>0)");
            args.add(search.strip());
            args.add(search.strip());
        }
        args.add(limit + 1);
        args.add((long) page * limit);
        var rows = jdbc.query(
                SELECT + where + " ORDER BY v.created_at DESC,v.id LIMIT ? OFFSET ?", this::map, args.toArray());
        boolean hasNext = rows.size() > limit;
        return new VacancyPage(hasNext ? rows.subList(0, limit) : rows, hasNext, page > 0);
    }

    @Transactional(readOnly = true)
    public Vacancy get(UUID id, boolean administrator) {
        var vacancy = load(id);
        if (!administrator && !vacancy.acceptingReferrals()) throw notFound();
        return vacancy;
    }

    /**
     * Guard for referral submission (item 38). The row lock is held until the caller's
     * transaction ends, so a concurrent close waits for the referral or is seen by it.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void requireAcceptingReferrals(UUID id) {
        var rows = jdbc.queryForList(
                "SELECT id FROM vacancy WHERE id=? AND status='OPEN' AND closing_date>=? FOR SHARE",
                UUID.class,
                id,
                today());
        if (rows.isEmpty()) throw conflict("This vacancy is not accepting referrals");
    }

    public Vacancy create(long actor, VacancyInput input) {
        requireKnownDepartment(input.departmentId());
        UUID id = UUID.randomUUID();
        var now = now();
        jdbc.update(
                "INSERT INTO vacancy(id,title,description,department_id,location,employment_type,openings,"
                        + "closing_date,created_by_user_id,updated_by_user_id,created_at,updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                id,
                input.title().strip(),
                input.description().strip(),
                input.departmentId(),
                blankToNull(input.location()),
                name(input.employmentType()),
                input.openings(),
                input.closingDate(),
                actor,
                actor,
                now,
                now);
        return record(id, actor, "CREATED");
    }

    public Vacancy edit(long actor, UUID id, VacancyInput input) {
        if (input.version() == null) throw bad("version is required");
        var current = lock(id, input.version());
        if (current.status() == Status.CLOSED) throw conflict("Closed vacancies cannot be edited");
        if (current.status() == Status.OPEN) {
            requirePublishable(
                    input.departmentId(),
                    blankToNull(input.location()),
                    input.employmentType(),
                    input.openings(),
                    input.closingDate());
        } else {
            requireKnownDepartment(input.departmentId());
        }
        jdbc.update(
                "UPDATE vacancy SET title=?,description=?,department_id=?,location=?,employment_type=?,openings=?,"
                        + "closing_date=?,version=version+1,updated_by_user_id=?,updated_at=? WHERE id=?",
                input.title().strip(),
                input.description().strip(),
                input.departmentId(),
                blankToNull(input.location()),
                name(input.employmentType()),
                input.openings(),
                input.closingDate(),
                actor,
                now(),
                id);
        var updated = record(id, actor, "UPDATED");
        // Draft content is private, so only published vacancies announce edits.
        if (updated.status() == Status.OPEN) publish("vacancy.updated", updated);
        return updated;
    }

    public Vacancy open(long actor, UUID id, long version) {
        var current = lock(id, version);
        if (current.status() != Status.DRAFT) throw conflict("Only draft vacancies can be opened");
        requirePublishable(
                current.departmentId(),
                current.location(),
                current.employmentType(),
                current.openings(),
                current.closingDate());
        return transition(actor, id, Status.OPEN, "OPENED", "vacancy.opened");
    }

    /** Terminal. The row stays, so referrals pointing at it keep their relationship. */
    public Vacancy close(long actor, UUID id, long version) {
        var current = lock(id, version);
        if (current.status() != Status.OPEN) throw conflict("Only open vacancies can be closed");
        return transition(actor, id, Status.CLOSED, "CLOSED", "vacancy.closed");
    }

    private Vacancy transition(long actor, UUID id, Status target, String action, String event) {
        jdbc.update(
                "UPDATE vacancy SET status=?,version=version+1,updated_by_user_id=?,updated_at=? WHERE id=?",
                target.name(),
                actor,
                now(),
                id);
        var vacancy = record(id, actor, action);
        publish(event, vacancy);
        return vacancy;
    }

    private Vacancy record(UUID id, long actor, String action) {
        var vacancy = load(id);
        jdbc.update(
                "INSERT INTO vacancy_audit(vacancy_id,version,action,actor_user_id,occurred_at,snapshot)"
                        + " VALUES (?,?,?,?,?,?::jsonb)",
                id,
                vacancy.version(),
                action,
                actor,
                now(),
                json.writeValueAsString(vacancy));
        return vacancy;
    }

    private void publish(String type, Vacancy vacancy) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("vacancyId", vacancy.id());
        payload.put("version", vacancy.version());
        payload.put("status", vacancy.status());
        payload.put("title", vacancy.title());
        payload.put("departmentId", vacancy.departmentId());
        payload.put("location", vacancy.location());
        payload.put("employmentType", vacancy.employmentType());
        payload.put("openings", vacancy.openings());
        payload.put("closingDate", vacancy.closingDate().toString());
        outbox.publish("vacancy", vacancy.id().toString(), type, payload);
    }

    private Vacancy load(UUID id) {
        var rows = jdbc.query(SELECT + " WHERE v.id=?", this::map, id);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    private Vacancy lock(UUID id, long expectedVersion) {
        jdbc.queryForList("SELECT id FROM vacancy WHERE id=? FOR UPDATE", UUID.class, id);
        var vacancy = load(id);
        if (vacancy.version() != expectedVersion) throw conflict("The vacancy has changed. Refresh and try again");
        return vacancy;
    }

    private void requireKnownDepartment(Long departmentId) {
        if (departmentId != null && !departments.lockActive(departmentId))
            throw bad("departmentId does not match a known department");
    }

    private void requirePublishable(
            Long departmentId, String location, EmploymentType type, Integer openings, LocalDate closingDate) {
        var problems = new ArrayList<String>();
        if (departmentId == null) problems.add("departmentId is required");
        else if (!departments.lockActive(departmentId)) problems.add("departmentId does not match a known department");
        if (location == null) problems.add("location is required");
        if (type == null) problems.add("employmentType is required");
        if (openings == null || openings < 1 || openings > MAX_OPENINGS)
            problems.add("openings must be between 1 and " + MAX_OPENINGS);
        if (closingDate == null || closingDate.isBefore(today()) || closingDate.isAfter(today().plusYears(2)))
            problems.add("closingDate must be between today and two years from today");
        if (!problems.isEmpty()) throw bad(String.join("; ", problems));
    }

    private Vacancy map(ResultSet rs, int row) throws SQLException {
        var closingDate = rs.getObject("closing_date", LocalDate.class);
        var status = Status.valueOf(rs.getString("status"));
        boolean expired = closingDate != null && closingDate.isBefore(today());
        String type = rs.getString("employment_type");
        return new Vacancy(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getObject("department_id", Long.class),
                rs.getString("department_name"),
                rs.getString("description"),
                rs.getString("location"),
                type == null ? null : EmploymentType.valueOf(type),
                rs.getObject("openings", Integer.class),
                closingDate,
                status,
                expired,
                status == Status.OPEN && !expired,
                rs.getLong("version"),
                rs.getLong("created_by_user_id"),
                rs.getLong("updated_by_user_id"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Vacancy not found");
    }
}
