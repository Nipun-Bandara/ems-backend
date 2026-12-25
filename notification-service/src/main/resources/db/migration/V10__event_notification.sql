-- Attendee contact snapshot, seeded from the existing verified-user snapshot.
CREATE TABLE event_notification_contact (
 user_id bigint PRIMARY KEY, email varchar(320) NOT NULL, as_of timestamptz NOT NULL
);
INSERT INTO event_notification_contact SELECT employee_id,email,as_of FROM claim_notification_contact;
-- One cancellation notice per event and attendee; only what the email needs is kept.
CREATE TABLE event_notification_delivery (
 delivery_id uuid PRIMARY KEY, event_id uuid NOT NULL UNIQUE, company_event_id uuid NOT NULL,
 recipient_user_id bigint NOT NULL, event_title varchar(200) NOT NULL, schedule varchar(200) NOT NULL,
 location varchar(200) NOT NULL, reason varchar(500) NOT NULL,
 attempts integer NOT NULL DEFAULT 0, next_attempt timestamptz NOT NULL DEFAULT now(), sent_at timestamptz, last_error varchar(100),
 UNIQUE(company_event_id,recipient_user_id)
);
CREATE INDEX event_notification_pending ON event_notification_delivery(next_attempt) WHERE sent_at IS NULL;
INSERT INTO notification_template(template_key,subject,body,created_at) VALUES
 ('event.cancelled','Cancelled: {{eventTitle}}','"{{eventTitle}}" on {{schedule}} at {{location}} has been cancelled. You were registered as attending.

Reason: {{reason}}

No action is needed. Reference: {{eventId}}.',now());
