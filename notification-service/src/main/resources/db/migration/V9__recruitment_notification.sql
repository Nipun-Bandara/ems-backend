-- Referrer contact snapshot, seeded from the existing verified-user snapshot.
CREATE TABLE recruitment_notification_contact (
 user_id bigint PRIMARY KEY, email varchar(320) NOT NULL, as_of timestamptz NOT NULL
);
INSERT INTO recruitment_notification_contact SELECT employee_id,email,as_of FROM claim_notification_contact;
-- Only ids, the vacancy title and the outcome are kept: no candidate data reaches this service.
CREATE TABLE recruitment_notification_delivery (
 delivery_id uuid PRIMARY KEY, event_id uuid NOT NULL UNIQUE, referrer_user_id bigint NOT NULL,
 referral_id uuid NOT NULL, vacancy_title varchar(200) NOT NULL,
 outcome varchar(12) NOT NULL CHECK(outcome IN ('SUBMITTED','IN_REVIEW','ACCEPTED','REJECTED')),
 attempts integer NOT NULL DEFAULT 0, next_attempt timestamptz NOT NULL DEFAULT now(), sent_at timestamptz, last_error varchar(100),
 UNIQUE(referral_id,outcome)
);
CREATE INDEX recruitment_notification_pending ON recruitment_notification_delivery(next_attempt) WHERE sent_at IS NULL;
INSERT INTO notification_template(template_key,subject,body,created_at) VALUES
 ('referral.submitted','Your referral was submitted','Thank you. Your referral for "{{vacancyTitle}}" was submitted to HR. Reference: {{referralId}}.',now()),
 ('referral.in_review','Your referral is being reviewed','HR is now reviewing your referral for "{{vacancyTitle}}". Reference: {{referralId}}.',now()),
 ('referral.accepted','Your referral was accepted','HR has accepted your referral for "{{vacancyTitle}}". This is a recruitment decision only; HR will handle any next steps with the candidate. Reference: {{referralId}}.',now()),
 ('referral.rejected','Update on your referral','Your referral for "{{vacancyTitle}}" will not go further. Thank you for referring. Reference: {{referralId}}.',now());
