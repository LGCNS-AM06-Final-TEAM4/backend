-- Apply explicitly to the combination schema before starting API/worker. No startup DDL.
-- Separate from Java service Flyway histories; V1 is this Python service's first migration.
SET search_path TO combination;

CREATE TABLE ai_generation_job (
    id VARCHAR(36) PRIMARY KEY,
    owner_id VARCHAR(64) NOT NULL,
    kind VARCHAR(24) NOT NULL CHECK (kind IN ('COMBINATION', 'EVENT_CARDS')),
    command_key VARCHAR(36) NOT NULL,
    body JSON NOT NULL,
    request_id VARCHAR(128) NOT NULL,
    event_card_id VARCHAR(128),
    condition_revision INTEGER NOT NULL CHECK (condition_revision >= 1),
    snapshot JSON NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED')),
    stage VARCHAR(24) NOT NULL,
    result_id VARCHAR(36),
    error_code VARCHAR(64),
    diagnostics JSON,
    token VARCHAR(36),
    lease_until DOUBLE PRECISION,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    created_at DOUBLE PRECISION NOT NULL,
    CONSTRAINT uq_generation_command UNIQUE (owner_id, kind, command_key),
    CHECK (kind <> 'COMBINATION' OR (status = 'SUCCEEDED' AND result_id IS NOT NULL) OR (status <> 'SUCCEEDED' AND result_id IS NULL))
);
CREATE INDEX ix_generation_poll ON ai_generation_job(kind, status, created_at);

CREATE TABLE calculated_combination (
    id VARCHAR(36) PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL UNIQUE REFERENCES ai_generation_job(id),
    owner_id VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL,
    calculation JSON NOT NULL,
    created_at DOUBLE PRECISION NOT NULL
);

CREATE TABLE combination_draft_outbox (
    event_id VARCHAR(36) PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL UNIQUE REFERENCES ai_generation_job(id),
    combination_id VARCHAR(36) NOT NULL UNIQUE REFERENCES calculated_combination(id),
    payload JSON NOT NULL,
    created_at DOUBLE PRECISION NOT NULL,
    published_at DOUBLE PRECISION,
    attempts INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX ix_draft_pending ON combination_draft_outbox(created_at) WHERE published_at IS NULL;
