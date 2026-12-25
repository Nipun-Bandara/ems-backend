-- Item 47: PDF rendering and issue of HR-approved letter drafts.
--
-- A render is a durable job that turns one approved, immutable draft version into a PDF in the
-- private ems-documents bucket. Its object key is fixed when the job is queued and written
-- create-only, so a retried or restarted attempt can never replace a stored PDF. Once a render has
-- finished (SUCCEEDED or FAILED) its row never changes.
CREATE TABLE letter_render (
 id uuid PRIMARY KEY,
 request_id uuid NOT NULL REFERENCES letter_request(id),
 draft_id uuid NOT NULL REFERENCES letter_draft(id),
 draft_version int NOT NULL CHECK (draft_version > 0),
 template_id uuid NOT NULL REFERENCES letter_template(id),
 template_version int NOT NULL CHECK (template_version > 0),
 -- "<draftId>:r<n>": one key per render attempt group, never reused.
 job_key varchar(80) NOT NULL UNIQUE,
 status varchar(20) NOT NULL CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
 attempts int NOT NULL DEFAULT 0 CHECK (attempts >= 0),
 max_attempts int NOT NULL CHECK (max_attempts BETWEEN 1 AND 10),
 next_attempt_at timestamptz NOT NULL DEFAULT now(),
 lease_token uuid,
 locked_until timestamptz,
 -- Short, fixed failure codes and messages written by this service.
 last_error varchar(300),
 requested_by bigint NOT NULL,
 -- Server-owned layout (letters/pdf/letter-v<N>.xhtml) and renderer used.
 layout_version int NOT NULL CHECK (layout_version > 0),
 renderer varchar(100) NOT NULL,
 object_key varchar(300) NOT NULL UNIQUE,
 file_name varchar(200) NOT NULL CHECK (file_name !~ '[/\\]'),
 -- Result: what is stored, verified by reading it back.
 sha256 char(64) CHECK (sha256 ~ '^[0-9a-f]{64}$'),
 size_bytes bigint CHECK (size_bytes > 0),
 page_count int CHECK (page_count > 0),
 generated_at timestamptz,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(),
 finished_at timestamptz,
 CHECK ((status = 'RUNNING') = (lease_token IS NOT NULL AND locked_until IS NOT NULL)),
 CHECK ((status IN ('SUCCEEDED','FAILED')) = (finished_at IS NOT NULL)),
 CHECK ((status = 'SUCCEEDED') = (sha256 IS NOT NULL AND size_bytes IS NOT NULL AND page_count IS NOT NULL
  AND generated_at IS NOT NULL))
);
-- At most one queued, running or successful render per draft version: repeating "prepare PDF"
-- cannot create a second job. After a failure HR may queue a new one.
CREATE UNIQUE INDEX letter_render_one_per_draft ON letter_render (draft_id) WHERE status <> 'FAILED';
CREATE INDEX letter_render_due ON letter_render (status, next_attempt_at, created_at);
CREATE INDEX letter_render_request ON letter_render (request_id, created_at DESC);

CREATE FUNCTION letter_render_frozen() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP = 'DELETE' OR OLD.status IN ('SUCCEEDED','FAILED') THEN
  RAISE EXCEPTION 'a finished letter render is immutable';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER letter_render_frozen BEFORE UPDATE OR DELETE ON letter_render
 FOR EACH ROW EXECUTE FUNCTION letter_render_frozen();

-- The issued version: exactly one per request, pointing at the verified render and the document
-- record the employee downloads. Append-only.
CREATE TABLE letter_issue (
 id uuid PRIMARY KEY,
 request_id uuid NOT NULL UNIQUE REFERENCES letter_request(id),
 render_id uuid NOT NULL UNIQUE REFERENCES letter_render(id),
 draft_id uuid NOT NULL REFERENCES letter_draft(id),
 document_id uuid NOT NULL UNIQUE REFERENCES document(id),
 sha256 char(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
 issued_by bigint NOT NULL,
 issued_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TRIGGER letter_issue_append_only BEFORE UPDATE OR DELETE ON letter_issue
 FOR EACH ROW EXECUTE FUNCTION document_audit_append_only();

-- A request is ISSUED exactly when it points at its issued version.
ALTER TABLE letter_request ADD COLUMN issue_id uuid REFERENCES letter_issue(id);
ALTER TABLE letter_request ADD CONSTRAINT letter_request_issued CHECK ((status = 'ISSUED') = (issue_id IS NOT NULL));
