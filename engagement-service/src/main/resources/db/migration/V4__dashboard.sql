-- Dashboard read model (docs/dashboard.md). Rows are projections of other services' records,
-- fed only by their events; nothing here is read from another service's database.

-- One row per projected source record. version is the record's own version at its producer;
-- a write only lands if it is newer, so duplicate and out-of-order events cannot regress it.
CREATE TABLE dashboard_item (
 kind varchar(20) NOT NULL CHECK (kind IN ('leave.balance','leave.request','timesheet','claim','vacancy')),
 item_id varchar(64) NOT NULL,
 source varchar(20) NOT NULL,
 owner_user_id bigint,
 status varchar(30) NOT NULL,
 version bigint NOT NULL CHECK (version >= 0),
 -- Who the producer said may review it, computed by the producer's own inbox rule.
 reviewer_ids bigint[] NOT NULL DEFAULT '{}',
 data jsonb NOT NULL,
 source_updated_at timestamptz NOT NULL,
 projected_at timestamptz NOT NULL,
 seen_rebuild uuid,
 PRIMARY KEY (kind, item_id),
 -- Only company-wide records (vacancies) have no owner.
 CONSTRAINT dashboard_item_owner CHECK ((owner_user_id IS NULL) = (kind = 'vacancy'))
);
CREATE INDEX dashboard_item_by_owner ON dashboard_item(owner_user_id, kind, status);
CREATE INDEX dashboard_item_by_reviewer ON dashboard_item USING gin (reviewer_ids)
 WHERE status IN ('PENDING','SUBMITTED');
CREATE INDEX dashboard_item_by_source ON dashboard_item(source, projected_at);

-- Freshness per producer. initialized_at is set by the first completed rebuild: until then the
-- projection may hold only live events, so its counts are not reported as real numbers.
CREATE TABLE dashboard_source (
 source varchar(20) PRIMARY KEY,
 last_heard_at timestamptz,
 last_event_at timestamptz,
 initialized_at timestamptz,
 last_completed_rebuild uuid
);
INSERT INTO dashboard_source(source) VALUES ('leave'), ('timesheet'), ('claim'), ('recruitment');

CREATE TABLE dashboard_rebuild (
 id uuid PRIMARY KEY,
 requested_by bigint NOT NULL,
 reason varchar(10) NOT NULL CHECK (reason IN ('MANUAL','BOOTSTRAP')),
 requested_at timestamptz NOT NULL,
 completed_at timestamptz
);
-- At most one rebuild runs at a time.
CREATE UNIQUE INDEX dashboard_rebuild_single_active ON dashboard_rebuild ((true)) WHERE completed_at IS NULL;

CREATE TABLE dashboard_rebuild_source (
 rebuild_id uuid NOT NULL REFERENCES dashboard_rebuild(id),
 source varchar(20) NOT NULL REFERENCES dashboard_source(source),
 state varchar(10) NOT NULL CHECK (state IN ('REQUESTED','RUNNING','COMPLETED')),
 received bigint NOT NULL DEFAULT 0,
 total bigint,
 pages integer NOT NULL DEFAULT 0,
 resume_cursor varchar(100),
 removed bigint NOT NULL DEFAULT 0,
 last_progress_at timestamptz,
 completed_at timestamptz,
 PRIMARY KEY (rebuild_id, source)
);
