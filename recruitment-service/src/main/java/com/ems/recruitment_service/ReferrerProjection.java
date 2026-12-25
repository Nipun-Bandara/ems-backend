package com.ems.recruitment_service;

import static com.ems.recruitment_service.Models.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Local record of which users may refer. Unknown and inactive users fail closed. */
@Service
@Transactional
public class ReferrerProjection {
    private final JdbcTemplate jdbc;

    public ReferrerProjection(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(long userId, boolean active, Instant at) {
        jdbc.update(
                "INSERT INTO referrer_projection(user_id,active,source_at) VALUES (?,?,?)"
                        + " ON CONFLICT(user_id) DO UPDATE SET active=excluded.active,source_at=excluded.source_at"
                        + " WHERE referrer_projection.source_at<excluded.source_at",
                userId,
                active,
                Timestamp.from(at));
    }

    public void reconcile(ReferrerSnapshot snapshot) {
        if (snapshot.asOf().isAfter(Instant.now().plusSeconds(60)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "asOf cannot be in the future");
        var seen = new HashSet<Long>();
        for (var referrer : snapshot.referrers()) {
            if (!seen.add(referrer.userId()))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Duplicate userId in snapshot");
            upsert(referrer.userId(), referrer.active(), snapshot.asOf());
        }
    }

    /** Share-locks the row so a concurrent deactivation waits for, or is seen by, the caller. */
    public void requireActive(long userId) {
        if (jdbc.queryForList(
                        "SELECT user_id FROM referrer_projection WHERE user_id=? AND active FOR SHARE",
                        Long.class,
                        userId)
                .isEmpty())
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "An active employee profile is required to refer candidates");
    }

    public boolean active(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM referrer_projection WHERE user_id=? AND active)", Boolean.class, userId));
    }
}
