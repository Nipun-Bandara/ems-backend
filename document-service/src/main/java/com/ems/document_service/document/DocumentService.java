package com.ems.document_service.document;

import com.ems.common.storage.StorageService;
import com.ems.document_service.employee.EmployeeProjection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Document records and every way of reaching one. Authorization always comes first; only then
 * is a short-lived signed URL derived from the stored object key. Object keys are never returned,
 * and the bucket is private, so a key on its own opens nothing.
 *
 * <p>Who may read: the owner, HR_MANAGER and SYSTEM_ADMIN. Anyone else gets the same 404 as for
 * a missing document (and an ACCESS_DENIED audit row), so ids cannot be probed.
 */
@Service
public class DocumentService {
    public static final String BUCKET = "ems-documents";

    public enum Category {
        EMPLOYMENT_LETTER,
        CONTRACT,
        PAYSLIP,
        CERTIFICATE,
        POLICY_ACKNOWLEDGEMENT,
        OTHER
    }

    public enum Status {
        AVAILABLE,
        ARCHIVED,
        DELETED
    }

    public record Actor(long userId, boolean hr, boolean admin) {
        public boolean privileged() {
            return hr || admin;
        }
    }

    public record Document(
            UUID id,
            long ownerUserId,
            Category category,
            String title,
            String fileName,
            String contentType,
            long sizeBytes,
            long version,
            Status status,
            boolean legalHold,
            Instant createdAt,
            Instant updatedAt,
            Instant archivedAt,
            Instant retainUntil,
            Instant deletedAt) {}

    public record DocumentPage(List<Document> items, int page, int limit, long total, boolean hasNext) {}

    public record Download(String url, Instant expiresAt, String fileName) {}

    public record AuditEntry(long id, long actorUserId, String action, String detail, Instant at) {}

