CREATE TABLE IF NOT EXISTS combination.ai_generation_job (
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
CREATE INDEX IF NOT EXISTS ix_generation_poll ON combination.ai_generation_job(kind, status, created_at);

CREATE TABLE IF NOT EXISTS combination.calculated_combination (
    id VARCHAR(36) PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL UNIQUE REFERENCES combination.ai_generation_job(id),
    owner_id VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL,
    calculation JSON NOT NULL,
    created_at DOUBLE PRECISION NOT NULL
);

-- Preserve the event IDs and publication state of rows written by the earlier PR branch.
DO $$
BEGIN
    IF to_regclass('combination.combination_draft_outbox') IS NOT NULL THEN
        INSERT INTO combination.outbox_event (
            event_id, event_type, aggregate_type, aggregate_id, aggregate_revision,
            schema_version, payload, occurred_at, published_at, attempt_count
        )
        SELECT event_id, 'CombinationSaveRequested', 'Combination', combination_id, 1,
               '1', payload, (payload->>'occurredAt')::timestamptz, to_timestamp(published_at),
               attempts
        FROM combination.combination_draft_outbox
        ON CONFLICT (event_id) DO NOTHING;
    END IF;
END
$$;

