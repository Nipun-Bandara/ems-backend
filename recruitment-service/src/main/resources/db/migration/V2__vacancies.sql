-- Local, versioned copy of org-service departments. source_at is the version: the newest
-- source observation wins, and deletions are kept as tombstones so late events cannot
-- resurrect them. Deliberately no foreign key to another database.
CREATE TABLE department_projection (
    department_id BIGINT PRIMARY KEY,
    name          TEXT        NOT NULL,
    deleted       BOOLEAN     NOT NULL DEFAULT FALSE,
    source_at     TIMESTAMPTZ NOT NULL
);

CREATE TABLE vacancy (
    id                 UUID PRIMARY KEY,
    title              VARCHAR(200) NOT NULL,
    department_id      BIGINT,
    description        VARCHAR(10000) NOT NULL,
    location           VARCHAR(200),
    employment_type    VARCHAR(20),
    openings           INTEGER,
    closing_date       DATE,
    status             VARCHAR(10)  NOT NULL DEFAULT 'DRAFT',
    version            BIGINT       NOT NULL DEFAULT 0,
    created_by_user_id BIGINT       NOT NULL,
    updated_by_user_id BIGINT       NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL,
    updated_at         TIMESTAMPTZ  NOT NULL,
    CONSTRAINT vacancy_status CHECK (status IN ('DRAFT', 'OPEN', 'CLOSED')),
    CONSTRAINT vacancy_employment_type CHECK (
        employment_type IN ('FULL_TIME', 'PART_TIME', 'CONTRACT', 'INTERN', 'TEMPORARY')),
    -- Drafts may be incomplete; anything that has been published may not.
    CONSTRAINT vacancy_published_complete CHECK (
        status = 'DRAFT' OR (department_id IS NOT NULL AND location IS NOT NULL
            AND employment_type IS NOT NULL AND openings IS NOT NULL AND openings > 0
            AND closing_date IS NOT NULL))
);
CREATE INDEX vacancy_listing ON vacancy (created_at DESC, id);
CREATE INDEX vacancy_open ON vacancy (closing_date) WHERE status = 'OPEN';

CREATE TABLE vacancy_audit (
    id            BIGSERIAL PRIMARY KEY,
    vacancy_id    UUID        NOT NULL REFERENCES vacancy (id) ON DELETE RESTRICT,
    version       BIGINT      NOT NULL,
    action        VARCHAR(10) NOT NULL,
    actor_user_id BIGINT      NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL,
    snapshot      JSONB       NOT NULL,
    UNIQUE (vacancy_id, version)
);
