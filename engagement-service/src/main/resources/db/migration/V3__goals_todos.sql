-- Personal goals and todos. Rows belong to the gateway user that created them, forever.
CREATE TABLE goal (
 id uuid PRIMARY KEY,
 owner_user_id bigint NOT NULL,
 title varchar(200) NOT NULL,
 description varchar(2000) NOT NULL DEFAULT '',
 target_date date,
 progress smallint NOT NULL DEFAULT 0 CHECK (progress BETWEEN 0 AND 100),
 status varchar(10) NOT NULL CHECK (status IN ('ACTIVE','COMPLETED','ARCHIVED')),
 version bigint NOT NULL DEFAULT 0,
 created_at timestamptz NOT NULL,
 updated_at timestamptz NOT NULL,
 completed_at timestamptz,
 CONSTRAINT goal_completed CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL)),
 CONSTRAINT goal_completed_progress CHECK (status <> 'COMPLETED' OR progress = 100),
 -- Lets todos reference (goal, owner) so a link can only ever join rows of the same user.
 CONSTRAINT goal_owner UNIQUE (id, owner_user_id)
);
CREATE INDEX goal_listing ON goal(owner_user_id, status, target_date, created_at, id);

CREATE TABLE todo (
 id uuid PRIMARY KEY,
 owner_user_id bigint NOT NULL,
 title varchar(200) NOT NULL,
 due_date date,
 completed boolean NOT NULL DEFAULT false,
 completed_at timestamptz,
 goal_id uuid,
 version bigint NOT NULL DEFAULT 0,
 created_at timestamptz NOT NULL,
 updated_at timestamptz NOT NULL,
 CONSTRAINT todo_completed CHECK (completed = (completed_at IS NOT NULL)),
 -- Same-owner link enforced by the database; deleting a goal unlinks its todos.
 CONSTRAINT todo_goal FOREIGN KEY (goal_id, owner_user_id) REFERENCES goal(id, owner_user_id) ON DELETE SET NULL (goal_id)
);
CREATE INDEX todo_listing ON todo(owner_user_id, completed, due_date, created_at, id);
CREATE INDEX todo_goal_link ON todo(goal_id) WHERE goal_id IS NOT NULL;

-- One-time import of records a browser kept locally. Each record is keyed by the owner and
-- the id it had in the browser, so retrying (with the same or a new import id) never
-- creates it twice. The mapping is written in the same transaction as the record.
CREATE TABLE legacy_import_record (
 owner_user_id bigint NOT NULL,
 kind varchar(4) NOT NULL CHECK (kind IN ('GOAL','TODO')),
 local_id varchar(100) NOT NULL,
 target_id uuid NOT NULL,
 import_id uuid NOT NULL,
 imported_at timestamptz NOT NULL,
 PRIMARY KEY (owner_user_id, kind, local_id)
);
