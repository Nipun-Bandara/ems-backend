-- Item 45: letter requests and their HR review. Generation and issue come in later items; their
-- states exist now so the lifecycle is explicit from the start.

-- HR-managed templates. Each save is a new immutable version; the newest version of a type is
-- the one new requests use. placeholders = every {{name}} in the body, computed by the service.
CREATE TABLE letter_template (
 id uuid PRIMARY KEY,
 letter_type varchar(30) NOT NULL CHECK (letter_type IN ('EMPLOYMENT_CONFIRMATION','SERVICE_LETTER')),
 version int NOT NULL CHECK (version > 0),
 title varchar(200) NOT NULL CHECK (length(btrim(title)) > 0),
 body text NOT NULL CHECK (length(body) BETWEEN 1 AND 20000),
 placeholders text[] NOT NULL,
 created_by bigint NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE (letter_type, version)
);
CREATE FUNCTION letter_template_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 RAISE EXCEPTION 'letter_template versions are immutable';
END $$;
CREATE TRIGGER letter_template_immutable BEFORE UPDATE OR DELETE ON letter_template
 FOR EACH ROW EXECUTE FUNCTION letter_template_immutable();

CREATE TABLE letter_request (
 id uuid PRIMARY KEY,
 owner_user_id bigint NOT NULL CHECK (owner_user_id > 0),
 letter_type varchar(30) NOT NULL CHECK (letter_type IN ('EMPLOYMENT_CONFIRMATION','SERVICE_LETTER')),
 purpose varchar(500) NOT NULL CHECK (length(btrim(purpose)) > 0),
 recipient varchar(300) NOT NULL CHECK (length(btrim(recipient)) > 0),
 template_id uuid NOT NULL REFERENCES letter_template(id),
 status varchar(30) NOT NULL CHECK (status IN ('REQUESTED','REJECTED','APPROVED_FOR_GENERATION','GENERATING',
  'DRAFT_READY','ISSUED','CANCELLED','GENERATION_FAILED')),
 version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
 -- {"facts":{name:{value,source,asOf}}, "missing":[name...], "takenAt":...}: what the request
 -- was submitted with, and (on approval) what HR approved. Never client-supplied.
 requested_facts jsonb NOT NULL,
 missing_facts text[] NOT NULL,
 approved_facts jsonb,
 rejection_reason varchar(500),
 decided_by bigint,
 decided_at timestamptz,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(),
 CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL)),
 CHECK (status NOT IN ('REJECTED','APPROVED_FOR_GENERATION') OR (decided_by IS NOT NULL AND decided_at IS NOT NULL)),
 CHECK (approved_facts IS NULL OR status IN ('APPROVED_FOR_GENERATION','GENERATING','DRAFT_READY','ISSUED',
  'GENERATION_FAILED','CANCELLED'))
);
CREATE INDEX letter_request_owner ON letter_request (owner_user_id, created_at DESC, id DESC);
CREATE INDEX letter_request_status ON letter_request (status, created_at, id);
-- One open request per employee and type: a double submit cannot create two.
CREATE UNIQUE INDEX letter_request_one_open ON letter_request (owner_user_id, letter_type) WHERE status = 'REQUESTED';

-- Immutable actor/time history of every status change.
CREATE TABLE letter_request_history (
 id bigserial PRIMARY KEY,
 request_id uuid NOT NULL REFERENCES letter_request(id),
 from_status varchar(30),
 to_status varchar(30) NOT NULL,
 actor_user_id bigint NOT NULL,
 reason varchar(500),
 at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX letter_request_history_request ON letter_request_history (request_id, at, id);
CREATE TRIGGER letter_request_history_append_only BEFORE UPDATE OR DELETE ON letter_request_history
 FOR EACH ROW EXECUTE FUNCTION document_audit_append_only();

-- Who to notify about new requests: active HR reviewers, maintained by SYSTEM_ADMIN (same
-- explicit reviewer-replica convention as claims). Authorization itself uses gateway roles.
CREATE TABLE letter_reviewer (
 user_id bigint PRIMARY KEY CHECK (user_id > 0),
 active boolean NOT NULL,
 as_of timestamptz NOT NULL
);

-- Version 1 defaults so the feature works before HR edits anything. created_by 0 = system.
INSERT INTO letter_template (id, letter_type, version, title, body, placeholders, created_by) VALUES
 ('6f1c2a7e-6d1b-4c55-9a51-1f0c4b1e0001', 'EMPLOYMENT_CONFIRMATION', 1, 'Employment confirmation',
  E'{{letter.date}}\n\nTo: {{request.recipient}}\n\nThis is to confirm that {{employee.fullName}} has been employed with us since {{employee.joinDate}} and is currently {{employee.employmentStatus}}.\n\nThis letter is issued at the employee''s request for the purpose of: {{request.purpose}}.',
  ARRAY['letter.date','request.recipient','employee.fullName','employee.joinDate','employee.employmentStatus','request.purpose'], 0),
 ('6f1c2a7e-6d1b-4c55-9a51-1f0c4b1e0002', 'SERVICE_LETTER', 1, 'Service letter',
  E'{{letter.date}}\n\nTo: {{request.recipient}}\n\nThis is to certify that {{employee.fullName}} has served with us since {{employee.joinDate}}.\n\nThis letter is issued at the employee''s request for the purpose of: {{request.purpose}}.',
  ARRAY['letter.date','request.recipient','employee.fullName','employee.joinDate','request.purpose'], 0);
