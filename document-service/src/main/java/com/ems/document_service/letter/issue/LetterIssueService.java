package com.ems.document_service.letter.issue;

import com.ems.common.outbox.OutboxPublisher;
import com.ems.document_service.document.DocumentService;
import com.ems.document_service.document.DocumentService.Actor;
import com.ems.document_service.letter.LetterStatus;
import com.ems.document_service.letter.LetterType;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * PDF rendering and issue of HR-approved letter drafts.
 *
 * <ol>
 *   <li>HR asks for a PDF of the approved draft. A durable render job is queued (one per draft
 *       version); the {@link RenderWorker} renders it, stores it create-only and reads it back.
 *   <li>HR previews the stored PDF through a short-lived signed URL.
 *   <li>HR issues it. The stored PDF is read again and checked (hash, size, PDF structure, the
 *       letter's reference on every page) and the render must be of the draft that is still the
 *       approved, newest one. Only then, in one transaction, is the document registered, the
 *       immutable issued version written, the request moved to ISSUED and {@code
 *       document.letter.issued} published. Any failure leaves the request as it was.
 * </ol>
 *
 * <p>Editing or regenerating a draft clears its approval (item 46), so an older PDF can never be
 * issued. Nothing here signs the letter; the PDF says it is not digitally signed.
 */
@Service
public class LetterIssueService {
    static final long SYSTEM_ACTOR = 0;

    public record Render(
            UUID id,
            UUID draftId,
            int draftVersion,
            int templateVersion,
            String status,
            int attempts,
            int maxAttempts,
            String lastError,
            long requestedBy,
            Instant createdAt,
            Instant finishedAt,
            int layoutVersion,
            String renderer,
            String fileName,
            String sha256,
            Long sizeBytes,
            Integer pageCount,
            Instant generatedAt) {}

    public record Issued(
            UUID requestId,
            UUID documentId,
            UUID renderId,
            UUID draftId,
            int draftVersion,
            boolean aiAssisted,
            int templateVersion,
            int layoutVersion,
            String fileName,
            long sizeBytes,
            int pageCount,
            String sha256,
            Instant generatedAt,
            long issuedBy,
            Instant issuedAt) {}

    public record PdfOverview(
            UUID requestId,
            LetterStatus status,
            long requestVersion,
            UUID approvedDraftId,
            Integer approvedDraftVersion,
            boolean canPrepare,
            Render activeRender,
            Render issuableRender,
            List<Render> renders,
            Issued issued) {}

    public record Preview(String url, Instant expiresAt, String fileName) {}

    /** One render attempt's input, loaded fresh by the worker. */
    record Work(Render render, UUID leaseToken, String objectKey, UUID requestId, LetterRenderInput input) {}

    record LetterRenderInput(LetterType type, String body) {}

    private record Req(
            UUID id,
            long owner,
            LetterType type,
            LetterStatus status,
            long version,
            UUID currentDraft,
            UUID approvedDraft,
            UUID issueId) {}

    private final JdbcTemplate jdbc;
    private final LetterPdfRenderer renderer;
    private final LetterPdfStore store;
    private final DocumentService documents;
    private final OutboxPublisher outbox;
    private final RenderProperties props;

    public LetterIssueService(
            JdbcTemplate jdbc,
            LetterPdfRenderer renderer,
            LetterPdfStore store,
            DocumentService documents,
            OutboxPublisher outbox,
            RenderProperties props) {
        this.jdbc = jdbc;
        this.renderer = renderer;
        this.store = store;
        this.documents = documents;
        this.outbox = outbox;
        this.props = props;
    }

    // ---- HR -----------------------------------------------------------------------------------

    public PdfOverview overview(Actor actor, UUID id) {
        requireReviewer(actor);
        Req r = load(id, false);
        var renders = jdbc.query(
                "SELECT * FROM letter_render WHERE request_id=? ORDER BY created_at DESC LIMIT 20",
                LetterIssueService::render,
                id);
        Render active = renders.stream()
                .filter(x -> x.status().equals("QUEUED") || x.status().equals("RUNNING"))
                .findFirst()
                .orElse(null);
        Render issuable = r.status() == LetterStatus.DRAFT_READY && eligible(r)
                ? renders.stream()
                        .filter(x ->
                                x.status().equals("SUCCEEDED") && x.draftId().equals(r.approvedDraft()))
                        .findFirst()
                        .orElse(null)
                : null;
        boolean canPrepare = r.status() == LetterStatus.DRAFT_READY
                && eligible(r)
                && renders.stream()
                        .noneMatch(x -> x.draftId().equals(r.approvedDraft())
                                && !x.status().equals("FAILED"));
        Integer approvedVersion = r.approvedDraft() == null ? null : draftVersion(r.approvedDraft());
        return new PdfOverview(
                id,
                r.status(),
                r.version(),
                r.approvedDraft(),
                approvedVersion,
                canPrepare,
                active,
                issuable,
                renders,
                r.issueId() == null ? null : issued(id));
    }

    /**
     * Queues a PDF of the approved draft. Repeating the action for the same draft returns the
     * existing render instead of a second job.
     */
    @Transactional
    public PdfOverview prepare(Actor actor, UUID id, long version, UUID draftId) {
        requireReviewer(actor);
        Req r = load(id, true);
        notOwn(r, actor);
        if (r.status() == LetterStatus.ISSUED) throw conflict("This letter is already issued");
        if (r.status() != LetterStatus.DRAFT_READY || r.version() != version)
            throw conflict("The request was changed; reload and try again");
        if (!eligible(r) || !r.approvedDraft().equals(draftId))
            throw conflict("Only the approved, newest draft can be prepared as a PDF. Approve the draft first.");
        boolean exists = !jdbc.queryForList(
                        "SELECT id FROM letter_render WHERE draft_id=? AND status<>'FAILED'", UUID.class, draftId)
                .isEmpty();
        if (!exists) {
            var d = jdbc.queryForMap(
                    "SELECT version, template_id, template_version, body FROM letter_draft WHERE id=?", draftId);
            String body = (String) d.get("body");
            var content = content(r, body, LocalDate.now(props.zoneId()), (Integer) d.get("version"));
            var unresolved = LetterPdfRenderer.unresolved(body);
            if (!unresolved.isEmpty())
                throw conflict("The draft still contains placeholders: " + String.join(", ", unresolved));
            var bad = renderer.unsupported(LetterPdfRenderer.printable(content), false);
            if (!bad.isEmpty())
                throw conflict("The letter contains characters the PDF fonts cannot print (" + String.join(", ", bad)
                        + "). Edit the draft, or correct the source record.");
            int n = jdbc.queryForObject("SELECT count(*) FROM letter_render WHERE draft_id=?", Integer.class, draftId);
            UUID renderId = UUID.randomUUID();
            int draftVersion = (Integer) d.get("version");
            String fileName = slug(r.type()) + "-draft-v" + draftVersion + ".pdf";
            // Request row is locked, so this is serial; ON CONFLICT covers any other writer.
            jdbc.update(
                    "INSERT INTO letter_render(id,request_id,draft_id,draft_version,template_id,template_version,job_key,"
                            + "status,max_attempts,requested_by,layout_version,renderer,object_key,file_name)"
                            + " VALUES (?,?,?,?,?,?,?,'QUEUED',?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    renderId,
                    id,
                    draftId,
                    draftVersion,
                    d.get("template_id"),
                    d.get("template_version"),
                    draftId + ":r" + (n + 1),
                    props.maxAttempts(),
                    actor.userId(),
                    LetterPdfRenderer.LAYOUT_VERSION,
                    LetterPdfRenderer.RENDERER,
                    objectKey(r, renderId, fileName),
                    fileName);
        }
        return overview(actor, id);
    }

    /** A short-lived URL to a finished render, for HR to check before issuing. */
    public Preview preview(Actor actor, UUID id, UUID renderId) {
        requireReviewer(actor);
        Req r = load(id, false);
        notOwn(r, actor);
        var rows = jdbc.queryForList(
                "SELECT object_key, file_name FROM letter_render WHERE id=? AND request_id=? AND status='SUCCEEDED'",
                renderId,
                id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PDF not found");
        String url = signed((String) rows.getFirst().get("object_key"));
        return new Preview(url, Instant.now().plus(props.previewUrlTtl()), (String)
                rows.getFirst().get("file_name"));
    }

    /**
     * Issues the letter with one verified render of the approved draft. Nothing changes unless
     * every check passes.
     */
    @Transactional
    public PdfOverview issue(Actor actor, UUID id, long version, UUID renderId) {
        requireReviewer(actor);
        Req r = load(id, true);
        notOwn(r, actor);
        if (r.status() == LetterStatus.ISSUED) throw conflict("This letter is already issued");
        if (r.status() != LetterStatus.DRAFT_READY || r.version() != version)
            throw conflict("The request was changed; reload and try again");
        var renders = jdbc.query(
                "SELECT * FROM letter_render WHERE id=? AND request_id=?", LetterIssueService::render, renderId, id);
        if (renders.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PDF not found");
        Render pdf = renders.getFirst();
        if (!pdf.status().equals("SUCCEEDED")) throw conflict("This PDF is not ready");
        if (!eligible(r) || !pdf.draftId().equals(r.approvedDraft()))
            throw conflict(
                    "The approved draft changed after this PDF was prepared. Prepare a PDF of the approved draft.");
        String key = jdbc.queryForObject("SELECT object_key FROM letter_render WHERE id=?", String.class, renderId);
        verifyStored(key, pdf, id);
        UUID documentId;
        try {
            documentId = documents
                    .register(
                            new DocumentService.NewDocument(
                                    r.owner(),
                                    DocumentService.Category.EMPLOYMENT_LETTER,
                                    r.type().label() + " letter",
                                    pdf.fileName(),
                                    "application/pdf",
                                    key),
                            actor.userId())
                    .id();
        } catch (IllegalArgumentException e) {
            throw conflict("The letter cannot be filed for this employee: " + e.getMessage());
        }
        UUID issueId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO letter_issue(id,request_id,render_id,draft_id,document_id,sha256,issued_by) VALUES (?,?,?,?,?,?,?)",
                issueId,
                id,
                renderId,
                pdf.draftId(),
                documentId,
                pdf.sha256(),
                actor.userId());
        int n = jdbc.update(
                "UPDATE letter_request SET status='ISSUED', issue_id=?, version=version+1, updated_at=now()"
                        + " WHERE id=? AND status='DRAFT_READY' AND version=? AND approved_draft_id=? AND current_draft_id=?",
                issueId,
                id,
                version,
                pdf.draftId(),
                pdf.draftId());
        if (n != 1) throw conflict("The request was changed; reload and try again");
        jdbc.update(
                "INSERT INTO letter_request_history(request_id,from_status,to_status,actor_user_id,reason) VALUES (?,?,?,?,?)",
                id,
                LetterStatus.DRAFT_READY.name(),
                LetterStatus.ISSUED.name(),
                actor.userId(),
                "Issued draft v" + pdf.draftVersion() + " as PDF (" + pdf.pageCount() + " page"
                        + (pdf.pageCount() == 1 ? "" : "s") + ", sha256 "
                        + pdf.sha256().substring(0, 12) + "…)");
        var payload = new LinkedHashMap<String, Object>();
        payload.put("requestId", id.toString());
        payload.put("employeeId", r.owner());
        payload.put("letterType", r.type().name());
        payload.put("status", LetterStatus.ISSUED.name());
        payload.put("version", version + 1);
        payload.put("documentId", documentId.toString());
        payload.put("issuedAt", Instant.now().toString());
        outbox.publish("letter-request", id.toString(), "document.letter.issued", payload);
        return overview(actor, id);
    }

    // ---- owner and HR -------------------------------------------------------------------------

    /** The issued version, for the owner and HR. Anyone else, or a letter not issued: 404. */
    public Issued issuedFor(Actor actor, UUID id) {
        var owner = jdbc.queryForList("SELECT owner_user_id FROM letter_request WHERE id=?", Long.class, id);
        if (owner.isEmpty() || (owner.getFirst() != actor.userId() && !actor.privileged()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Letter request not found");
        Issued i = issued(id);
        if (i == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This letter has not been issued");
        return i;
    }

    /** A signed URL for the issued PDF, through the document service's checks and audit. */
    public DocumentService.Download download(Actor actor, UUID id) {
        return documents.download(actor, issuedFor(actor, id).documentId());
    }

    // ---- worker -------------------------------------------------------------------------------

    @Transactional
    public int reapExhausted() {
        var ids = jdbc.queryForList(
                "SELECT id FROM letter_render WHERE status='RUNNING' AND locked_until<now() AND attempts>=max_attempts"
                        + " ORDER BY created_at LIMIT 50 FOR UPDATE SKIP LOCKED",
                UUID.class);
        for (UUID job : ids) {
            UUID token = jdbc.queryForObject("SELECT lease_token FROM letter_render WHERE id=?", UUID.class, job);
            fail(job, token, "worker_lost", "The render attempt stopped before finishing", false);
        }
        return ids.size();
    }

    @Transactional
    public Optional<Work> claim() {
        UUID token = UUID.randomUUID();
        var claimed = jdbc.query(
                "UPDATE letter_render SET status='RUNNING', attempts=attempts+1, lease_token=?,"
                        + " locked_until=now()+make_interval(secs => ?), updated_at=now()"
                        + " WHERE id=(SELECT id FROM letter_render"
                        + "  WHERE (status='QUEUED' AND next_attempt_at<=now())"
                        + "     OR (status='RUNNING' AND locked_until<now() AND attempts<max_attempts)"
                        + "  ORDER BY next_attempt_at, created_at LIMIT 1 FOR UPDATE SKIP LOCKED)"
                        + " RETURNING *",
                (rs, n) -> Map.entry(render(rs, n), rs.getString("object_key")),
                token,
                (double) props.lease().toSeconds());
        if (claimed.isEmpty()) return Optional.empty();
        Render job = claimed.getFirst().getKey();
        UUID requestId = jdbc.queryForObject("SELECT request_id FROM letter_render WHERE id=?", UUID.class, job.id());
        String type = jdbc.queryForObject("SELECT letter_type FROM letter_request WHERE id=?", String.class, requestId);
        String body = jdbc.queryForObject("SELECT body FROM letter_draft WHERE id=?", String.class, job.draftId());
        return Optional.of(new Work(
                job,
                token,
                claimed.getFirst().getValue(),
                requestId,
                new LetterRenderInput(LetterType.valueOf(type), body)));
    }

    /** What to print for one attempt. The letter date is the day the PDF is prepared. */
    LetterPdfRenderer.Content content(Work w, LocalDate date) {
        return new LetterPdfRenderer.Content(
                w.input().type().label(),
                props.organisationName(),
                w.input().body(),
                date,
                w.requestId().toString(),
                w.render().draftVersion());
    }

    LetterPdfRenderer.Verified verify(Work w, byte[] stored) {
        return renderer.verify(stored, w.requestId().toString(), w.render().draftVersion());
    }

    /** Records the stored, read-back PDF, only if this worker still holds the lease. */
    @Transactional
    public boolean complete(Work w, String sha256, long size, int pages, Instant generatedAt) {
        if (!holds(w.render().id(), w.leaseToken())) return false;
        jdbc.update(
                "UPDATE letter_render SET status='SUCCEEDED', sha256=?, size_bytes=?, page_count=?, generated_at=?,"
                        + " lease_token=NULL, locked_until=NULL, finished_at=now(), updated_at=now() WHERE id=?",
                sha256,
                size,
                pages,
                Timestamp.from(generatedAt),
                w.render().id());
        return true;
    }

    @Transactional
    public boolean fail(UUID jobId, UUID token, String code, String message, boolean retryable) {
        if (!holds(jobId, token)) return false;
        var j = jdbc.query("SELECT * FROM letter_render WHERE id=?", LetterIssueService::render, jobId)
                .getFirst();
        String error = code + ": " + message;
        if (error.length() > 300) error = error.substring(0, 300);
        if (retryable && j.attempts() < j.maxAttempts()) {
            jdbc.update(
                    "UPDATE letter_render SET status='QUEUED', lease_token=NULL, locked_until=NULL, last_error=?,"
                            + " next_attempt_at=now()+make_interval(secs => ?), updated_at=now() WHERE id=?",
                    error,
                    props.retryBackoff().toMillis() * j.attempts() / 1000.0,
                    jobId);
        } else {
            jdbc.update(
                    "UPDATE letter_render SET status='FAILED', last_error=?, lease_token=NULL, locked_until=NULL,"
                            + " finished_at=now(), updated_at=now() WHERE id=?",
                    error,
                    jobId);
        }
        return true;
    }

    // ---- internals ----------------------------------------------------------------------------

    private void verifyStored(String key, Render pdf, UUID requestId) {
        byte[] bytes;
        try {
            bytes = store.read(key);
        } catch (LetterPdfStore.StorageUnavailable e) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Document storage is unavailable; nothing was issued. Try again.");
        } catch (IllegalStateException e) {
            throw conflict("The stored PDF could not be verified (" + e.getMessage() + "); nothing was issued.");
        }
        String problem = null;
        if (bytes.length != pdf.sizeBytes()) problem = "size differs";
        else if (!sha256(bytes).equals(pdf.sha256())) problem = "content hash differs";
        else {
            try {
                if (renderer.verify(bytes, requestId.toString(), pdf.draftVersion())
                                .pages()
                        != pdf.pageCount()) problem = "page count differs";
            } catch (IllegalStateException e) {
                problem = e.getMessage();
            }
        }
        if (problem != null)
            throw conflict("The stored PDF could not be verified (" + problem + "); nothing was issued.");
    }

    private String signed(String key) {
        try {
            return store.signedUrl(key, props.previewUrlTtl());
        } catch (LetterPdfStore.StorageUnavailable e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
        }
    }

    private Issued issued(UUID requestId) {
        return jdbc
                .query(
                        "SELECT i.*, r.draft_version, r.template_version, r.layout_version, r.file_name, r.size_bytes,"
                                + " r.page_count, r.generated_at, d.ai_assisted FROM letter_issue i"
                                + " JOIN letter_render r ON r.id=i.render_id JOIN letter_draft d ON d.id=i.draft_id"
                                + " WHERE i.request_id=?",
                        (rs, n) -> new Issued(
                                requestId,
                                rs.getObject("document_id", UUID.class),
                                rs.getObject("render_id", UUID.class),
                                rs.getObject("draft_id", UUID.class),
                                rs.getInt("draft_version"),
                                rs.getBoolean("ai_assisted"),
                                rs.getInt("template_version"),
                                rs.getInt("layout_version"),
                                rs.getString("file_name"),
                                rs.getLong("size_bytes"),
                                rs.getInt("page_count"),
                                rs.getString("sha256"),
                                ts(rs.getTimestamp("generated_at")),
                                rs.getLong("issued_by"),
                                ts(rs.getTimestamp("issued_at"))),
                        requestId)
                .stream()
                .findFirst()
                .orElse(null);
    }

    private LetterPdfRenderer.Content content(Req r, String body, LocalDate date, int draftVersion) {
        return new LetterPdfRenderer.Content(
                r.type().label(), props.organisationName(), body, date, r.id().toString(), draftVersion);
    }

    private static boolean eligible(Req r) {
        return r.approvedDraft() != null && r.approvedDraft().equals(r.currentDraft());
    }

    private int draftVersion(UUID draft) {
        return jdbc.queryForObject("SELECT version FROM letter_draft WHERE id=?", Integer.class, draft);
    }

    private boolean holds(UUID jobId, UUID token) {
        return !jdbc.queryForList(
                        "SELECT id FROM letter_render WHERE id=? AND status='RUNNING' AND lease_token=? FOR UPDATE",
                        UUID.class,
                        jobId,
                        token)
                .isEmpty();
    }

    static String objectKey(Req r, UUID renderId, String fileName) {
        return "documents/" + r.owner() + "/letters/" + r.id() + "/" + renderId + "/" + fileName;
    }

    private static String slug(LetterType t) {
        return t.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Req load(UUID id, boolean lock) {
        return jdbc
                .query(
                        "SELECT * FROM letter_request WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                        (rs, n) -> new Req(
                                rs.getObject("id", UUID.class),
                                rs.getLong("owner_user_id"),
                                LetterType.valueOf(rs.getString("letter_type")),
                                LetterStatus.valueOf(rs.getString("status")),
                                rs.getLong("version"),
                                rs.getObject("current_draft_id", UUID.class),
                                rs.getObject("approved_draft_id", UUID.class),
                                rs.getObject("issue_id", UUID.class)),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Letter request not found"));
    }

    private static Render render(ResultSet rs, int n) throws SQLException {
        return new Render(
                rs.getObject("id", UUID.class),
                rs.getObject("draft_id", UUID.class),
                rs.getInt("draft_version"),
                rs.getInt("template_version"),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getString("last_error"),
                rs.getLong("requested_by"),
                ts(rs.getTimestamp("created_at")),
                ts(rs.getTimestamp("finished_at")),
                rs.getInt("layout_version"),
                rs.getString("renderer"),
                rs.getString("file_name"),
                rs.getString("sha256"),
                (Long) rs.getObject("size_bytes"),
                (Integer) rs.getObject("page_count"),
                ts(rs.getTimestamp("generated_at")));
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static void notOwn(Req r, Actor actor) {
        if (r.owner() == actor.userId())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot issue a letter for your own request");
    }

    private static void requireReviewer(Actor actor) {
        if (!actor.privileged()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
