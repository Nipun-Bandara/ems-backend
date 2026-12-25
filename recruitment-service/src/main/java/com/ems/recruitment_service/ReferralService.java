package com.ems.recruitment_service;

import static com.ems.recruitment_service.Models.*;

import com.ems.common.outbox.OutboxPublisher;
import com.ems.common.storage.StorageService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Referrals and their CVs. Owner routes always filter by the stored referrer, so another
 * employee guessing an id gets 404. HR routes rely on the gateway roles checked by the
 * controller and security configuration.
 */
@Service
@Transactional
public class ReferralService {
    static final String BUCKET = "ems-attachments";
    static final String PDF = "application/pdf";
    private static final Duration URL_TTL = Duration.ofMinutes(5);

    private static final Map<ReferralStatus, Set<ReferralStatus>> NEXT = Map.of(
            ReferralStatus.SUBMITTED, Set.of(ReferralStatus.IN_REVIEW, ReferralStatus.REJECTED),
            ReferralStatus.IN_REVIEW, Set.of(ReferralStatus.ACCEPTED, ReferralStatus.REJECTED),
            ReferralStatus.ACCEPTED, Set.of(),
            ReferralStatus.REJECTED, Set.of());

    private static final String SELECT = "SELECT r.*,v.title vacancy_title,c.filename cv_filename,c.size cv_size"
            + " FROM referral r JOIN vacancy v ON v.id=r.vacancy_id LEFT JOIN referral_cv c ON c.id=r.cv_id";

    private final JdbcTemplate jdbc;
    private final ReferrerProjection referrers;
    private final VacancyService vacancies;
    private final OutboxPublisher outbox;
    private final ObjectProvider<StorageService> storage;

    public ReferralService(
            JdbcTemplate jdbc,
            ReferrerProjection referrers,
            VacancyService vacancies,
            OutboxPublisher outbox,
            ObjectProvider<StorageService> storage) {
        this.jdbc = jdbc;
        this.referrers = referrers;
        this.vacancies = vacancies;
        this.outbox = outbox;
        this.storage = storage;
    }

    // ---- CV upload intents ----

    public CvIntent intent(long actor, UUID vacancyId, CvUpload input) {
        referrers.requireActive(actor);
        vacancies.requireAcceptingReferrals(vacancyId);
        if (!PDF.equals(input.contentType())) throw bad("The CV must be a PDF of at most 10 MiB");
        UUID id = UUID.randomUUID();
        String key = "recruitment/" + actor + "/" + vacancyId + "/" + id;
        Instant expiry = Instant.now().plus(URL_TTL).truncatedTo(ChronoUnit.MICROS);
        String url = storage().presignedUpload(BUCKET, key, PDF, input.size(), URL_TTL);
        jdbc.update(
                "INSERT INTO referral_cv(id,owner_user_id,vacancy_id,object_key,filename,size,expires_at)"
                        + " VALUES (?,?,?,?,?,?,?)",
                id,
                actor,
                vacancyId,
                key,
                input.filename().strip(),
                input.size(),
                Timestamp.from(expiry));
        return new CvIntent(id, url, Map.of("Content-Type", PDF, "If-None-Match", "*"), MAX_CV_SIZE, expiry);
    }