    /** What a future letter generator (or any other source in this service) registers. */
    public record NewDocument(
            long ownerUserId, Category category, String title, String fileName, String contentType, String objectKey) {}

    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ._()-]{0,199}");
    private static final Set<String> CONTENT_TYPES = Set.of(
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "image/png",
            "image/jpeg");

    private final JdbcTemplate jdbc;
    private final ObjectProvider<StorageService> storage;
    private final EmployeeProjection employees;
    private final Duration urlTtl;
    private final Duration retention;

    public DocumentService(
            JdbcTemplate jdbc,
            ObjectProvider<StorageService> storage,
            EmployeeProjection employees,
            @Value("${ems.documents.download-url-ttl:5m}") Duration urlTtl,
            @Value("${ems.documents.retention-after-archive:P2555D}") Duration retention) {
        if (urlTtl.isNegative() || urlTtl.isZero() || urlTtl.compareTo(Duration.ofMinutes(15)) > 0)
            throw new IllegalArgumentException("ems.documents.download-url-ttl must be within (0, 15m]");
        if (retention.isNegative() || retention.isZero())
            throw new IllegalArgumentException("ems.documents.retention-after-archive must be positive");
        this.jdbc = jdbc;
        this.storage = storage;
        this.employees = employees;
        this.urlTtl = urlTtl;
        this.retention = retention;
    }

    private StorageService storage() {
        StorageService s = storage.getIfAvailable();
        if (s == null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Document storage is not configured");
        return s;
    }

    // ---- registration (internal, no HTTP upload) -------------------------------------------

    /**
     * Records a file that a trusted part of this service already wrote to the private bucket.
     * The owner must be a verified employee known from source events; the object must exist and
     * its stored type must match. There is deliberately no HTTP upload or file-browser endpoint.
     */
    @Transactional
    public Document register(NewDocument d, long createdBy) {
        if (!employees.isActiveEmployee(d.ownerUserId()))
            throw new IllegalArgumentException("Owner is not a known active employee");
        if (d.title() == null || d.title().isBlank() || d.title().length() > 200)
            throw new IllegalArgumentException("Invalid title");
        if (d.fileName() == null || !FILE_NAME.matcher(d.fileName()).matches())
            throw new IllegalArgumentException("Invalid file name");
        if (!CONTENT_TYPES.contains(d.contentType())) throw new IllegalArgumentException("Unsupported content type");
        String prefix = "documents/" + d.ownerUserId() + "/";
        if (d.objectKey() == null
                || !d.objectKey().startsWith(prefix)
                || d.objectKey().contains(".."))
            throw new IllegalArgumentException("Object key must be under " + prefix);
        var head = storage().head(BUCKET, d.objectKey());
        if (!d.contentType().equals(head.contentType()))
            throw new IllegalArgumentException("Stored content type does not match");
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO document(id,owner_user_id,category,title,file_name,content_type,size_bytes,object_key,created_by)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)",
                id,
                d.ownerUserId(),
                d.category().name(),
                d.title().strip(),
                d.fileName(),
                d.contentType(),
                head.contentLength(),
                d.objectKey(),
                createdBy);
        audit(id, createdBy, "CREATED", d.category().name());
        return load(id).orElseThrow();
    }

    /** The key a new document for this owner must be stored under. */
    public static String objectKeyFor(long owner, UUID documentId, String fileName) {
        return "documents/" + owner + "/" + documentId + "/" + fileName;
    }

    // ---- reads ------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public DocumentPage mine(long user, int page, int limit, Category category) {
        return page(user, page, limit, category, false);
    }

    @Transactional(readOnly = true)
    public DocumentPage forEmployee(
            Actor actor, long owner, int page, int limit, Category category, boolean includeDeleted) {
        if (!actor.privileged()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
        return page(owner, page, limit, category, includeDeleted);
    }

    private DocumentPage page(long owner, int page, int limit, Category category, boolean includeDeleted) {
        if (page < 0 || page > 10_000 || limit < 1 || limit > 100)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "page must be 0-10000 and limit 1-100");
        String where = " WHERE owner_user_id=?" + (includeDeleted ? "" : " AND status<>'DELETED'")
                + (category == null ? "" : " AND category=?");
        Object[] args = category == null ? new Object[] {owner} : new Object[] {owner, category.name()};
        long total = jdbc.queryForObject("SELECT count(*) FROM document" + where, Long.class, args);
        var all = new ArrayList<>(Arrays.asList(args));
        all.add(limit);
        all.add((long) page * limit);
        var items = jdbc.query(
                "SELECT * FROM document" + where + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                DocumentService::map,
                all.toArray());
        return new DocumentPage(items, page, limit, total, (long) (page + 1) * limit < total);
    }

    /**
     * Detail: audited as VIEWED for owner and HR alike. A refusal is audited too, so the 404 must
     * not roll that row back.
     */
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public Document detail(Actor actor, UUID id) {
        Document d = authorized(actor, id);
        audit(id, actor.userId(), "VIEWED", null);
        return d;
    }

    /** A signed GET URL, derived only after authorization; never for retention-deleted files. */
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public Download download(Actor actor, UUID id) {
        Document d = authorized(actor, id);
        if (d.status() == Status.DELETED)
            throw new ResponseStatusException(HttpStatus.GONE, "Document was deleted under the retention policy");
        String key = jdbc.queryForObject("SELECT object_key FROM document WHERE id=?", String.class, id);
        audit(id, actor.userId(), "DOWNLOAD_URL", null);
        return new Download(
                storage().presignedDownload(BUCKET, key, urlTtl), Instant.now().plus(urlTtl), d.fileName());
    }

    @Transactional(readOnly = true)
    public List<AuditEntry> auditTrail(Actor actor, UUID id) {
        if (!actor.privileged()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
        if (load(id).isEmpty()) throw notFound();
        return jdbc.query(
                "SELECT id,actor_user_id,action,detail,at FROM document_audit WHERE document_id=? ORDER BY at DESC, id DESC LIMIT 200",
                (r, n) -> new AuditEntry(
                        r.getLong("id"),
                        r.getLong("actor_user_id"),
                        r.getString("action"),
                        r.getString("detail"),
                        r.getTimestamp("at").toInstant()),
                id);
    }

    // ---- administrative lifecycle -------------------------------------------------------------

    /** HR/admin: archive (starts the retention clock) or restore. Optimistic on version. */
    @Transactional
    public Document setStatus(Actor actor, UUID id, Status target, long version, String reason) {
        if (!actor.privileged()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
        Document d = lockVersion(id, version);
        if (target == Status.ARCHIVED && d.status() == Status.AVAILABLE) {
            jdbc.update(
                    "UPDATE document SET status='ARCHIVED',archived_at=now(),retain_until=now()+?::interval,version=version+1,updated_at=now() WHERE id=?",
                    retention.toSeconds() + " seconds",
                    id);
            audit(id, actor.userId(), "ARCHIVED", reason(reason));
        } else if (target == Status.AVAILABLE && d.status() == Status.ARCHIVED) {
            jdbc.update(
                    "UPDATE document SET status='AVAILABLE',archived_at=NULL,retain_until=NULL,version=version+1,updated_at=now() WHERE id=?",
                    id);
            audit(id, actor.userId(), "RESTORED", reason(reason));
        } else {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Cannot move a " + d.status() + " document to " + target);
        }
        return load(id).orElseThrow();
    }

    /** SYSTEM_ADMIN only: a legal hold blocks retention deletion. */
    @Transactional
    public Document legalHold(Actor actor, UUID id, boolean hold, long version, String reason) {
        if (!actor.admin()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
        Document d = lockVersion(id, version);
        if (d.status() == Status.DELETED)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Document was deleted");
        if (d.legalHold() != hold) {
            jdbc.update("UPDATE document SET legal_hold=?,version=version+1,updated_at=now() WHERE id=?", hold, id);
            audit(id, actor.userId(), hold ? "LEGAL_HOLD_SET" : "LEGAL_HOLD_RELEASED", reason(reason));
        }
        return load(id).orElseThrow();
    }

    /**
     * Retention deletion of one due document. The object is deleted first (idempotent in S3), then
     * the record becomes a DELETED tombstone; metadata and audit stay.
     */
    @Transactional
    public boolean purgeOne(UUID id) {
        var rows = jdbc.queryForList(
                "SELECT object_key FROM document WHERE id=? AND status='ARCHIVED' AND NOT legal_hold AND retain_until<=now() FOR UPDATE SKIP LOCKED",
                String.class,
                id);
        if (rows.isEmpty()) return false;
        storage().delete(BUCKET, rows.getFirst());
        jdbc.update(
                "UPDATE document SET status='DELETED',deleted_at=now(),version=version+1,updated_at=now() WHERE id=?",
                id);
        audit(id, 0, "DELETED", "retention");
        return true;
    }

    public List<UUID> due(int limit) {
        return jdbc.queryForList(
                "SELECT id FROM document WHERE status='ARCHIVED' AND NOT legal_hold AND retain_until<=now() ORDER BY retain_until LIMIT ?",
                UUID.class,
                limit);
    }

    // ---- helpers --------------------------------------------------------------------------

    private Document authorized(Actor actor, UUID id) {
        Optional<Document> d = load(id);
        if (d.isEmpty()) throw notFound();
        if (d.get().ownerUserId() != actor.userId() && !actor.privileged()) {
            audit(id, actor.userId(), "ACCESS_DENIED", null);
            throw notFound();
        }
        if (d.get().status() == Status.DELETED && !actor.privileged()) throw notFound();
        return d.get();
    }

    private Document lockVersion(UUID id, long version) {
        var rows = jdbc.query("SELECT * FROM document WHERE id=? FOR UPDATE", DocumentService::map, id);
        if (rows.isEmpty()) throw notFound();
        if (rows.getFirst().version() != version)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Document was changed; reload and try again");
        return rows.getFirst();
    }

    private Optional<Document> load(UUID id) {
        return jdbc.query("SELECT * FROM document WHERE id=?", DocumentService::map, id).stream()
                .findFirst();
    }

    private void audit(UUID id, long actor, String action, String detail) {
        jdbc.update(
                "INSERT INTO document_audit(document_id,actor_user_id,action,detail) VALUES (?,?,?,?)",
                id,
                actor,
                action,
                detail);
    }

    private static String reason(String reason) {
        if (reason == null || reason.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A reason is required");
        String r = reason.strip();
        if (r.length() > 300) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Reason is too long");
        return r;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found");
    }

    private static Document map(ResultSet r, int n) throws SQLException {
        return new Document(
                r.getObject("id", UUID.class),
                r.getLong("owner_user_id"),
                Category.valueOf(r.getString("category")),
                r.getString("title"),
                r.getString("file_name"),
                r.getString("content_type"),
                r.getLong("size_bytes"),
                r.getLong("version"),
                Status.valueOf(r.getString("status")),
                r.getBoolean("legal_hold"),
                ts(r, "created_at"),
                ts(r, "updated_at"),
                ts(r, "archived_at"),
                ts(r, "retain_until"),
                ts(r, "deleted_at"));
    }

    private static Instant ts(ResultSet r, String c) throws SQLException {
        Timestamp t = r.getTimestamp(c);
        return t == null ? null : t.toInstant();
    }
}
