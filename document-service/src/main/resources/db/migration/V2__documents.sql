-- Item 44: document records, their audit trail and the minimal employee projection that future
-- letters need. Files live only in the private ems-documents bucket; object keys never leave
-- this service.

CREATE TABLE document (
 id uuid PRIMARY KEY,
 owner_user_id bigint NOT NULL CHECK (owner_user_id > 0),
 category varchar(30) NOT NULL
  CHECK (category IN ('EMPLOYMENT_LETTER','CONTRACT','PAYSLIP','CERTIFICATE','POLICY_ACKNOWLEDGEMENT','OTHER')),
 title varchar(200) NOT NULL CHECK (length(btrim(title)) > 0),
 file_name varchar(200) NOT NULL CHECK (file_name !~ '[/\\]'),
 content_type varchar(100) NOT NULL,
 size_bytes bigint NOT NULL CHECK (size_bytes > 0),
 object_key varchar(300) NOT NULL UNIQUE,
 -- Optimistic-concurrency version of the record; bumped by every administrative change.
 version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
 status varchar(10) NOT NULL DEFAULT 'AVAILABLE' CHECK (status IN ('AVAILABLE','ARCHIVED','DELETED')),
 legal_hold boolean NOT NULL DEFAULT false,
 created_by bigint NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(),
 archived_at timestamptz,
 retain_until timestamptz,
 deleted_at timestamptz,
 CHECK ((status = 'ARCHIVED') = (archived_at IS NOT NULL AND retain_until IS NOT NULL) OR status = 'DELETED'),
 CHECK ((status = 'DELETED') = (deleted_at IS NOT NULL))
);
CREATE INDEX document_owner ON document (owner_user_id, created_at DESC, id DESC);
CREATE INDEX document_purge ON document (retain_until) WHERE status = 'ARCHIVED' AND NOT legal_hold;

-- Append-only: access (views, download URLs, refusals) and administrative changes.
CREATE TABLE document_audit (
 id bigserial PRIMARY KEY,
 document_id uuid NOT NULL REFERENCES document(id),
 actor_user_id bigint NOT NULL,
 action varchar(20) NOT NULL
  CHECK (action IN ('CREATED','VIEWED','DOWNLOAD_URL','ACCESS_DENIED','ARCHIVED','RESTORED','LEGAL_HOLD_SET','LEGAL_HOLD_RELEASED','DELETED')),
 detail varchar(300),
 at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX document_audit_document ON document_audit (document_id, at DESC, id DESC);
CREATE FUNCTION document_audit_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 RAISE EXCEPTION 'document_audit is append-only';
END $$;
CREATE TRIGGER document_audit_append_only BEFORE UPDATE OR DELETE ON document_audit
 FOR EACH ROW EXECUTE FUNCTION document_audit_append_only();

-- Minimal, source-owned employee facts for letters. Each stream keeps its own watermark so an
-- older event or snapshot never overwrites a newer value.
CREATE TABLE employee_projection (
 user_id bigint PRIMARY KEY CHECK (user_id > 0),
 -- identity stream (user.verified)
 email varchar(320),
 username varchar(100),
 active boolean,
 identity_as_of timestamptz,
 -- assignment stream (user.assignment.updated)
 department_id bigint,
 assignment_as_of timestamptz,
 -- profile stream (employee.profile.updated)
 first_name varchar(50),
 last_name varchar(50),
 designation_id bigint,
 join_date date,
 reporting_manager_user_id bigint,
 profile_as_of timestamptz,
 updated_at timestamptz NOT NULL DEFAULT now()
);