    public Cv finalizeCv(long actor, UUID id) {
        referrers.requireActive(actor);
        var cv = ownCv(actor, id);
        if (!Boolean.TRUE.equals(cv.get("finalized"))) {
            if (!((Timestamp) cv.get("expires_at")).toInstant().isAfter(Instant.now()))
                throw error(HttpStatus.GONE, "The CV upload expired; choose the file again");
            long size = ((Number) cv.get("size")).longValue();
            software.amazon.awssdk.services.s3.model.HeadObjectResponse head;
            try {
                head = storage().head(BUCKET, (String) cv.get("object_key"));
            } catch (S3Exception failure) {
                if (failure.statusCode() == 404) throw bad("Upload the CV before finalizing it");
                throw error(HttpStatus.SERVICE_UNAVAILABLE, "CV verification is unavailable; retry");
            } catch (SdkException failure) {
                throw error(HttpStatus.SERVICE_UNAVAILABLE, "CV verification is unavailable; retry");
            }
            if (head.contentLength() == null || head.contentLength() != size || !PDF.equals(head.contentType()))
                throw bad("The uploaded CV does not match the requested PDF size");
            if (jdbc.update("UPDATE referral_cv SET finalized=true WHERE id=? AND expires_at>clock_timestamp()", id)
                    != 1) throw error(HttpStatus.GONE, "The CV upload expired; choose the file again");
        }
        return new Cv(id, (String) cv.get("filename"), ((Number) cv.get("size")).longValue());
    }

    /** Only an unused CV can be removed; the object is deleted by {@link ReferralCleanup}. */
    public void deleteCv(long actor, UUID id) {
        referrers.requireActive(actor);
        ownCv(actor, id);
        if (attached(id)) throw conflict("This CV belongs to a submitted referral and cannot be removed");
        jdbc.update("UPDATE referral_cv SET deleted=true,finalized=false WHERE id=?", id);
    }

    private Map<String, Object> ownCv(long actor, UUID id) {
        var rows = jdbc.queryForList(
                "SELECT * FROM referral_cv WHERE id=? AND owner_user_id=? AND NOT deleted FOR UPDATE", id, actor);
        if (rows.isEmpty()) throw notFound("CV upload not found");
        return rows.getFirst();
    }

