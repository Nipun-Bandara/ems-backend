-- Who may refer. Fed by user.verified and SYSTEM_ADMIN reconciliation; source_at orders updates.
CREATE TABLE referrer_projection (
    user_id   BIGINT PRIMARY KEY,
    active    BOOLEAN     NOT NULL,
    source_at TIMESTAMPTZ NOT NULL
);

-- CV upload intents. Bytes live in object storage; a referral takes over one intent at submission.
CREATE TABLE referral_cv (
    id            UUID PRIMARY KEY,
    owner_user_id BIGINT       NOT NULL,
    vacancy_id    UUID         NOT NULL REFERENCES vacancy (id) ON DELETE RESTRICT,
    object_key    TEXT         NOT NULL UNIQUE,
    filename      VARCHAR(200) NOT NULL,
    size          BIGINT       NOT NULL CHECK (size > 0 AND size <= 10485760),
    expires_at    TIMESTAMPTZ  NOT NULL,
    finalized     BOOLEAN      NOT NULL DEFAULT FALSE,
    deleted       BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX referral_cv_cleanup ON referral_cv (expires_at) WHERE deleted OR NOT finalized;

CREATE TABLE referral (
    id                         UUID PRIMARY KEY,
    vacancy_id                 UUID         NOT NULL REFERENCES vacancy (id) ON DELETE RESTRICT,
    referrer_user_id           BIGINT       NOT NULL,
    candidate_name             VARCHAR(200),
    candidate_email            VARCHAR(254),
    -- trim + lower-case; replaced by 'anonymized:<id>' when retention removes the candidate.
    candidate_email_normalized VARCHAR(254) NOT NULL,
    consent_confirmed_at       TIMESTAMPTZ  NOT NULL,
    cv_id                      UUID UNIQUE REFERENCES referral_cv (id),
    status                     VARCHAR(12)  NOT NULL,
    version                    BIGINT       NOT NULL DEFAULT 0,
    created_at                 TIMESTAMPTZ  NOT NULL,
    updated_at                 TIMESTAMPTZ  NOT NULL,
    decided_at                 TIMESTAMPTZ,
    anonymized_at              TIMESTAMPTZ,
    CONSTRAINT referral_status CHECK (status IN ('SUBMITTED', 'IN_REVIEW', 'ACCEPTED', 'REJECTED')),
    CONSTRAINT referral_candidate_present CHECK (
        anonymized_at IS NOT NULL
            OR (candidate_name IS NOT NULL AND candidate_email IS NOT NULL AND cv_id IS NOT NULL))
);
-- At most one active (not rejected) referral per candidate and vacancy, even under concurrency.
CREATE UNIQUE INDEX referral_active_candidate ON referral (vacancy_id, candidate_email_normalized)
    WHERE status <> 'REJECTED';
CREATE INDEX referral_referrer ON referral (referrer_user_id, created_at DESC, id);
CREATE INDEX referral_listing ON referral (created_at DESC, id);
CREATE INDEX referral_retention ON referral (decided_at) WHERE anonymized_at IS NULL AND decided_at IS NOT NULL;

CREATE TABLE referral_history (
    id            BIGSERIAL PRIMARY KEY,
    referral_id   UUID        NOT NULL REFERENCES referral (id) ON DELETE RESTRICT,
    version       BIGINT      NOT NULL,
    status        VARCHAR(12) NOT NULL,
    actor_user_id BIGINT      NOT NULL,
    -- HR-internal. Never shown to the referrer or put in events.
    note          VARCHAR(500),
    occurred_at   TIMESTAMPTZ NOT NULL,
    UNIQUE (referral_id, version)
);
