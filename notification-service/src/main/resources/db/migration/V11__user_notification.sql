-- In-app notifications (item 43). One row per logical delivery: a recipient, the event that
-- caused it and the channel. Only text this service composed is stored -- never the event
-- payload or anything from audit_log -- and target_path is a fixed relative frontend path.
CREATE TABLE user_notification (
 id uuid PRIMARY KEY,
 recipient_user_id bigint NOT NULL CHECK (recipient_user_id > 0),
 event_id uuid NOT NULL,
 channel varchar(10) NOT NULL DEFAULT 'IN_APP' CHECK (channel IN ('IN_APP')),
 -- Same business fact published again under a new event id (e.g. a republished approval)
 -- must not show twice either.
 dedupe_key varchar(200) NOT NULL,
 kind varchar(60) NOT NULL,
 title varchar(200) NOT NULL,
 body varchar(500) NOT NULL,
 target_path varchar(200) NOT NULL CHECK (target_path ~ '^/[a-z0-9-]+(/[a-z0-9-]+)*$'),
 occurred_at timestamptz NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 read_at timestamptz,
 CONSTRAINT user_notification_delivery UNIQUE (recipient_user_id, event_id, channel),
 CONSTRAINT user_notification_fact UNIQUE (recipient_user_id, dedupe_key, channel)
);
CREATE INDEX user_notification_list ON user_notification (recipient_user_id, created_at DESC, id DESC);
CREATE INDEX user_notification_unread ON user_notification (recipient_user_id) WHERE read_at IS NULL;