    private boolean attached(UUID cv) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM referral WHERE cv_id=?)", Boolean.class, cv));
    }

    // ---- Referrer ----

    public OwnerReferral submit(long actor, ReferralInput input) {
        referrers.requireActive(actor);
        // Share-locks the vacancy row: a concurrent close either waits for this or refuses it.
        vacancies.requireAcceptingReferrals(input.vacancyId());
        var cv = jdbc.queryForList(
                "SELECT finalized FROM referral_cv WHERE id=? AND owner_user_id=? AND vacancy_id=? AND NOT deleted"
                        + " FOR UPDATE",
                Boolean.class,
                input.cvId(),
                actor,
                input.vacancyId());
        if (cv.isEmpty() || !Boolean.TRUE.equals(cv.getFirst()))
            throw bad("Upload and finalize a PDF CV for this vacancy before submitting");
        UUID id = UUID.randomUUID();
        var now = now();
        String email = input.candidateEmail().strip();
        try {
            jdbc.update(
                    "INSERT INTO referral(id,vacancy_id,referrer_user_id,candidate_name,candidate_email,"
                            + "candidate_email_normalized,consent_confirmed_at,cv_id,status,created_at,updated_at)"
                            + " VALUES (?,?,?,?,?,?,?,?,'SUBMITTED',?,?)",
                    id,
                    input.vacancyId(),
                    actor,
                    input.candidateName().strip(),
                    email,
                    email.toLowerCase(Locale.ROOT),
                    now,
                    input.cvId(),
                    now,
                    now);
        } catch (DuplicateKeyException duplicate) {
            if (String.valueOf(duplicate.getMessage()).contains("referral_active_candidate"))
                throw conflict("This candidate already has an active referral for this vacancy");
            throw conflict("This CV is already attached to a referral");
        }
        history(id, 0, ReferralStatus.SUBMITTED, actor, null);
        publish("referral.submitted", id, null);
        return mine(actor, id);
    }

    public ReferralPage mine(long actor, int page, int limit) {
        referrers.requireActive(actor);
        var rows = jdbc.query(
                SELECT + " WHERE r.referrer_user_id=? ORDER BY r.created_at DESC,r.id LIMIT ? OFFSET ?",
                (rs, n) -> new ReferralSummary(
                        id(rs),
                        rs.getObject("vacancy_id", UUID.class),
                        rs.getString("vacancy_title"),
                        rs.getString("candidate_name"),
                        status(rs),
                        instant(rs, "created_at"),
                        instant(rs, "updated_at")),
                actor,
                limit + 1,
                (long) page * limit);
        boolean hasNext = rows.size() > limit;
        return new ReferralPage(hasNext ? rows.subList(0, limit) : rows, hasNext, page > 0);
    }

    public OwnerReferral mine(long actor, UUID id) {
        referrers.requireActive(actor);
        var rows = jdbc.query(SELECT + " WHERE r.id=? AND r.referrer_user_id=?", (rs, n) -> owner(rs), id, actor);
        if (rows.isEmpty()) throw notFound("Referral not found");
        return rows.getFirst();
    }

    public Download ownCvDownload(long actor, UUID id) {
        referrers.requireActive(actor);
        return download(jdbc.queryForList(
                "SELECT c.object_key FROM referral r JOIN referral_cv c ON c.id=r.cv_id"
                        + " WHERE r.id=? AND r.referrer_user_id=?",
                String.class,
                id,
                actor));
    }

    // ---- HR ----

    public HrReferralPage review(UUID vacancyId, ReferralStatus status, int page, int limit) {
        var where = new StringBuilder(" WHERE true");
        var args = new ArrayList<>();
        if (vacancyId != null) {
            where.append(" AND r.vacancy_id=?");
            args.add(vacancyId);
        }
        if (status != null) {
            where.append(" AND r.status=?");
            args.add(status.name());
        }
        args.add(limit + 1);
        args.add((long) page * limit);
        var rows = jdbc.query(
                SELECT + where + " ORDER BY r.created_at DESC,r.id LIMIT ? OFFSET ?",
                (rs, n) -> new HrReferralSummary(
                        id(rs),
                        rs.getObject("vacancy_id", UUID.class),
                        rs.getString("vacancy_title"),
                        rs.getString("candidate_name"),
                        rs.getLong("referrer_user_id"),
                        status(rs),
                        instant(rs, "created_at"),
                        instant(rs, "updated_at")),
                args.toArray());
        boolean hasNext = rows.size() > limit;
        return new HrReferralPage(hasNext ? rows.subList(0, limit) : rows, hasNext, page > 0);
    }

    public HrReferral review(UUID id) {
        var rows = jdbc.query(SELECT + " WHERE r.id=?", (rs, n) -> hr(rs), id);
        if (rows.isEmpty()) throw notFound("Referral not found");
        return rows.getFirst();
    }

    public HrReferral decide(long actor, UUID id, ReviewInput input) {
        var rows = jdbc.queryForList("SELECT referrer_user_id,status,version FROM referral WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw notFound("Referral not found");
        var row = rows.getFirst();
        if (((Number) row.get("referrer_user_id")).longValue() == actor)
            throw error(HttpStatus.FORBIDDEN, "You cannot review a referral you submitted");
        if (((Number) row.get("version")).longValue() != input.version())
            throw conflict("The referral has changed. Refresh and try again");
        var current = ReferralStatus.valueOf((String) row.get("status"));
        var target = input.status();
        if (!NEXT.get(current).contains(target)) throw conflict("A " + current + " referral cannot move to " + target);
        String note = input.note() == null || input.note().isBlank()
                ? null
                : input.note().strip();
        if (target == ReferralStatus.REJECTED && note == null) throw bad("note is required to reject a referral");
        boolean terminal = NEXT.get(target).isEmpty();
        var now = now();
        jdbc.update(
                "UPDATE referral SET status=?,version=version+1,updated_at=?,decided_at=? WHERE id=?",
                target.name(),
                now,
                terminal ? now : null,
                id);
        history(id, input.version() + 1, target, actor, note);
        publish("referral.status-changed", id, current);
        return review(id);
    }

    public Download reviewCvDownload(UUID id) {
        return download(jdbc.queryForList(
                "SELECT c.object_key FROM referral r JOIN referral_cv c ON c.id=r.cv_id WHERE r.id=?",
                String.class,
                id));
    }

    // ---- helpers ----

    private Download download(List<String> keys) {
        if (keys.isEmpty()) throw notFound("CV not found");
        return new Download(
                storage().presignedDownload(BUCKET, keys.getFirst(), URL_TTL),
                Instant.now().plus(URL_TTL));
    }

    private void history(UUID id, long version, ReferralStatus status, long actor, String note) {
        jdbc.update(
                "INSERT INTO referral_history(referral_id,version,status,actor_user_id,note,occurred_at)"
                        + " VALUES (?,?,?,?,?,?)",
                id,
                version,
                status.name(),
                actor,
                note,
                now());
    }

    /** Ids, titles and states only: no candidate contact, CV or HR note leaves this service. */
    private void publish(String type, UUID id, ReferralStatus previous) {
        var row = jdbc.queryForMap(
                "SELECT r.vacancy_id,v.title,r.referrer_user_id,r.status,r.version"
                        + " FROM referral r JOIN vacancy v ON v.id=r.vacancy_id WHERE r.id=?",
                id);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("referralId", id);
        payload.put("vacancyId", row.get("vacancy_id"));
        payload.put("vacancyTitle", row.get("title"));
        payload.put("referrerUserId", row.get("referrer_user_id"));
        if (previous != null) payload.put("previousStatus", previous.name());
        payload.put("status", row.get("status"));
        payload.put("version", row.get("version"));
        outbox.publish("referral", id.toString(), type, payload);
    }

    private OwnerReferral owner(ResultSet rs) throws SQLException {
        UUID id = id(rs);
        return new OwnerReferral(
                id,
                rs.getObject("vacancy_id", UUID.class),
                rs.getString("vacancy_title"),
                rs.getString("candidate_name"),
                rs.getString("candidate_email"),
                rs.getString("cv_filename"),
                status(rs),
                rs.getLong("version"),
                rs.getTimestamp("anonymized_at") != null,
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                jdbc.query(
                        "SELECT status,occurred_at FROM referral_history WHERE referral_id=? ORDER BY version",
                        (h, n) -> new OwnerHistory(ReferralStatus.valueOf(h.getString(1)), instant(h, "occurred_at")),
                        id));
    }

    private HrReferral hr(ResultSet rs) throws SQLException {
        UUID id = id(rs);
        return new HrReferral(
                id,
                rs.getObject("vacancy_id", UUID.class),
                rs.getString("vacancy_title"),
                rs.getLong("referrer_user_id"),
                rs.getString("candidate_name"),
                rs.getString("candidate_email"),
                rs.getString("cv_filename"),
                rs.getObject("cv_size", Long.class),
                status(rs),
                rs.getLong("version"),
                rs.getTimestamp("anonymized_at") != null,
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                jdbc.query(
                        "SELECT status,actor_user_id,note,occurred_at FROM referral_history WHERE referral_id=?"
                                + " ORDER BY version",
                        (h, n) -> new HrHistory(
                                ReferralStatus.valueOf(h.getString(1)),
                                h.getLong(2),
                                h.getString(3),
                                instant(h, "occurred_at")),
                        id));
    }

    private StorageService storage() {
        var result = storage.getIfAvailable();
        if (result == null) throw error(HttpStatus.SERVICE_UNAVAILABLE, "CV storage is unavailable");
        return result;
    }

    private static UUID id(ResultSet rs) throws SQLException {
        return rs.getObject("id", UUID.class);
    }

    private static ReferralStatus status(ResultSet rs) throws SQLException {
        return ReferralStatus.valueOf(rs.getString("status"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getTimestamp(column).toInstant();
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    private static ResponseStatusException bad(String message) {
        return error(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return error(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException notFound(String message) {
        return error(HttpStatus.NOT_FOUND, message);
    }
}
