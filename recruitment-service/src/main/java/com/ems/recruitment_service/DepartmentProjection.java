package com.ems.recruitment_service;

import static com.ems.recruitment_service.Models.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
public class DepartmentProjection {
    private final JdbcTemplate jdbc;

    public DepartmentProjection(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(long id, String name, Instant at) {
        jdbc.update(
                "INSERT INTO department_projection(department_id,name,source_at) VALUES (?,?,?)"
                        + " ON CONFLICT(department_id) DO UPDATE SET name=excluded.name,deleted=false,"
                        + "source_at=excluded.source_at WHERE department_projection.source_at<excluded.source_at",
                id,
                name,
                Timestamp.from(at));
    }

    public void delete(long id, Instant at) {
        jdbc.update(
                "INSERT INTO department_projection(department_id,name,deleted,source_at) VALUES (?,'',true,?)"
                        + " ON CONFLICT(department_id) DO UPDATE SET deleted=true,source_at=excluded.source_at"
                        + " WHERE department_projection.source_at<excluded.source_at",
                id,
                Timestamp.from(at));
    }

    /** Also tombstones departments the snapshot no longer lists, repairing missed deletions. */
    public void backfill(DepartmentSnapshot snapshot) {
        if (snapshot.asOf().isAfter(Instant.now().plusSeconds(60)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "asOf cannot be in the future");
        var ids = new HashSet<Long>();
        for (var department : snapshot.departments()) {
            if (!ids.add(department.departmentId()))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Duplicate departmentId in snapshot");
            upsert(department.departmentId(), department.name(), snapshot.asOf());
        }
        for (Long known : jdbc.queryForList("SELECT department_id FROM department_projection", Long.class)) {
            if (!ids.contains(known)) delete(known, snapshot.asOf());
        }
    }

    /** Locks the row so a concurrent deletion cannot slip between the check and the write. */
    public boolean lockActive(long id) {
        return !jdbc.queryForList(
                        "SELECT department_id FROM department_projection WHERE department_id=? AND NOT deleted FOR SHARE",
                        Long.class,
                        id)
                .isEmpty();
    }

    @Transactional(readOnly = true)
    public List<Department> active() {
        return jdbc.query(
                "SELECT department_id,name FROM department_projection WHERE NOT deleted ORDER BY name,department_id",
                (rs, row) -> new Department(rs.getLong(1), rs.getString(2)));
    }
}
