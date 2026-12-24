CREATE TABLE IF NOT EXISTS combination.outbox_event (
    event_id VARCHAR(64) PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    aggregate_type VARCHAR(60) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_revision BIGINT NOT NULL,
    schema_version VARCHAR(30) NOT NULL,
    payload JSON NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ NULL,
    attempt_count INT NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS ix_combination_outbox_unpublished
    ON combination.outbox_event (occurred_at)
    WHERE published_at IS NULL;
