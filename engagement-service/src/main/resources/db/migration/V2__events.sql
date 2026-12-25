-- Company events. Instants are timestamptz (UTC on the wire); display uses ems.engagement.timezone.
CREATE TABLE company_event (
 id uuid PRIMARY KEY,
 title varchar(200) NOT NULL,
 description varchar(5000) NOT NULL DEFAULT '',
 starts_at timestamptz NOT NULL,
 ends_at timestamptz NOT NULL,
 location varchar(200) NOT NULL,
 organizer varchar(200) NOT NULL,
 capacity integer CHECK (capacity BETWEEN 1 AND 100000),
 -- Maintained under the event row lock; the CHECK is the last line of defence against overbooking.
 attending integer NOT NULL DEFAULT 0 CHECK (attending >= 0 AND (capacity IS NULL OR attending <= capacity)),
 status varchar(10) NOT NULL CHECK (status IN ('PUBLISHED','CANCELLED')),
 version bigint NOT NULL DEFAULT 0,
 created_by bigint NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(),
 cancelled_at timestamptz,
 cancelled_by bigint,
 cancellation_reason varchar(500),
 CONSTRAINT company_event_range CHECK (ends_at > starts_at),
 CONSTRAINT company_event_cancelled CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL))
);
CREATE INDEX company_event_schedule ON company_event(starts_at, id);
CREATE INDEX company_event_ending ON company_event(ends_at);

-- One row per event and user: retries update it instead of creating duplicates.
CREATE TABLE event_rsvp (
 event_id uuid NOT NULL REFERENCES company_event(id) ON DELETE RESTRICT,
 user_id bigint NOT NULL,
 status varchar(10) NOT NULL CHECK (status IN ('GOING','WITHDRAWN')),
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY (event_id, user_id)
);
CREATE INDEX event_rsvp_attendees ON event_rsvp(event_id, updated_at, user_id) WHERE status = 'GOING';

-- Append-only: creation, every edit and the cancellation, with the snapshot after each change.
CREATE TABLE event_history (
 id uuid PRIMARY KEY,
 event_id uuid NOT NULL REFERENCES company_event(id) ON DELETE RESTRICT,
 version bigint NOT NULL,
 action varchar(10) NOT NULL CHECK (action IN ('CREATED','UPDATED','CANCELLED')),
 actor_user_id bigint NOT NULL,
 reason varchar(500),
 snapshot jsonb NOT NULL,
 occurred_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE (event_id, version)
);
