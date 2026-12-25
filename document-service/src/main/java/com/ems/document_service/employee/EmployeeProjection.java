package com.ems.document_service.employee;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Local replica of the employee facts letters need. Every fact is owned by its source service
 * (identity for account and assignment, employee-service for the profile); this store only
 * applies what those sources published, stream by stream, newest wins.
 */
@Repository
public class EmployeeProjection {
    public record Employee(
            long userId,
            String email,
            String username,
            Boolean active,
            Long departmentId,
            String firstName,
            String lastName,
            Long designationId,
            LocalDate joinDate,
            Long reportingManagerUserId,
            Instant identityAsOf,
            Instant assignmentAsOf,
            Instant profileAsOf) {}

    public record Identity(String email, String username, boolean active) {}

    public record Profile(
            String firstName, String lastName, Long designationId, LocalDate joinDate, Long reportingManagerUserId) {}

    private final JdbcTemplate jdbc;

    public EmployeeProjection(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes all writes for one user inside the caller's transaction. */
    public void lockAndCreate(long userId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, userId);
        jdbc.update("INSERT INTO employee_projection(user_id) VALUES (?) ON CONFLICT DO NOTHING", userId);
    }

    /** @return true when applied; false when an equal or newer value is already held. */
    public boolean identity(long userId, Identity v, Instant asOf) {
        return jdbc.update(
                        "UPDATE employee_projection SET email=?,username=?,active=?,identity_as_of=?,updated_at=now()"
                                + " WHERE user_id=? AND (identity_as_of IS NULL OR identity_as_of<?)",
                        v.email(),
                        v.username(),
                        v.active(),
                        Timestamp.from(asOf),
                        userId,
                        Timestamp.from(asOf))
                == 1;
    }

    public boolean assignment(long userId, Long departmentId, Instant asOf) {
        return jdbc.update(
                        "UPDATE employee_projection SET department_id=?,assignment_as_of=?,updated_at=now()"
                                + " WHERE user_id=? AND (assignment_as_of IS NULL OR assignment_as_of<?)",
                        departmentId,
                        Timestamp.from(asOf),
                        userId,
                        Timestamp.from(asOf))
                == 1;
    }

    public boolean profile(long userId, Profile v, Instant asOf) {
        return jdbc.update(
                        "UPDATE employee_projection SET first_name=?,last_name=?,designation_id=?,join_date=?,"
                                + "reporting_manager_user_id=?,profile_as_of=?,updated_at=now()"
                                + " WHERE user_id=? AND (profile_as_of IS NULL OR profile_as_of<?)",
                        v.firstName(),
                        v.lastName(),
                        v.designationId(),
                        v.joinDate() == null ? null : java.sql.Date.valueOf(v.joinDate()),
                        v.reportingManagerUserId(),
                        Timestamp.from(asOf),
                        userId,
                        Timestamp.from(asOf))
                == 1;
    }

    public Optional<Employee> find(long userId) {
        return jdbc.query("SELECT * FROM employee_projection WHERE user_id=?", EmployeeProjection::map, userId).stream()
                .findFirst();
    }

    /** A known, verified (active) employee: the only kind a document may be issued to. */
    public boolean isActiveEmployee(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM employee_projection WHERE user_id=? AND active)", Boolean.class, userId));
    }

    private static Employee map(ResultSet r, int n) throws SQLException {
        return new Employee(
                r.getLong("user_id"),
                r.getString("email"),
                r.getString("username"),
                (Boolean) r.getObject("active"),
                (Long) r.getObject("department_id"),
                r.getString("first_name"),
                r.getString("last_name"),
                (Long) r.getObject("designation_id"),
                r.getObject("join_date", LocalDate.class),
                (Long) r.getObject("reporting_manager_user_id"),
                instant(r, "identity_as_of"),
                instant(r, "assignment_as_of"),
                instant(r, "profile_as_of"));
    }

    private static Instant instant(ResultSet r, String c) throws SQLException {
        Timestamp t = r.getTimestamp(c);
        return t == null ? null : t.toInstant();
    }
}
