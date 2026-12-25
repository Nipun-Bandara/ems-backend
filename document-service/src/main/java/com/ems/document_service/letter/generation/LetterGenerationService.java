package com.ems.document_service.letter.generation;

import com.ems.document_service.document.DocumentService.Actor;
import com.ems.document_service.letter.LetterFacts;
import com.ems.document_service.letter.LetterFacts.Snapshot;
import com.ems.document_service.letter.LetterStatus;
import com.ems.document_service.letter.LetterTemplates;
import com.ems.document_service.letter.LetterType;
import com.ems.document_service.letter.generation.LetterDraftGenerator.DraftFields;
import com.ems.document_service.letter.generation.LetterDraftGenerator.DraftInput;
import com.ems.document_service.letter.generation.LetterDraftGenerator.Kind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Draft generation for approved letter requests: HR queues a job (deterministic template or
 * AI-assisted, chosen explicitly), the {@link GenerationWorker} runs it, and HR edits and
 * approves the resulting immutable draft versions. Nothing here issues a letter.
 *
 * <p>Everything is HR-only (HR_MANAGER / SYSTEM_ADMIN), checked for every request id, and HR
 * cannot generate, edit or approve a draft of their own request.
 */
@Service
public class LetterGenerationService {
    /** History actor for transitions the worker makes (same convention as system templates). */
    public static final long SYSTEM_ACTOR = 0;

    public record Job(
            UUID id,
            UUID requestId,
            Kind generator,
            String status,
            int attempts,
            int maxAttempts,
            Instant nextAttemptAt,
            String lastError,
            long requestedBy,
            Instant createdAt,
            Instant finishedAt) {}

    public record Draft(
            UUID id,
            int version,
            String source,
            boolean aiAssisted,
            String generatorId,
            String model,
            UUID templateId,
            int templateVersion,
            UUID basedOnDraftId,
            String body,
            long createdBy,
            Instant createdAt,
            Long approvedBy,
            Instant approvedAt) {}

    public record GeneratorInfo(Kind kind, String label, boolean available, String model, String dataShared) {}

    public record Overview(
            UUID requestId,
            LetterStatus status,
            long requestVersion,
            List<GeneratorInfo> generators,
            Job activeJob,
            List<Job> jobs,
            List<Draft> drafts,
            UUID currentDraftId,
            UUID approvedDraftId) {}

    /** What the worker needs to run one job. Loaded fresh for every attempt. */
    record Work(
            Job job,
            UUID leaseToken,
            LetterType type,
            LetterTemplates.Template template,
            Snapshot approved,
            String recipient,
            String purpose) {}

    private record Req(
            UUID id,
            long owner,
            LetterType type,
            LetterStatus status,
            long version,
            UUID templateId,
            String recipient,
            String purpose,
            Snapshot approved,
            UUID currentDraft,
            UUID approvedDraft) {}

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final LetterTemplates templates;
    private final GenerationProperties props;
    private final GenerationConfig.AiDrafting ai;

    public LetterGenerationService(
            JdbcTemplate jdbc,
            JsonMapper json,
            LetterTemplates templates,
            GenerationProperties props,
            GenerationConfig.AiDrafting ai) {
        this.jdbc = jdbc;
        this.json = json;
        this.templates = templates;
        this.props = props;
        this.ai = ai;
    }

    // ---- HR -----------------------------------------------------------------------------------

    public Overview overview(Actor actor, UUID id) {
        requireReviewer(actor);
        Req r = load(id, false);
        var jobs = jdbc.query(
                "SELECT * FROM letter_generation_job WHERE request_id=? ORDER BY created_at DESC LIMIT 20",
                LetterGenerationService::job,
                id);
        var active = jobs.stream()
                .filter(j -> j.status().equals("QUEUED") || j.status().equals("RUNNING"))
                .findFirst()
                .orElse(null);
        return new Overview(
                id,
                r.status(),
                r.version(),
                generators(),
                active,
                jobs,
                drafts(id),
                r.currentDraft(),
                r.approvedDraft());
    }

