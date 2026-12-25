-- Item 46: draft generation for approved letter requests.
--
-- A generation job is a durable row: the worker claims it with a lease, so a restarted service
-- picks up a job whose lease ran out. job_key = "<requestId>:v<request version>", so the same
-- generate action can never create two jobs, and at most one job per request is active at a time.
CREATE TABLE letter_generation_job (
 id uuid PRIMARY KEY,
 request_id uuid NOT NULL REFERENCES letter_request(id),
 job_key varchar(80) NOT NULL UNIQUE,
 generator varchar(20) NOT NULL CHECK (generator IN ('TEMPLATE','AI')),
 status varchar(20) NOT NULL CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
 attempts int NOT NULL DEFAULT 0 CHECK (attempts >= 0),
 max_attempts int NOT NULL CHECK (max_attempts BETWEEN 1 AND 10),
 next_attempt_at timestamptz NOT NULL DEFAULT now(),
 lease_token uuid,
 locked_until timestamptz,
 -- Short, fixed failure codes and messages written by this service; never provider bodies.
 last_error varchar(300),
 requested_by bigint NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(),
 finished_at timestamptz,
 CHECK ((status = 'RUNNING') = (lease_token IS NOT NULL AND locked_until IS NOT NULL)),
 CHECK ((status IN ('SUCCEEDED','FAILED')) = (finished_at IS NOT NULL))
);
CREATE UNIQUE INDEX letter_generation_job_one_active ON letter_generation_job (request_id)
 WHERE status IN ('QUEUED','RUNNING');
CREATE INDEX letter_generation_job_due ON letter_generation_job (status, next_attempt_at, created_at);
CREATE INDEX letter_generation_job_request ON letter_generation_job (request_id, created_at DESC);

-- Every draft version is immutable. A generated draft keeps its generator, model and template
-- version; an HR edit is a new version that points at the draft it was edited from.
-- fields = structured {subject, salutation, paragraphs[], closing} with {{placeholders}};
-- body = the text HR reads and approves, with the approved facts filled in.
CREATE TABLE letter_draft (
 id uuid PRIMARY KEY,
 request_id uuid NOT NULL REFERENCES letter_request(id),
 version int NOT NULL CHECK (version > 0),
 source varchar(20) NOT NULL CHECK (source IN ('TEMPLATE','AI','HR_EDIT')),
 ai_assisted boolean NOT NULL,
 generator_id varchar(100) NOT NULL,
 model varchar(100),
 template_id uuid NOT NULL REFERENCES letter_template(id),
 template_version int NOT NULL,
 job_id uuid REFERENCES letter_generation_job(id),
 based_on_draft_id uuid REFERENCES letter_draft(id),
 fields jsonb,
 body text NOT NULL CHECK (length(body) BETWEEN 1 AND 20000),
 created_by bigint NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 UNIQUE (request_id, version),
 CHECK ((source = 'HR_EDIT') = (based_on_draft_id IS NOT NULL)),
 CHECK (source = 'HR_EDIT' OR job_id IS NOT NULL),
 CHECK (source <> 'AI' OR (ai_assisted AND model IS NOT NULL))
);
-- A job produces at most one draft, even if a stale worker tries to finish it again.
CREATE UNIQUE INDEX letter_draft_one_per_job ON letter_draft (job_id) WHERE job_id IS NOT NULL;
CREATE TRIGGER letter_draft_immutable BEFORE UPDATE OR DELETE ON letter_draft
 FOR EACH ROW EXECUTE FUNCTION document_audit_append_only();

-- HR's explicit approval of one draft version. Append-only; approving never issues the letter.
CREATE TABLE letter_draft_approval (
 draft_id uuid PRIMARY KEY REFERENCES letter_draft(id),
 request_id uuid NOT NULL REFERENCES letter_request(id),
 approved_by bigint NOT NULL,
 approved_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TRIGGER letter_draft_approval_append_only BEFORE UPDATE OR DELETE ON letter_draft_approval
 FOR EACH ROW EXECUTE FUNCTION document_audit_append_only();

-- The request points at its newest draft and, once HR approves one, at that approved draft.
-- A newer draft (edit or regeneration) clears the approval: approval is for one exact text.
ALTER TABLE letter_request ADD COLUMN current_draft_id uuid REFERENCES letter_draft(id);
ALTER TABLE letter_request ADD COLUMN approved_draft_id uuid REFERENCES letter_draft(id);
ALTER TABLE letter_request ADD CONSTRAINT letter_request_approved_is_current
 CHECK (approved_draft_id IS NULL OR approved_draft_id = current_draft_id);
ALTER TABLE letter_request ADD CONSTRAINT letter_request_draft_status
 CHECK (current_draft_id IS NULL OR status IN ('DRAFT_READY','GENERATING','GENERATION_FAILED','ISSUED','CANCELLED'));