    public List<GeneratorInfo> generators() {
        var aiGen = ai.generator();
        return List.of(
                new GeneratorInfo(
                        Kind.TEMPLATE, "Template (deterministic)", true, null, "Nothing leaves this service."),
                new GeneratorInfo(
                        Kind.AI,
                        "AI-assisted wording",
                        aiGen.isPresent(),
                        aiGen.map(AnthropicDraftGenerator::model).orElse(null),
                        props.ai().sharePurpose()
                                ? "The letter type, the template text with placeholders, and the employee's purpose text. No names, dates or other employee facts."
                                : "The letter type and the template text with placeholders. No employee data."));
    }

    /**
     * Queues one generation job. Allowed from APPROVED_FOR_GENERATION, GENERATION_FAILED (retry)
     * and DRAFT_READY (regenerate). The request version is compare-and-set, the job key is
     * unique per request version, and only one job per request may be active, so repeating the
     * action cannot create a second job.
     */
    @Transactional
    public Overview generate(Actor actor, UUID id, long version, Kind kind) {
        requireReviewer(actor);
        if (kind == null) throw bad("Choose a generator");
        Req r = load(id, true);
        if (r.owner() == actor.userId())
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "You cannot generate a letter for your own request");
        if (r.status() == LetterStatus.GENERATING)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A draft is already being generated");
        if (r.status() != LetterStatus.APPROVED_FOR_GENERATION
                && r.status() != LetterStatus.GENERATION_FAILED
                && r.status() != LetterStatus.DRAFT_READY)
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Drafts can only be generated for requests approved for generation");
        if (r.approved() == null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This request has no approved facts");
        if (kind == Kind.AI && ai.generator().isEmpty())
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "AI-assisted drafting is not configured. Deterministic template generation is available.");
        long next = cas(
                r,
                version,
                LetterStatus.GENERATING,
                ",approved_draft_id=NULL",
                actor.userId(),
                (kind == Kind.AI ? "AI-assisted" : "Template") + " draft generation queued");
        try {
            jdbc.update(
                    "INSERT INTO letter_generation_job(id,request_id,job_key,generator,status,max_attempts,requested_by)"
                            + " VALUES (?,?,?,?,'QUEUED',?,?)",
                    UUID.randomUUID(),
                    id,
                    id + ":v" + next,
                    kind.name(),
                    props.maxAttempts(),
                    actor.userId());
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A draft is already being generated");
        }
        return overview(actor, id);
    }

    /** Saves HR's edited text as the next immutable draft version. Clears any earlier approval. */
    @Transactional
    public Overview edit(Actor actor, UUID id, UUID draftId, long version, String body) {
        requireReviewer(actor);
        Req r = load(id, true);
        Draft base = draftOf(r, actor, draftId);
        if (body == null || body.isBlank()) throw bad("The letter text is required");
        String text = body.replace("\r\n", "\n").strip();
        if (text.length() > DraftRules.MAX_BODY) throw bad("The letter text is too long");
        if (DraftRules.hasControlCharacters(text)) throw bad("The letter text contains control characters");
        var template = templates.get(r.templateId());
        var unknown = LetterFacts.placeholders(text).stream()
                .filter(p -> !p.equals(DraftRules.ISSUE_DATE))
                .toList();
        if (!unknown.isEmpty()) throw bad("Only {{letter.date}} may stay as a placeholder");
        var missing =
                DraftRules.missingAfterEdit(text, r.approved(), new HashSet<>(template.placeholders()), r.recipient());
        if (!missing.isEmpty())
            throw bad("The edited text no longer contains the approved " + String.join(", ", missing)
                    + ". Keep the approved facts exactly as shown.");
        if (text.equals(base.body())) throw bad("Nothing changed");
        UUID draft = insertDraft(
                id,
                "HR_EDIT",
                base.aiAssisted(),
                base.generatorId(),
                base.model(),
                template,
                null,
                base.id(),
                null,
                text,
                actor.userId());
        cas(
                r,
                version,
                LetterStatus.DRAFT_READY,
                ",current_draft_id=?,approved_draft_id=NULL",
                actor.userId(),
                "Draft v" + versionOf(draft) + " edited by HR",
                draft);
        return overview(actor, id);
    }

    /** HR's explicit approval of the newest draft. The letter is not issued by this. */
    @Transactional
    public Overview approve(Actor actor, UUID id, UUID draftId, long version) {
        requireReviewer(actor);
        Req r = load(id, true);
        Draft d = draftOf(r, actor, draftId);
        if (d.id().equals(r.approvedDraft()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This draft is already approved");
        jdbc.update(
                "INSERT INTO letter_draft_approval(draft_id,request_id,approved_by) VALUES (?,?,?)",
                d.id(),
                id,
                actor.userId());
        cas(
                r,
                version,
                LetterStatus.DRAFT_READY,
                ",approved_draft_id=?",
                actor.userId(),
                "Draft v" + d.version() + (d.aiAssisted() ? " (AI-assisted)" : "") + " approved; not issued",
                d.id());
        return overview(actor, id);
    }

    // ---- worker -------------------------------------------------------------------------------

    /**
     * Fails jobs whose last attempt died with its worker (lease expired) and that have no
     * attempts left. Returns how many were failed.
     */
    @Transactional
    public int reapExhausted() {
        var ids = jdbc.queryForList(
                "SELECT id FROM letter_generation_job WHERE status='RUNNING' AND locked_until<now() AND attempts>=max_attempts"
                        + " ORDER BY created_at LIMIT 50 FOR UPDATE SKIP LOCKED",
                UUID.class);
        for (UUID job : ids) {
            UUID token =
                    jdbc.queryForObject("SELECT lease_token FROM letter_generation_job WHERE id=?", UUID.class, job);
            fail(job, token, "worker_lost", "The generation attempt stopped before finishing", false);
        }
        return ids.size();
    }

    /**
     * Claims the next due job: a queued job whose retry time has come, or a running job whose
     * lease expired (its worker stopped) and that still has attempts left. Each claim is a new
     * attempt with a new lease token.
     */
    @Transactional
    public Optional<Work> claim() {
        UUID token = UUID.randomUUID();
        var claimed = jdbc.query(
                "UPDATE letter_generation_job SET status='RUNNING', attempts=attempts+1, lease_token=?,"
                        + " locked_until=now()+make_interval(secs => ?), updated_at=now()"
                        + " WHERE id=(SELECT id FROM letter_generation_job"
                        + "  WHERE (status='QUEUED' AND next_attempt_at<=now())"
                        + "     OR (status='RUNNING' AND locked_until<now() AND attempts<max_attempts)"
                        + "  ORDER BY next_attempt_at, created_at LIMIT 1 FOR UPDATE SKIP LOCKED)"
                        + " RETURNING *",
                LetterGenerationService::job,
                token,
                (double) props.lease().toSeconds());
        if (claimed.isEmpty()) return Optional.empty();
        Job j = claimed.getFirst();
        Req r = load(j.requestId(), false);
        return Optional.of(
                new Work(j, token, r.type(), templates.get(r.templateId()), r.approved(), r.recipient(), r.purpose()));
    }

    /** Input for a generator: the template and placeholder names, never employee fact values. */
    DraftInput input(Work w) {
        var allowed = new LinkedHashSet<>(w.template().placeholders());
        var required = new LinkedHashSet<String>();
        for (String p : allowed) if (LetterFacts.employmentFact(p) || p.equals(DraftRules.ISSUE_DATE)) required.add(p);
        required.addAll(w.type().requiredPlaceholders());
        return new DraftInput(
                w.type(),
                w.template().title(),
                w.template().body(),
                w.template().version(),
                Set.copyOf(allowed),
                Set.copyOf(required),
                props.ai().sharePurpose() ? w.purpose() : null);
    }

    /**
     * Stores the draft and marks the request DRAFT_READY, only if this worker still holds the
     * job's lease. A stale worker (its lease was taken over) changes nothing.
     */
    @Transactional
    public boolean complete(Work w, LetterDraftGenerator.Result result, String body) {
        if (!holds(w.job().id(), w.leaseToken())) return false;
        Req r = load(w.job().requestId(), true);
        if (r.status() != LetterStatus.GENERATING) {
            finish(w.job().id(), "FAILED", "request_changed: the request is no longer generating");
            return false;
        }
        UUID draft = insertDraft(
                r.id(),
                w.job().generator().name(),
                w.job().generator() == Kind.AI,
                result.generatorId(),
                result.model(),
                w.template(),
                w.job().id(),
                null,
                result.fields(),
                body,
                w.job().requestedBy());
        finish(w.job().id(), "SUCCEEDED", null);
        cas(
                r,
                r.version(),
                LetterStatus.DRAFT_READY,
                ",current_draft_id=?,approved_draft_id=NULL",
                SYSTEM_ACTOR,
                "Draft v" + versionOf(draft) + " ready ("
                        + (w.job().generator() == Kind.AI ? "AI-assisted" : "template") + ")",
                draft);
        return true;
    }

    /** Records a failed attempt: requeue with backoff if allowed, else fail the job and request. */
    @Transactional
    public boolean fail(UUID jobId, UUID token, String code, String message, boolean retryable) {
        if (!holds(jobId, token)) return false;
        var j = jdbc.query("SELECT * FROM letter_generation_job WHERE id=?", LetterGenerationService::job, jobId)
                .getFirst();
        String error = (code + ": " + message);
        if (error.length() > 300) error = error.substring(0, 300);
        if (retryable && j.attempts() < j.maxAttempts()) {
            long backoff = props.retryBackoff().toMillis() * j.attempts();
            jdbc.update(
                    "UPDATE letter_generation_job SET status='QUEUED', lease_token=NULL, locked_until=NULL, last_error=?,"
                            + " next_attempt_at=now()+make_interval(secs => ?), updated_at=now() WHERE id=?",
                    error,
                    backoff / 1000.0,
                    jobId);
            return true;
        }
        finish(jobId, "FAILED", error);
        Req r = load(j.requestId(), true);
        if (r.status() == LetterStatus.GENERATING)
            cas(
                    r,
                    r.version(),
                    LetterStatus.GENERATION_FAILED,
                    "",
                    SYSTEM_ACTOR,
                    "Draft generation failed (" + code + ")");
        return true;
    }

    // ---- internals ----------------------------------------------------------------------------

    private boolean holds(UUID jobId, UUID token) {
        var held = jdbc.queryForList(
                "SELECT id FROM letter_generation_job WHERE id=? AND status='RUNNING' AND lease_token=? FOR UPDATE",
                UUID.class,
                jobId,
                token);
        return !held.isEmpty();
    }

    private void finish(UUID jobId, String status, String error) {
        jdbc.update(
                "UPDATE letter_generation_job SET status=?, last_error=COALESCE(?,last_error), lease_token=NULL,"
                        + " locked_until=NULL, finished_at=now(), updated_at=now() WHERE id=?",
                status,
                error,
                jobId);
    }

    private Draft draftOf(Req r, Actor actor, UUID draftId) {
        if (r.owner() == actor.userId())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot review a draft of your own request");
        var d = drafts(r.id()).stream()
                .filter(x -> x.id().equals(draftId))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Draft not found"));
        if (r.status() != LetterStatus.DRAFT_READY)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No draft is ready for this request");
        if (!d.id().equals(r.currentDraft()))
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "A newer draft exists; reload and use the newest one");
        return d;
    }

    private UUID insertDraft(
            UUID requestId,
            String source,
            boolean aiAssisted,
            String generatorId,
            String model,
            LetterTemplates.Template template,
            UUID jobId,
            UUID basedOn,
            DraftFields fields,
            String body,
            long createdBy) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO letter_draft(id,request_id,version,source,ai_assisted,generator_id,model,template_id,"
                        + "template_version,job_id,based_on_draft_id,fields,body,created_by)"
                        + " VALUES (?,?,(SELECT COALESCE(max(version),0)+1 FROM letter_draft WHERE request_id=?),?,?,?,?,?,?,?,?,?::jsonb,?,?)",
                id,
                requestId,
                requestId,
                source,
                aiAssisted,
                generatorId,
                model,
                template.id(),
                template.version(),
                jobId,
                basedOn,
                fields == null ? null : json.writeValueAsString(fields),
                body,
                createdBy);
        return id;
    }

    private int versionOf(UUID draft) {
        return jdbc.queryForObject("SELECT version FROM letter_draft WHERE id=?", Integer.class, draft);
    }

    /** Compare-and-set on (status, version), plus an immutable history row. Returns the new version. */
    private long cas(
            Req r, long version, LetterStatus to, String extraSet, long actor, String reason, Object... extra) {
        if (r.status() != to && !r.status().canMoveTo(to))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid status change");
        var args = new ArrayList<Object>();
        args.add(to.name());
        args.addAll(Arrays.asList(extra));
        args.add(r.id());
        args.add(r.status().name());
        args.add(version);
        int n = jdbc.update(
                "UPDATE letter_request SET status=?" + extraSet
                        + ",version=version+1,updated_at=now() WHERE id=? AND status=? AND version=?",
                args.toArray());
        if (n != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The request was changed; reload and try again");
        jdbc.update(
                "INSERT INTO letter_request_history(request_id,from_status,to_status,actor_user_id,reason) VALUES (?,?,?,?,?)",
                r.id(),
                r.status().name(),
                to.name(),
                actor,
                reason.length() > 500 ? reason.substring(0, 500) : reason);
        return version + 1;
    }

    private List<Draft> drafts(UUID requestId) {
        return jdbc.query(
                "SELECT d.*, a.approved_by, a.approved_at FROM letter_draft d LEFT JOIN letter_draft_approval a"
                        + " ON a.draft_id=d.id WHERE d.request_id=? ORDER BY d.version DESC",
                (rs, n) -> new Draft(
                        rs.getObject("id", UUID.class),
                        rs.getInt("version"),
                        rs.getString("source"),
                        rs.getBoolean("ai_assisted"),
                        rs.getString("generator_id"),
                        rs.getString("model"),
                        rs.getObject("template_id", UUID.class),
                        rs.getInt("template_version"),
                        rs.getObject("based_on_draft_id", UUID.class),
                        rs.getString("body"),
                        rs.getLong("created_by"),
                        rs.getTimestamp("created_at").toInstant(),
                        (Long) rs.getObject("approved_by"),
                        ts(rs.getTimestamp("approved_at"))),
                requestId);
    }

    private Req load(UUID id, boolean lock) {
        return jdbc
                .query(
                        "SELECT * FROM letter_request WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                        (rs, n) -> {
                            String approved = rs.getString("approved_facts");
                            return new Req(
                                    rs.getObject("id", UUID.class),
                                    rs.getLong("owner_user_id"),
                                    LetterType.valueOf(rs.getString("letter_type")),
                                    LetterStatus.valueOf(rs.getString("status")),
                                    rs.getLong("version"),
                                    rs.getObject("template_id", UUID.class),
                                    rs.getString("recipient"),
                                    rs.getString("purpose"),
                                    approved == null ? null : json.readValue(approved, Snapshot.class),
                                    rs.getObject("current_draft_id", UUID.class),
                                    rs.getObject("approved_draft_id", UUID.class));
                        },
                        id)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Letter request not found"));
    }

    private static Job job(ResultSet rs, int n) throws SQLException {
        return new Job(
                rs.getObject("id", UUID.class),
                rs.getObject("request_id", UUID.class),
                Kind.valueOf(rs.getString("generator")),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                ts(rs.getTimestamp("next_attempt_at")),
                rs.getString("last_error"),
                rs.getLong("requested_by"),
                ts(rs.getTimestamp("created_at")),
                ts(rs.getTimestamp("finished_at")));
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static void requireReviewer(Actor actor) {
        if (!actor.privileged()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not permitted");
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
